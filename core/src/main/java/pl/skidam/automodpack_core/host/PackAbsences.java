package pl.skidam.automodpack_core.host;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.PackAbsence.Kind;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectionResolutionException;

/** Judges whether a pack hands a default client any file, and warns about groups that never reach one. */
public final class PackAbsences {
	private static final Logger LOGGER = LogManager.getLogger(PackAbsences.class);

	private PackAbsences() {}

	/**
	 * Why this candidate must never be published, or null when it may. Scanning whatever is on disk is the scanner's
	 * whole job and a zero-file manifest is a truthful answer to it; refusing to publish one is a separate policy, and
	 * it lives here so a caller that only wants to look at the candidate is never refused one.
	 */
	static PackAbsence refuse(ModpackCandidate candidate) {
		GroupManifest manifest = candidate.manifest();
		if (manifest.groups().values().stream().allMatch(group -> group.files().isEmpty())) {
			return candidate.exclusions().isEmpty() ? new PackAbsence(
					Kind.NOTHING_FOUND,
					"Nothing to sync: the scan found no publishable file for any of the " + manifest.groups().size()
							+ " configured groups (" + String.join(", ", manifest.groups().keySet())
							+ "). Install mods on the server, or check the from-server rules and the group directories under host-modpack/.")
					: new PackAbsence(
							Kind.ALL_EXCLUDED, "Nothing to sync: all " + candidate.exclusions().size()
									+ " files the scan found were excluded from the modpack. Check the exclude rules; the AutoModpack jar and server-side-only mods are never published.");
		}
		return absenceOf(manifest);
	}

	/**
	 * Why a generation would hand no default client any file, or null when it serves one. The selection story is the
	 * same for a refused publication and a loaded journal, so both verdicts come from here: the flags decide who
	 * receives the pack, and only the files decide whether that reception is empty - an empty group holding the flags
	 * satisfies nobody.
	 */
	public static PackAbsence absenceOf(GroupManifest manifest) {
		if (manifest.groups().values().stream().allMatch(group -> group.files().isEmpty())) {
			return new PackAbsence(
					Kind.NOTHING_FOUND,
					"Nothing to sync: the published generation holds no files for any of the "
							+ manifest.groups().size() + " configured groups ("
							+ String.join(", ", manifest.groups().keySet()) + ").");
		}
		Set<String> defaultActive = defaultSelectedGroups(manifest);
		boolean anyDefaultHasFiles = defaultActive.stream()
				.anyMatch(id -> !manifest.groups().get(id).files().isEmpty());
		if (!anyDefaultHasFiles) {
			return new PackAbsence(
					Kind.NOTHING_SELECTED, "Nothing to sync: the modpack holds " + fileCount(manifest)
							+ " files, but no group selected by default carries any of them. Mark a group that carries files REQUIRED or RECOMMENDED.");
		}
		return null;
	}

	private static Set<String> defaultSelectedGroups(GroupManifest manifest) {
		Set<String> active = new HashSet<>();
		for (ClientPlatform platform : manifest.coveredPlatforms()) {
			try {
				active.addAll(SelectedModpackTarget.resolveDefault(manifest, platform).selectedGroups());
			} catch (SelectionResolutionException invalidDefaults) {
				LOGGER.warn(
						"Default group selection is invalid on {}; it contributes nothing to the absence check: {}",
						platform.id(), invalidDefaults.errors());
			}
		}
		return active;
	}

	static void warnUnusableSelectedGroups(GroupManifest manifest) {
		Set<String> reachableFromSelectable = new HashSet<>();
		for (var entry : manifest.groups().entrySet()) {
			if (entry.getValue().selection().automatic()) continue;
			reachableFromSelectable.addAll(manifest.activationClosure(entry.getKey()));
		}
		for (var entry : manifest.groups().entrySet()) {
			GroupManifest.Group group = entry.getValue();
			if (group.selection().automatic() && !reachableFromSelectable.contains(entry.getKey())) {
				LOGGER.warn(
						"Group '{}' is AUTOMATIC but no other group requires it; it will never be installed",
						entry.getKey());
			} else if (group.arrivesSelected() && group.files().isEmpty()) {
				LOGGER.warn(
						"Group '{}' is {} but carries no files; a default client receives nothing through it",
						entry.getKey(), group.selection().name().toLowerCase(Locale.ROOT));
			}
		}
	}

	static int fileCount(GroupManifest manifest) {
		return manifest.groups().values().stream().mapToInt(group -> group.files().size()).sum();
	}
}
