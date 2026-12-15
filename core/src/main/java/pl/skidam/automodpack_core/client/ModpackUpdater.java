package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.launchers.LauncherVersionDirectory;
import pl.skidam.automodpack_core.launchers.PrismMetaDirectory;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * The public client entry type over {@link PackSession}: it keeps the static lifecycle factories the loader and screens
 * already name, while every reviewed flow runs in the session gate.
 */
public class ModpackUpdater extends PackSession {

	public ModpackUpdater(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			Source source) {
		this(storage, modpackLoader, target, source, new PrismMetaDirectory());
	}

	ModpackUpdater(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			Source source, LauncherVersionDirectory launcherVersions) {
		super(storage, modpackLoader, target, source.connection(), source.transport(), source.storedModpackId(),
				source.storedMayAskUser(), launcherVersions);
	}

	public static void switchInstalled(
			ClientStorage storage,
			PackDocument record,
			SelectionIntent expectedSelection,
			SelectionIntent targetSelection,
			String modpackName,
			Runnable released,
			ModpackLoaderService modpackLoader) {
		background(
				() -> SelectedModpackTarget
						.prepare(record, expectedSelection, targetSelection, ClientPlatform.effective(targetSelection)),
				storage, modpackLoader, new Source(null, null, record.manifest().modpackId(), true),
				updater -> updater.select(updater.apply::planSwitch, modpackName, released, false), released);
	}

	/**
	 * Switches to one already installed generation entirely from local content and leaves the pack detached. The target
	 * was resolved offline by {@link WorldModpackGuard}; the rollback plan verifies the CAS without a server and commits
	 * with {@code detached = true}.
	 */
	public static void switchInstalledDetached(
			ClientStorage storage,
			PackDocument targetDocument,
			SelectionIntent targetSelection,
			String modpackName,
			Runnable released,
			ModpackLoaderService modpackLoader) {
		background(() -> {
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			SelectionIntent expectedPrior = generations.appliedSelection(targetDocument.manifest().modpackId())
					.orElse(null);
			return SelectedModpackTarget
					.prepare(targetDocument, expectedPrior, targetSelection, ClientPlatform.effective(targetSelection));
		}, storage, modpackLoader, Source.offline(),
				updater -> updater.select(updater.apply::planRollback, modpackName, released, true), released);
	}

	public static void rollbackInstalled(
			ClientStorage storage,
			String modpackId,
			JournalEntry entry,
			String modpackName,
			Runnable released,
			ModpackLoaderService modpackLoader) {
		background(
				() -> new ClientGenerationStore(storage).rollbackTarget(modpackId, entry), storage, modpackLoader,
				Source.offline(), updater -> updater.select(updater.apply::planRollback, modpackName, released, true),
				released);
	}

	private interface TargetSource {
		SelectedModpackTarget get() throws Exception;
	}

	@FunctionalInterface
	private interface Flow {
		void run(ModpackUpdater updater) throws Exception;
	}

	private static void background(
			TargetSource target,
			ClientStorage storage,
			ModpackLoaderService modpackLoader,
			Source source,
			Flow flow,
			Runnable released) {
		executor().execute(() -> {
			ModpackUpdater updater = null;
			try {
				updater = new ModpackUpdater(storage, modpackLoader, target.get(), source);
				flow.run(updater);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(released);
				showUpdateFailure(e);
			}
		});
	}
}
