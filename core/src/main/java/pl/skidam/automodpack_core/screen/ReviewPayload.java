package pl.skidam.automodpack_core.screen;

import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.net.DownloadSource;

/**
 * The first-install welcome snapshot: everything the confirm screen renders, settled before the screen opens, plus the
 * {@link ReviewConsent} it may drive. An empty {@code uncachedTargetBytes} means the download cost could not be
 * measured; the screen hides the stat instead of failing the review over it. {@code versionSwitch} names the game or
 * loader switch installing the pack brings, so the one confirm screen warns about it.
 */
public record ReviewPayload(
		SelectedModpackTarget target,
		ChangeSet catalogue,
		List<JournalEntry> patchNotes,
		String origin,
		List<String> unverifiedJarPaths,
		SourceCounts sourceCounts,
		List<String> firstInstallLocalModPaths,
		OptionalLong uncachedTargetBytes,
		boolean keepExistingMods,
		boolean launchWritesUnverified,
		Set<DownloadSource.Provider> unreachableProviders,
		VersionSwitchNotice versionSwitch,
		ReviewConsent actions) {

	public ReviewPayload {
		unreachableProviders = unreachableProviders == null ? Set.of() : Set.copyOf(unreachableProviders);
		versionSwitch = versionSwitch == null ? VersionSwitchNotice.NONE : versionSwitch;
	}
}
