package pl.skidam.automodpack_core.modpack.generation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.ResolvedSelection;

public final class SelectedTreeComposer {
	private SelectedTreeComposer() {}

	public static ModpackJsons.ModpackContentFields compose(GroupManifest manifest, ResolvedSelection selection) {
		return compose(manifest, selection, null);
	}

	public static ModpackJsons.ModpackContentFields compose(
			GroupManifest manifest,
			ResolvedSelection selection,
			PackTarget packTarget) {
		return compose(manifest, selection.selectedGroups(), packTarget, true);
	}

	public static ModpackJsons.ModpackContentFields composeAll(GroupManifest manifest, PackTarget packTarget) {
		return compose(manifest, new TreeSet<>(manifest.groups().keySet()), packTarget, false);
	}

	private static ModpackJsons.ModpackContentFields compose(
			GroupManifest manifest,
			Collection<String> groupIds,
			PackTarget packTarget,
			boolean resolvePaths) {
		Map<String, GroupManifest.GroupFile> files = new TreeMap<>();
		Map<String, List<ModpackJsons.ModpackContentFields.MergeSource>> mergeLayers = new TreeMap<>();
		for (String groupId : groupIds) {
			if (!manifest.groups().containsKey(groupId)) {
				throw new IllegalArgumentException("Selected group is absent from the catalogue: " + groupId);
			}
		}
		// Follow manifest declaration order (server.toml order) so later optional groups layer predictably on top of main.
		List<String> orderedGroupIds = new ArrayList<>(groupIds.size());
		for (String declared : manifest.groups().keySet()) {
			if (groupIds.contains(declared)) orderedGroupIds.add(declared);
		}
		for (String groupId : orderedGroupIds) {
			GroupManifest.Group group = manifest.groups().get(groupId);
			for (var entry : group.files().entrySet()) {
				if (!resolvePaths) break;
				String path = entry.getKey();
				GroupManifest.GroupFile candidate = entry.getValue();
				GroupManifest.GroupFile previous = files.putIfAbsent(path, candidate);
				if (previous == null) {
					if (candidate.merge()) {
						List<ModpackJsons.ModpackContentFields.MergeSource> sources = new ArrayList<>();
						sources.add(mergeSource(candidate));
						mergeLayers.put(path, sources);
					}
				} else if (previous.merge() && candidate.merge()) {
					mergeLayers.computeIfAbsent(path, k -> new ArrayList<>()).add(mergeSource(candidate));
				} else if (!previous.sameEffectiveState(candidate)) {
					throw new IllegalArgumentException("Selected groups produce conflicting path: " + path);
				}
			}
		}
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> selectedFiles = resolvePaths
				? resolvedItems(files, mergeLayers)
				: allItems(manifest, groupIds);

		ModpackJsons.ModpackContentFields target = new ModpackJsons.ModpackContentFields(selectedFiles);
		target.modpackId = manifest.modpackId();
		target.modpackName = manifest.modpackName();
		target.automodpackVersion = manifest.automodpackVersion();
		target.loader = manifest.loader();
		target.loaderVersion = manifest.loaderVersion();
		target.mcVersion = manifest.mcVersion();
		target.selectedGroups = new LinkedHashSet<>(groupIds);
		if (packTarget != null) {
			if (!manifest.modpackId().equals(packTarget.modpackId())) {
				throw new IllegalArgumentException(
						"Selected target generation identity does not match catalogue modpack ID");
			}
			target.contentToken = packTarget.contentToken();
			target.policySha1 = packTarget.policySha1();
			target.ownershipLedger.digest = packTarget.ledgerDigest();
		}
		return target;
	}

	private static ModpackJsons.ModpackContentFields.MergeSource mergeSource(GroupManifest.GroupFile file) {
		return new ModpackJsons.ModpackContentFields.MergeSource(
				file.sha1(), file.size(), file.editable(), file.murmur());
	}

	private static Set<ModpackJsons.ModpackContentFields.ModpackContentItem> resolvedItems(
			Map<String, GroupManifest.GroupFile> files,
			Map<String, List<ModpackJsons.ModpackContentFields.MergeSource>> mergeLayers) {
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashSet<>();
		for (var entry : files.entrySet()) {
			items.add(item(entry.getKey(), entry.getValue(), mergeLayers.get(entry.getKey())));
		}
		return items;
	}

	private static Set<ModpackJsons.ModpackContentFields.ModpackContentItem> allItems(
			GroupManifest manifest,
			Collection<String> groupIds) {
		Set<ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashSet<>();
		for (String groupId : groupIds) {
			for (var entry : manifest.groups().get(groupId).files().entrySet()) {
				GroupManifest.GroupFile file = entry.getValue();
				List<ModpackJsons.ModpackContentFields.MergeSource> sources = file.merge() ? List.of(mergeSource(file))
						: null;
				items.add(item(entry.getKey(), file, sources));
			}
		}
		return items;
	}

	private static ModpackJsons.ModpackContentFields.ModpackContentItem item(
			String path,
			GroupManifest.GroupFile file,
			List<ModpackJsons.ModpackContentFields.MergeSource> sources) {
		boolean effectiveEditable = file.editable();
		if (file.merge() && sources != null && !sources.isEmpty()) {
			effectiveEditable = true;
			for (var source : sources) {
				if (!source.editable) {
					effectiveEditable = false;
					break;
				}
			}
		}
		return new ModpackJsons.ModpackContentFields.ModpackContentItem(
				path, file.size(), effectiveEditable, file.merge(), file.sha1(), file.murmur(),
				file.merge() ? sources : null);
	}
}
