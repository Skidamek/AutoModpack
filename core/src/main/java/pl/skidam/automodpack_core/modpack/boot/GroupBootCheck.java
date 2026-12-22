package pl.skidam.automodpack_core.modpack.boot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModRequirement;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.boot.BootCause.Found;
import pl.skidam.automodpack_core.modpack.boot.BootCause.Kind;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupValidationException;

/**
 * Finds the group choices whose client would not start, before any player makes them.
 *
 * <p>
 * It does not try every combination. More groups only add mods, so a missing mod already shows with the group that needs
 * it alone, and a clash already shows with the two groups that hold its sides. The one exception is a category where a
 * player must pick something: there the pick that happens to bring a mod can hide that another pick lacks it, so those
 * picks are chosen to avoid each needed mod. When copies of one mod are spread over several such categories it can still
 * miss a cause, but it never reports one that no choice leads to.
 * </p>
 */
public final class GroupBootCheck {
	private final GroupManifest manifest;
	private final Map<String, List<JarFacts>> jars;
	private final Map<String, ShippedMods.OverrideFile> overrides;
	private final ShippedMods.OverrideMerger merger;
	private final BootRules rules;
	private final byte[] serverOverrides;
	private final Map<Set<String>, List<BootCause>> causesByGroups = new HashMap<>();
	private final Map<String, Set<String>> groupsByModId = new HashMap<>();

	private GroupBootCheck(GroupManifest manifest, ShippedMods shipped, BootRules rules, byte[] serverOverrides) {
		this.manifest = manifest;
		this.jars = shipped.jars();
		this.overrides = rules.overrideFile() == null ? Map.of()
				: shipped.overrides().getOrDefault(rules.overrideFile(), Map.of());
		this.merger = shipped.merger();
		this.rules = rules;
		this.serverOverrides = serverOverrides;
		for (String group : manifest.groups().keySet()) {
			for (DeclaredMod mod : modsOf(group)) {
				groupsByModId.computeIfAbsent(mod.id(), ignored -> new LinkedHashSet<>()).add(group);
				for (String id : mod.provides()) {
					groupsByModId.computeIfAbsent(id, ignored -> new LinkedHashSet<>()).add(group);
				}
			}
		}
	}

	/** {@code serverOverrides} is the server's own copy of the loader's override file, or null when it has none. */
	public static BootReport run(GroupManifest manifest, ShippedMods shipped, BootRules rules, byte[] serverOverrides) {
		return new GroupBootCheck(manifest, shipped, rules, serverOverrides).report();
	}

	/** One cause with the fewest picks that lead to it, and every platform it happens on. */
	private static final class Finding {
		private final BootCause cause;
		private final PlatformChoices choices;
		private final Set<String> picks;
		private final Set<ClientPlatform> platforms = new TreeSet<>();
		private boolean byDefault;

		private Finding(BootCause cause, PlatformChoices choices, Set<String> picks) {
			this.cause = cause;
			this.choices = choices;
			this.picks = picks;
		}
	}

	private BootReport report() {
		int platforms = platforms().size();
		return new BootReport(
				findings().values()
						.stream()
						.map(finding -> problem(finding, finding.platforms.size() == platforms))
						.sorted(Comparator.comparing(problem -> !problem.byDefault()))
						.toList());
	}

	/** Every cause this check finds, for the test that compares it with trying every combination. */
	static Set<BootCause.Identity> identities(GroupManifest manifest, ShippedMods shipped, BootRules rules) {
		return new GroupBootCheck(manifest, shipped, rules, null).findings().keySet();
	}

	private Set<ClientPlatform> platforms() {
		// Without a platform rule every platform gets the same choices, so one answers for all of them.
		return manifest.hasDeclaredPlatforms() ? manifest.coveredPlatforms() : Set.of(ClientPlatform.LINUX);
	}

	private Map<BootCause.Identity, Finding> findings() {
		Map<BootCause.Identity, Finding> findings = new LinkedHashMap<>();
		for (ClientPlatform platform : platforms()) {
			PlatformChoices choices = new PlatformChoices(manifest, platform);
			Set<BootCause.Identity> byDefault = new LinkedHashSet<>();
			for (Set<String> picks : picksToTry(choices)) {
				boolean defaults = picks == null;
				Set<String> tried = defaults ? defaultPicks(choices) : picks;
				Optional<Set<String>> groups = defaults ? choices.byDefault() : choices.with(tried);
				if (groups.isEmpty()) continue;
				for (BootCause cause : causes(groups.get())) {
					if (defaults) byDefault.add(cause.identity());
					Finding finding = findings
							.computeIfAbsent(cause.identity(), ignored -> fewestPicks(cause, choices, tried));
					finding.platforms.add(platform);
					finding.byDefault |= defaults;
				}
			}
		}
		return findings;
	}

	/** Every set of picks that can show a new cause; null stands for the defaults, which come first. */
	private List<Set<String>> picksToTry(PlatformChoices choices) {
		List<Set<String>> tries = new ArrayList<>();
		tries.add(null);
		tries.add(Set.of());
		List<String> choosable = manifest.groups()
				.keySet()
				.stream()
				.filter(group -> manifest.groups().get(group).selection().choosable())
				.toList();
		for (String group : choosable) tries.add(Set.of(group));
		if (!choices.forcedPicks().isEmpty()) {
			tries.addAll(picksWithoutNeededMods(choices, Set.of()));
			for (String group : choosable) tries.addAll(picksWithoutNeededMods(choices, Set.of(group)));
		}
		for (String first : manifest.groups().keySet()) {
			for (String second : clashingGroups(first)) tries.addAll(picksForBoth(choices, choosable, first, second));
		}
		return new ArrayList<>(new LinkedHashSet<>(tries));
	}

	/** For each rule about a needed mod in the picked groups, forced picks that do not happen to satisfy it. */
	private List<Set<String>> picksWithoutNeededMods(PlatformChoices choices, Set<String> picks) {
		Set<String> installed = installed(choices, picks);
		List<Set<String>> tries = new ArrayList<>();
		for (String group : installed) {
			for (DeclaredMod owner : modsOf(group)) {
				for (ModRequirement requirement : owner.requirements()) {
					if (requirement.kind() != ModRequirement.Kind.REQUIRED) continue;
					// Another copy of the mod that has the rule can be one without it.
					tries.add(
							withForcedPicks(
									choices, picks, installed,
									mod -> mod.id().equals(owner.id()) || satisfies(mod, requirement)));
					tries.add(withForcedPicks(choices, picks, installed, mod -> satisfies(mod, requirement)));
				}
			}
		}
		return tries;
	}

	private boolean satisfies(DeclaredMod mod, ModRequirement requirement) {
		return answers(mod, requirement.modId())
				&& rules.satisfies(requirement.modId(), mod.version(), requirement.ranges());
	}

	/** The groups a player with these picks gets whatever else they are forced to pick. */
	private Set<String> installed(PlatformChoices choices, Set<String> picks) {
		Set<String> installed = new LinkedHashSet<>(choices.always());
		for (String pick : picks) installed.addAll(manifest.activationClosure(pick));
		return installed;
	}

	/** Adds a pick for every category that forces one, where possible one that brings no mod that would hide the cause. */
	private Set<String> withForcedPicks(
			PlatformChoices choices,
			Set<String> picks,
			Set<String> installed,
			Predicate<DeclaredMod> hides) {
		Set<String> all = new LinkedHashSet<>(picks);
		for (List<String> members : choices.forcedPicks()) {
			if (members.stream().anyMatch(picks::contains)) continue;
			members.stream()
					.filter(
							member -> manifest.activationClosure(member)
									.stream()
									.filter(id -> !installed.contains(id))
									.flatMap(id -> modsOf(id).stream())
									.noneMatch(hides))
					.filter(member -> {
						Set<String> next = new LinkedHashSet<>(all);
						next.add(member);
						return choices.with(next).isPresent();
					})
					.findFirst()
					.ifPresent(all::add);
		}
		return all;
	}

	/** The groups with a mod that breaks a rule of this one by being there, itself included. */
	private Set<String> clashingGroups(String group) {
		// An override can add any rule, so a group that ships one is checked with every other group.
		if (overrides.containsKey(group)) return manifest.groups().keySet();
		Set<String> clashing = new LinkedHashSet<>();
		for (DeclaredMod mod : modsOf(group)) {
			for (ModRequirement requirement : mod.requirements()) {
				if (requirement.kind() == ModRequirement.Kind.REQUIRED) continue;
				for (String other : groupsByModId.getOrDefault(requirement.modId(), Set.of())) {
					if (modsOf(other).stream().anyMatch(candidate -> clash(mod, candidate))) clashing.add(other);
				}
			}
		}
		return clashing;
	}

	private List<Set<String>> picksForBoth(
			PlatformChoices choices,
			List<String> choosable,
			String first,
			String second) {
		List<Set<String>> tries = new ArrayList<>();
		for (Set<String> firstPick : picksThatInstall(choices, choosable, first)) {
			for (Set<String> secondPick : picksThatInstall(choices, choosable, second)) {
				Set<String> picks = new LinkedHashSet<>(firstPick);
				picks.addAll(secondPick);
				if (choices.with(picks).isEmpty()) continue;
				tries.add(picks);
				if (choices.forcedPicks().isEmpty()) continue;
				Set<String> installed = installed(choices, picks);
				for (DeclaredMod mod : modsOf(first)) {
					for (DeclaredMod other : modsOf(second)) {
						if (!clash(mod, other)) continue;
						// Another copy of either side can be one that does not clash.
						tries.add(
								withForcedPicks(
										choices, picks, installed,
										copy -> copy.id().equals(mod.id()) && !clash(copy, other)
												|| copy.id().equals(other.id()) && !clash(mod, copy)));
					}
				}
			}
		}
		return tries;
	}

	private boolean clash(DeclaredMod mod, DeclaredMod other) {
		return mod.requirements()
				.stream()
				.anyMatch(
						requirement -> requirement.kind() != ModRequirement.Kind.REQUIRED
								&& answers(other, requirement.modId())
								&& ClientMods.clashes(rules, requirement, other.version()));
	}

	private List<Set<String>> picksThatInstall(PlatformChoices choices, List<String> choosable, String group) {
		if (choices.always().contains(group)) return List.of(Set.of());
		// Any other pick that brings a choosable group brings more groups, which can hide what clashes.
		if (choosable.contains(group)) return List.of(Set.of(group));
		return choosable.stream()
				.filter(pick -> manifest.activationClosure(pick).contains(group))
				.map(Set::of)
				.toList();
	}

	private Set<String> defaultPicks(PlatformChoices choices) {
		Set<String> picks = new LinkedHashSet<>();
		for (String group : choices.byDefault().orElse(Set.of())) {
			if (manifest.groups().get(group).arrivesSelected() && !choices.always().contains(group)) picks.add(group);
		}
		return picks;
	}

	/** Drops every pick the cause happens without, and adds the forced picks it would not happen without. */
	private Finding fewestPicks(BootCause cause, PlatformChoices choices, Set<String> tried) {
		Set<String> picks = new LinkedHashSet<>(tried);
		for (String pick : tried) {
			Set<String> fewer = without(picks, pick);
			if (causedBy(cause, choices, fewer).isPresent()) picks = fewer;
		}
		Set<String> groups = choices.with(picks).orElse(Set.of());
		for (List<String> members : choices.forcedPicks()) {
			String picked = members.stream().filter(groups::contains).findFirst().orElse(null);
			if (picked == null || picks.contains(picked)) continue;
			Set<String> others = picks;
			boolean avoidable = members.stream().filter(member -> !member.equals(picked)).anyMatch(member -> {
				Set<String> swapped = new LinkedHashSet<>(others);
				swapped.add(member);
				return choices.with(swapped).isPresent() && causedBy(cause, choices, swapped).isEmpty();
			});
			if (avoidable) picks.add(picked);
		}
		return new Finding(causedBy(cause, choices, picks).orElse(cause), choices, picks);
	}

	private Optional<BootCause> causedBy(BootCause cause, PlatformChoices choices, Set<String> picks) {
		return choices.with(picks)
				.flatMap(
						groups -> causes(groups).stream()
								.filter(other -> other.identity().equals(cause.identity()))
								.findFirst());
	}

	private static Set<String> without(Collection<String> picks, String dropped) {
		Set<String> fewer = new LinkedHashSet<>(picks);
		fewer.remove(dropped);
		return fewer;
	}

	private List<BootCause> causes(Set<String> groups) {
		return causesByGroups.computeIfAbsent(groups, ignored -> {
			String shipper = manifest.groups()
					.keySet()
					.stream()
					.filter(id -> ships(groups, id))
					.findFirst()
					.orElse(null);
			try {
				return evaluate(groups, shipper == null ? null : shippedOverrides(groups));
			} catch (IOException e) {
				return List.of(
						new BootCause(
								Kind.BROKEN_OVERRIDES, shipper, null, null, null, e.getMessage(), List.of(),
								List.of()));
			}
		});
	}

	private boolean ships(Set<String> groups, String group) {
		return groups.contains(group) && overrides.containsKey(group);
	}

	private List<BootCause> evaluate(Set<String> groups, byte[] overrideFile) throws IOException {
		List<String> ordered = manifest.groups().keySet().stream().filter(groups::contains).toList();
		return ClientMods.causes(
				rules, jars, ordered, overrideFile == null ? DependencyOverrides.NONE
						: DependencyOverrides.parse(rules.isFabric(), overrideFile));
	}

	/** The override file a client ends up with: one group's copy, or the partial copies of several merged together. */
	private byte[] shippedOverrides(Set<String> groups) throws IOException {
		List<ShippedMods.OverrideFile> files = manifest.groups()
				.keySet()
				.stream()
				.filter(group -> ships(groups, group))
				.map(overrides::get)
				.toList();
		if (!files.get(0).merge()) return files.get(0).content();
		return merger.merge(rules.overrideFile(), files.stream().map(ShippedMods.OverrideFile::content).toList());
	}

	private List<DeclaredMod> modsOf(String group) {
		List<DeclaredMod> mods = new ArrayList<>();
		for (JarFacts jar : jars.getOrDefault(group, List.of())) {
			for (DeclaredMod mod : jar.mods()) {
				if (rules.loads(mod)) mods.add(mod);
			}
		}
		return mods;
	}

	// ------------------------------------------------------------------ wording

	private BootReport.Problem problem(Finding finding, boolean everyPlatform) {
		List<String> lines = new ArrayList<>();
		describe(finding, lines);
		return new BootReport.Problem(headline(finding, everyPlatform), lines, finding.byDefault);
	}

	private String headline(Finding finding, boolean everyPlatform) {
		String who = "Players";
		if (!finding.picks.isEmpty()) {
			String names = finding.picks.stream()
					.map(group -> "'" + manifest.displayName(group) + "'")
					.collect(Collectors.joining(" and "));
			if (!finding.byDefault) who = "Players who pick " + names;
			else {
				who = "Players who get " + names + ", which " + (finding.picks.size() == 1 ? "is" : "are")
						+ " on by default,";
			}
		}
		String what = finding.cause.stopsTheGame() ? " cannot start the game" : " see a warning on every start";
		String where = everyPlatform ? ""
				: " on " + finding.platforms.stream().map(ClientPlatform::id).collect(Collectors.joining(" and "));
		return who + what + where + ":";
	}

	private void describe(Finding finding, List<String> lines) {
		BootCause cause = finding.cause;
		switch (cause.kind()) {
			case BROKEN_OVERRIDES -> lines.add(
					"The loader cannot read " + rules.overrideFile() + " from group '" + cause.group() + "': "
							+ cause.otherId());
			case UNKNOWN_OVERRIDE_TARGET -> lines.add(
					rules.overrideFile() + " has an override for " + cause.otherId()
							+ ", which they do not get. Ship the override in the group that has the mod.");
			case INCOMPATIBLE -> {
				lines.add(mod(cause) + " does not work with " + versions(cause.found()) + ".");
				suggestConflict(finding, lines);
			}
			case OPTIONAL -> {
				lines.add(
						mod(cause) + " only works with " + wanted(cause) + ", and they get " + versions(cause.found())
								+ ".");
				suggestConflict(finding, lines);
			}
			case REQUIRED -> describeMissing(finding, lines);
		}
		if (allowedOnTheServer(finding)) {
			lines.add(
					"This server allows it in its own " + rules.overrideFile()
							+ ". Ship that override with the pack to allow it for players too.");
		}
	}

	private void describeMissing(Finding finding, List<String> lines) {
		BootCause cause = finding.cause;
		String needs = mod(cause) + " needs " + wanted(cause);
		List<String> holders = groupsWith(cause);
		if (!cause.found().isEmpty()) {
			lines.add(needs + ", and they get " + versions(cause.found()) + ".");
		} else if (!holders.isEmpty()) {
			lines.add(needs + ", and no group they get has it.");
		} else {
			List<String> others = otherVersions(cause);
			lines.add(
					needs + ", and " + (others.isEmpty() ? "no group has it. Add the mod to the pack."
							: "the pack only has version " + String.join(" and ", others) + "."));
		}
		for (String holder : holders) {
			Optional<Set<String>> requires = edited(finding, holder, false);
			if (requires.isEmpty()) continue;
			lines.add(
					"Group '" + holder + "' has it. Set in [groups." + cause.group() + "]: "
							+ toml("requires", requires.get()));
			return;
		}
		if (!holders.isEmpty()) {
			lines.add(
					"Group '" + holders.get(0) + "' has it, but players cannot have it together with '" + cause.group()
							+ "'.");
		}
	}

	private void suggestConflict(Finding finding, List<String> lines) {
		for (Found found : finding.cause.found()) {
			if (found.group() == null || found.group().equals(finding.cause.group())) continue;
			Optional<Set<String>> conflicts = edited(finding, found.group(), true);
			if (conflicts.isEmpty()) continue;
			lines.add(
					"To keep players from picking both, set in [groups." + finding.cause.group() + "]: "
							+ toml("conflicts", conflicts.get()));
			return;
		}
		lines.add("Use versions that work together, or remove one of them.");
	}

	/**
	 * The new value of the cause's group's {@code requires} or {@code conflicts} with {@code other} added, or empty when
	 * the pack would then not publish or the same picks would still not start.
	 */
	private Optional<Set<String>> edited(Finding finding, String other, boolean conflict) {
		String group = finding.cause.group();
		ModpackJsons.CompleteModpackContentFields fields = manifest.toFields();
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields edited = fields.groups.get(group);
		Set<String> value = new LinkedHashSet<>(conflict ? edited.conflicts : edited.requires);
		value.add(other);
		if (conflict) edited.conflicts = value;
		else edited.requires = value;
		GroupManifest changed;
		try {
			changed = GroupManifestValidator.validateForPublish(fields);
		} catch (GroupValidationException refused) {
			return Optional.empty();
		}
		Optional<Set<String>> groups = new PlatformChoices(changed, finding.choices.platform()).with(finding.picks);
		if (conflict) return groups.isEmpty() ? Optional.of(value) : Optional.empty();
		if (groups.isEmpty()) return Optional.empty();
		Set<BootCause.Identity> known = finding.choices.with(finding.picks)
				.map(this::causes)
				.orElse(List.of())
				.stream()
				.map(BootCause::identity)
				.collect(Collectors.toSet());
		known.remove(finding.cause.identity());
		boolean fixed = causes(groups.get()).stream().map(BootCause::identity).allMatch(known::contains);
		return fixed ? Optional.of(value) : Optional.empty();
	}

	private boolean allowedOnTheServer(Finding finding) {
		if (serverOverrides == null || finding.cause.kind() == Kind.BROKEN_OVERRIDES
				|| finding.cause.kind() == Kind.UNKNOWN_OVERRIDE_TARGET) {
			return false;
		}
		Set<String> groups = finding.choices.with(finding.picks).orElse(Set.of());
		if (groups.stream().anyMatch(overrides::containsKey)) return false;
		try {
			return evaluate(groups, serverOverrides).stream()
					.noneMatch(cause -> cause.identity().equals(finding.cause.identity()));
		} catch (IOException unreadable) {
			// The server's own copy is not part of the pack, and its loader already refused to start with it.
			return false;
		}
	}

	private List<String> groupsWith(BootCause cause) {
		return manifest.groups()
				.keySet()
				.stream()
				.filter(
						group -> modsOf(group).stream()
								.anyMatch(
										mod -> answers(mod, cause.otherId())
												&& rules.satisfies(cause.otherId(), mod.version(), cause.ranges())))
				.toList();
	}

	private List<String> otherVersions(BootCause cause) {
		return manifest.groups()
				.keySet()
				.stream()
				.flatMap(group -> modsOf(group).stream())
				.filter(mod -> answers(mod, cause.otherId()))
				.map(DeclaredMod::version)
				.distinct()
				.toList();
	}

	private static boolean answers(DeclaredMod mod, String modId) {
		return mod.id().equals(modId) || mod.provides().contains(modId);
	}

	private static String mod(BootCause cause) {
		String mod = cause.modId() + " " + cause.modVersion();
		return cause.nestedIn() == null ? mod : mod + " (inside " + cause.nestedIn() + ")";
	}

	private static String wanted(BootCause cause) {
		String ranges = cause.ranges().stream().filter(range -> !range.equals("*")).collect(Collectors.joining(" or "));
		return ranges.isEmpty() ? cause.otherId() : cause.otherId() + " " + ranges;
	}

	private static String versions(List<Found> found) {
		return found.stream()
				.map(copy -> copy.modId() + " " + copy.version())
				.distinct()
				.collect(Collectors.joining(" and "));
	}

	private static String toml(String key, Set<String> groups) {
		return key + " = "
				+ groups.stream().map(group -> "\"" + group + "\"").collect(Collectors.joining(", ", "[", "]"));
	}
}
