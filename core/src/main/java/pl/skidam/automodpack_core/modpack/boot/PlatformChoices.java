package pl.skidam.automodpack_core.modpack.boot;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver.SelectionUpdate;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;

/** The group choices players of one platform have, each answered by the resolver the client itself uses. */
final class PlatformChoices {
	private final GroupManifest manifest;
	private final ClientPlatform platform;
	/** A player who switched off everything they can. */
	private final SelectionIntent least;
	private final Set<String> always = new LinkedHashSet<>();
	private final Map<Set<String>, Optional<Set<String>>> answers = new HashMap<>();
	/** The groups of each category a player has to pick one of. */
	private final Map<String, List<String>> forcedPicks = new LinkedHashMap<>();

	PlatformChoices(GroupManifest manifest, ClientPlatform platform) {
		this.manifest = manifest;
		this.platform = platform;
		Set<String> off = new TreeSet<>();
		for (var entry : manifest.groups().entrySet()) {
			String id = entry.getKey();
			GroupManifest.Group group = entry.getValue();
			if (group.alwaysInstalled() && group.supports(platform)) always.addAll(manifest.activationClosure(id));
			if (isForced(id)) continue;
			if (group.selection() == GroupSelectionMode.RECOMMENDED) off.add(id);
		}
		for (String category : manifest.categories().keySet()) {
			List<String> members = manifest.groupsOf(category).stream().filter(this::isForced).toList();
			if (!members.isEmpty()) forcedPicks.put(category, members);
		}
		least = new SelectionIntent(Set.of(), off);
	}

	ClientPlatform platform() {
		return platform;
	}

	Set<String> always() {
		return always;
	}

	Collection<List<String>> forcedPicks() {
		return forcedPicks.values();
	}

	/** Whether a player only swaps this group for another one of its category, and never goes without. */
	boolean isForced(String group) {
		GroupManifest.Category category = manifest.categoryOf(group);
		return category != null && category.pick() == CategoryPickMode.EXACTLY_ONE
				&& manifest.groups().get(group).selection().choosable();
	}

	/** The groups a player gets who switches on nothing but {@code picks}, or empty when nobody can have them all. */
	Optional<Set<String>> with(Collection<String> picks) {
		return answers.computeIfAbsent(new LinkedHashSet<>(picks), this::resolve);
	}

	private Optional<Set<String>> resolve(Set<String> picks) {
		SelectionIntent intent = least;
		for (String pick : picks) {
			SelectionUpdate update = GroupSelectionResolver.activateGroup(manifest, intent, pick, platform);
			if (!update.ok()) return Optional.empty();
			intent = update.intent();
		}
		return groups(intent).filter(groups -> groups.containsAll(picks));
	}

	/** The groups a player gets who changes nothing. */
	Optional<Set<String>> byDefault() {
		return groups(SelectionIntent.DEFAULTS);
	}

	private Optional<Set<String>> groups(SelectionIntent intent) {
		try {
			return Optional.of(GroupSelectionResolver.resolve(manifest, intent, platform).selectedGroups());
		} catch (SelectionResolutionException impossible) {
			return Optional.empty();
		}
	}
}
