package pl.skidam.automodpack_core.modpack.boot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.loader.ModRequirement;
import pl.skidam.automodpack_core.modpack.boot.BootCause.Found;
import pl.skidam.automodpack_core.modpack.boot.BootCause.Kind;

/**
 * Every mod one client gets, and the reasons its loader would refuse them. The loader picks one jar per mod id and may
 * prefer a nested copy, so a rule counts as broken only when no copy it could pick satisfies it.
 */
final class ClientMods {
	/** One copy of a mod the loader can pick; a null group is one every client has. */
	private record Copy(String group, String jarName, DeclaredMod mod, List<ModRequirement> requirements) {
		boolean isRoot() {
			return !mod.nested();
		}

		boolean answersTo(String id) {
			return mod.id().equals(id) || mod.provides().contains(id);
		}

		Found found() {
			return new Found(group, mod.id(), mod.version());
		}
	}

	private final BootRules rules;
	private final Map<String, List<Copy>> byId = new LinkedHashMap<>();
	private final Map<String, List<Copy>> byAnyId = new LinkedHashMap<>();
	/** Mods Fabric leaves out on a client; it then drops the rules that ask for them. */
	private final Map<String, List<Copy>> serverOnly = new LinkedHashMap<>();
	/** Nested copies the loader cannot pick, because something they need is missing. */
	private final Set<Copy> unusable = new HashSet<>();

	private ClientMods(BootRules rules) {
		this.rules = rules;
	}

	static List<BootCause> causes(
			BootRules rules,
			Map<String, List<JarFacts>> jarsByGroup,
			Collection<String> groups,
			DependencyOverrides overrides) {
		ClientMods client = new ClientMods(rules);
		client.addProvided(overrides);
		client.addJars(jarsByGroup, groups, overrides);
		client.findUnusable();
		Set<String> loaded = new LinkedHashSet<>();
		List<BootCause> causes = client.brokenRequirements(loaded);
		client.addClashes(loaded, causes);
		// Every client has AutoModpack's own mods already, so nothing about them is the pack's to fix.
		causes.removeIf(cause -> cause.group() == null);
		for (String target : overrides.warnedTargets()) {
			if (!client.byId.containsKey(target)) {
				causes.add(
						new BootCause(
								Kind.UNKNOWN_OVERRIDE_TARGET, null, null, null, null, target, List.of(), List.of()));
			}
		}
		return causes;
	}

	private void addProvided(DependencyOverrides overrides) {
		rules.provided()
				.forEach(
						(id, version) -> add(
								new Copy(
										null, null,
										new DeclaredMod(
												null, id, version, Set.of(), ModEnvironment.UNIVERSAL, false,
												List.of()),
										List.of())));
		for (DeclaredMod mod : rules.ownMods()) {
			if (mod.nested()) add(new Copy(null, null, mod, overrides.apply(mod)));
		}
	}

	private void addJars(
			Map<String, List<JarFacts>> jarsByGroup,
			Collection<String> groups,
			DependencyOverrides overrides) {
		Set<String> seen = new HashSet<>();
		List<Copy> throughConnector = new ArrayList<>();
		boolean connector = false;
		for (String group : groups) {
			for (JarFacts jar : jarsByGroup.getOrDefault(group, List.of())) {
				if (jar.hash() != null && !seen.add(jar.hash())) continue;
				String jarName = jar.path() == null ? null : jar.path().getFileName().toString();
				boolean leftOut = rules.isFabric() && jar.environment() == ModEnvironment.SERVER;
				for (DeclaredMod mod : jar.mods()) {
					if (rules.loadsThroughConnector(mod)) {
						throughConnector.add(new Copy(group, jarName, mod, List.of()));
					}
					if (!rules.loads(mod)) continue;
					connector |= BootRules.isConnector(mod);
					Copy copy = new Copy(group, jarName, mod, overrides.apply(mod));
					if (leftOut || mod.environment() == ModEnvironment.SERVER) {
						serverOnly.computeIfAbsent(mod.id(), ignored -> new ArrayList<>()).add(copy);
					} else {
						add(copy);
					}
				}
			}
		}
		if (connector) throughConnector.forEach(this::add);
	}

	private void add(Copy copy) {
		byId.computeIfAbsent(copy.mod().id(), ignored -> new ArrayList<>()).add(copy);
		Set<String> ids = new LinkedHashSet<>(copy.mod().provides());
		ids.add(copy.mod().id());
		for (String id : ids) byAnyId.computeIfAbsent(id, ignored -> new ArrayList<>()).add(copy);
	}

	private List<Copy> matching(ModRequirement requirement) {
		return byAnyId.getOrDefault(requirement.modId(), List.of())
				.stream()
				.filter(copy -> rules.satisfies(requirement.modId(), copy.mod().version(), requirement.ranges()))
				.toList();
	}

	private boolean isMet(ModRequirement requirement) {
		if (matching(requirement).stream().anyMatch(copy -> !unusable.contains(copy))) return true;
		if (byAnyId.containsKey(requirement.modId())) return false;
		return serverOnly.getOrDefault(requirement.modId(), List.of())
				.stream()
				.anyMatch(copy -> rules.satisfies(requirement.modId(), copy.mod().version(), requirement.ranges()));
	}

	private List<ModRequirement> unmet(Copy copy) {
		return copy.requirements()
				.stream()
				.filter(requirement -> requirement.kind() == ModRequirement.Kind.REQUIRED && !isMet(requirement))
				.toList();
	}

	private void findUnusable() {
		for (boolean changed = true; changed;) {
			changed = false;
			for (List<Copy> copies : byId.values()) {
				for (Copy copy : copies) {
					if (copy.isRoot() || unusable.contains(copy) || unmet(copy).isEmpty()) continue;
					unusable.add(copy);
					changed = true;
				}
			}
		}
	}

	/** Walks every mod the loader has to load, collecting their ids into {@code loaded}. */
	private List<BootCause> brokenRequirements(Set<String> loaded) {
		List<BootCause> causes = new ArrayList<>();
		ArrayDeque<String> queue = new ArrayDeque<>();
		for (var entry : byId.entrySet()) {
			// Fabric skips a nested mod nobody needs; FML loads every mod it finds.
			if (!rules.isFabric() || entry.getValue().stream().anyMatch(Copy::isRoot)) queue.add(entry.getKey());
		}
		while (!queue.isEmpty()) {
			String id = queue.removeFirst();
			if (!loaded.add(id)) continue;
			List<Copy> copies = byId.get(id);
			if (copies.stream().allMatch(copy -> !unmet(copy).isEmpty())) {
				Copy copy = copies.stream().filter(Copy::isRoot).findFirst().orElse(copies.get(0));
				for (ModRequirement requirement : unmet(copy)) {
					// A copy that only fails because of its own requirement is reported by that requirement.
					List<Copy> broken = matching(requirement);
					if (broken.isEmpty()) causes.add(cause(Kind.REQUIRED, copy, requirement, present(requirement)));
					else queue.add(broken.get(0).mod().id());
				}
			} else if (copies.size() == 1) {
				for (ModRequirement requirement : copies.get(0).requirements()) {
					if (requirement.kind() != ModRequirement.Kind.REQUIRED) continue;
					List<String> ids = matching(requirement).stream().map(copy -> copy.mod().id()).distinct().toList();
					if (ids.size() == 1) queue.add(ids.get(0));
				}
			}
		}
		return causes;
	}

	private List<Found> present(ModRequirement requirement) {
		return byAnyId.getOrDefault(requirement.modId(), List.of()).stream().map(Copy::found).distinct().toList();
	}

	private void addClashes(Set<String> loaded, List<BootCause> causes) {
		for (String id : loaded) {
			List<Copy> copies = usable(id);
			if (copies.isEmpty()) continue;
			for (ModRequirement requirement : copies.get(0).requirements()) {
				if (requirement.kind() == ModRequirement.Kind.REQUIRED) continue;
				List<String> others = byAnyId.getOrDefault(requirement.modId(), List.of())
						.stream()
						.map(copy -> copy.mod().id())
						.distinct()
						.filter(other -> !other.equals(id) && loaded.contains(other))
						.toList();
				for (String other : others) {
					List<Copy> otherCopies = usable(other);
					if (otherCopies.isEmpty() || !otherCopies.stream()
							.allMatch(b -> copies.stream().allMatch(a -> clash(a, b, requirement.kind())))) {
						continue;
					}
					Kind kind = requirement.kind() == ModRequirement.Kind.OPTIONAL ? Kind.OPTIONAL : Kind.INCOMPATIBLE;
					// Every copy clashes on its own too, with whoever gets only that one.
					for (Found found : otherCopies.stream().map(Copy::found).distinct().toList()) {
						causes.add(cause(kind, copies.get(0), requirement, List.of(found)));
					}
				}
			}
		}
	}

	private List<Copy> usable(String id) {
		return byId.get(id).stream().filter(copy -> !unusable.contains(copy)).toList();
	}

	private boolean clash(Copy copy, Copy other, ModRequirement.Kind kind) {
		return copy.requirements()
				.stream()
				.anyMatch(
						requirement -> requirement.kind() == kind && other.answersTo(requirement.modId())
								&& clashes(rules, requirement, other.mod().version()));
	}

	/** Whether a present mod of this version breaks an optional or incompatible rule. */
	static boolean clashes(BootRules rules, ModRequirement requirement, String version) {
		if (version.equals(BootRules.ANY_VERSION)) return false;
		return rules.satisfies(
				requirement.modId(), version,
				requirement.ranges()) == (requirement.kind() == ModRequirement.Kind.INCOMPATIBLE);
	}

	private static BootCause cause(Kind kind, Copy copy, ModRequirement requirement, List<Found> found) {
		return new BootCause(
				kind, copy.group(), copy.mod().id(), copy.mod().version(), copy.isRoot() ? null : copy.jarName(),
				requirement.modId(), requirement.ranges(), found);
	}
}
