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

/** The screens' way to another version of an installed pack; each one runs its own {@link PackSession} in the background. */
public final class PackSwitches {
	private PackSwitches() {}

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
				storage, modpackLoader, new PackSession.Source(null, null, record.manifest().modpackId(), true),
				session -> session.switchPack(modpackName, released), released);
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
				target, storage, modpackLoader, PackSession.Source.offline(),
				session -> session.rollBack(modpackName, released), released);
	}

	private interface TargetSource {
		SelectedModpackTarget get() throws Exception;
	}

	@FunctionalInterface
	private interface Flow {
		void run(PackSession session) throws Exception;
	}

	private static void background(
			TargetSource target,
			ClientStorage storage,
			ModpackLoaderService modpackLoader,
			PackSession.Source source,
			Flow flow,
			Runnable released) {
		PackSession.executor().execute(() -> {
			PackSession session = null;
			try {
				PackVisits.awaitLeave();
				session = new PackSession(storage, modpackLoader, target.get(), source);
				flow.run(session);
			} catch (Exception e) {
				if (session != null) session.close();
				ScreenManager.clientThread(released);
				if (session == null || !session.abortedByPlayer(e)) PackSession.showUpdateFailure(e);
			}
		});
	}
}
