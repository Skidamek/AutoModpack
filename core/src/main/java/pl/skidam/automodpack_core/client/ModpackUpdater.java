package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.GenerationHistory;

/**
 * The public client entry type over {@link PackSession}: it keeps the static lifecycle factories the loader and screens
 * already name, while every reviewed flow runs in the session gate.
 */
public class ModpackUpdater extends PackSession {

	public ModpackUpdater(ClientStorage storage, ModpackLoaderService modpackLoader, SelectedModpackTarget target,
			Source source) {
		super(storage, modpackLoader, target, source.connection(), source.transport(), source.storedModpackId(),
				source.storedMayAskUser());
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
		rollBack(storage, () -> {
			SelectionIntent expectedPrior = new ClientGenerationStore(storage)
					.appliedSelection(targetDocument.manifest().modpackId())
					.orElse(null);
			return SelectedModpackTarget
					.prepare(targetDocument, expectedPrior, targetSelection, ClientPlatform.effective(targetSelection));
		}, modpackName, released, modpackLoader);
	}

	public static void rollbackInstalled(
			ClientStorage storage,
			String modpackId,
			JournalEntry entry,
			String modpackName,
			Runnable released,
			ModpackLoaderService modpackLoader) {
		rollBack(
				storage, () -> GenerationHistory.load(storage, modpackId).rollbackTarget(entry), modpackName, released,
				modpackLoader);
	}

	/** Goes to a version kept on this computer, always behind a preview, and leaves the pack detached. */
	private static void rollBack(
			ClientStorage storage,
			TargetSource target,
			String modpackName,
			Runnable released,
			ModpackLoaderService modpackLoader) {
		background(
				target, storage, modpackLoader, Source.offline(),
				updater -> updater.select(updater.apply::planRollback, modpackName, released, true), released);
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
				PackVisits.awaitLeave();
				updater = new ModpackUpdater(storage, modpackLoader, target.get(), source);
				flow.run(updater);
			} catch (Exception e) {
				if (updater != null) updater.close();
				ScreenManager.clientThread(released);
				if (updater == null || !updater.abortedByPlayer(e)) showUpdateFailure(e);
			}
		});
	}
}
