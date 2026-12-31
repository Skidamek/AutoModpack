package pl.skidam.automodpack.client.ui.screen;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.audio.WaitingMusicPlayer;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedServers;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.ClientOfflineRepair;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.ModpackApply;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.PackSession;
import pl.skidam.automodpack_core.client.PackSwitches;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.OfflineRepair;
import pl.skidam.automodpack_core.update.UpdatePreview;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * The pack-lifecycle entry point the pack manager screens talk to: switch, update, repair, activate, and stop syncing
 * a pack, plus the one background write shape they all share. Every storage, preference, selection, and timeline read
 * lives in {@link PackWorkspace}; this class supplies only the Minecraft-facing flow: the background and client-thread
 * runners, the screen handoffs, and the failure surface.
 */
final class InstalledModpackController {
	private static final Logger LOGGER = LogManager.getLogger(InstalledModpackController.class);

	private volatile ClientStorage storage;
	private final PackWorkspace workspace = new PackWorkspace(
			this::storage, VersionedServers::entryName, VersionedScreen::backgroundTask,
			cause -> Minecraft.getInstance().execute(() -> storageFailure(cause)));

	/** Work that may fail with a checked exception; the background write shape reports it on the screen. */
	@FunctionalInterface
	interface ThrowingRunnable {
		void run() throws Exception;
	}

	/** Opened on first use; ClientStorage.open caches the instance, so a racing second open returns the same one. */
	ClientStorage storage() {
		ClientStorage opened = storage;
		if (opened == null) storage = opened = ClientStorage.current();
		return opened;
	}

	/** The client's packs, preferences, selections, and timeline; screens read domain state through it. */
	PackWorkspace workspace() {
		return workspace;
	}

	/**
	 * The one synchronous background write shape: the work runs off the player thread, the release callback comes
	 * back on the client thread whether the work succeeded or failed, and a failure is reported instead of lost in
	 * the executor. A flow that hands the release to a later preview or update owns it itself and uses
	 * {@link #storageFlow} instead, so it never releases twice.
	 */
	void storageWork(String messageKey, FailureCategory category, Runnable released, ThrowingRunnable work) {
		VersionedScreen.backgroundTask(() -> {
			Throwable thrown = null;
			try {
				work.run();
			} catch (Throwable e) {
				thrown = e;
			} finally {
				releaseOnClient(released);
			}
			if (thrown != null) failure(thrown, messageKey, category);
		});
	}

	/**
	 * The handoff shape: the work starts a preview or update that releases the screen when it finishes or navigates
	 * away, so only a failure before that handoff releases here. Reporting stays the same as {@link #storageWork}.
	 */
	void storageFlow(String messageKey, FailureCategory category, Runnable released, ThrowingRunnable work) {
		VersionedScreen.backgroundTask(() -> {
			try {
				work.run();
			} catch (Throwable e) {
				releaseOnClient(released);
				failure(e, messageKey, category);
			}
		});
	}

	/** {@link #storageFlow} whose failure is one of the storage's. */
	private void storageFlow(Runnable released, ThrowingRunnable work) {
		storageFlow("automodpack.error.storage", FailureCategory.STORAGE, released, work);
	}

	/** Save is the consent moment: the desire lands first, so backing out of the preview still keeps the intent. */
	void switchSelection(PackDocument record, SelectionIntent target, String modpackName, Runnable released) {
		storageFlow("automodpack.error.update", FailureCategory.UPDATE, released, () -> {
			// The prior is read before the desire lands: legacy pointers fall back to this store for their applied selection.
			SelectionIntent applied = workspace.appliedSelection(record.manifest().modpackId());
			workspace.saveSelection(record.manifest().modpackId(), target);
			PackSwitches.switchInstalled(
					storage(), record, applied, target, modpackName, released, LoaderServices.modpackLoader());
		});
	}

	void update(InstalledPacks.Pack pack, Consumer<Boolean> completed) {
		if (!pack.active() && !pack.pending() || !pack.connectionAvailable()) {
			releaseOnClient(() -> completed.accept(false));
			return;
		}
		VersionedScreen.backgroundTask(() -> {
			PackSession updater = null;
			try {
				ModpackSync sync = new ModpackSync(storage(), LoaderServices.modpackLoader());
				SelectedModpackTarget target;
				ModpackSync.Fetched fetched = sync.fetchStored(pack.modpackId(), true);
				try (fetched) {
					target = sync.resolve(fetched, null);
					ModpackSync.Verdict verdict = sync.verdict(target);
					if (!verdict.needsWork()) {
						try {
							ModpackApply.attach(storage(), pack.modpackId());
						} catch (IOException attachError) {
							LOGGER.warn(
									"Modpack {} is attached, but its projection files keep their private copies until the next sync re-links them",
									pack.modpackId(), attachError);
						}
						releaseOnClient(() -> completed.accept(true));
						return;
					}
					updater = new PackSession(
							storage(), LoaderServices.modpackLoader(), target,
							PackSession.Source.live(fetched.connection(), fetched.takeTransport()));
				}
				// An explicitly requested sync ends attached whatever it had to do; for an attached pack both clears are no-ops.
				updater.requestAttach();
				// The outcome is honest: APPLIED only when the update ran inline; a review owns the screen, a restart was deferred, or the flow failed otherwise.
				PackSession.UpdateOutcome outcome = updater.processModpackUpdate(false);
				releaseOnClient(() -> completed.accept(outcome == PackSession.UpdateOutcome.APPLIED));
			} catch (ModpackSync.FetchFailure e) {
				if (updater != null) updater.close();
				if (!e.serverUnreachable()) {
					releaseOnClient(() -> completed.accept(false));
					failure(
							e, "automodpack.error.update", FailureCategory.UPDATE,
							Throwables.findCause(e, HeadMovedBackwardsException.class) != null
									? () -> update(pack, completed)
									: null);
					return;
				}
				LOGGER.info("Modpack server is unreachable; skipping sync for {}", pack.modpackId());
				LOGGER.debug("Server unreachable during sync", e.failure());
				boolean attachedLocally = false;
				if (pack.detached()) {
					try {
						ModpackApply.attach(storage(), pack.modpackId());
						attachedLocally = true;
					} catch (IOException attachError) {
						LOGGER.warn(
								"Could not re-attach modpack {} while the server is unreachable", pack.modpackId(),
								attachError);
					}
				}
				boolean result = attachedLocally;
				releaseOnClient(() -> {
					VersionedToasts.add(
							VersionedText.text("automodpack.error.connection"), VersionedText.literal(pack.name()));
					completed.accept(result);
				});
			} catch (Exception e) {
				if (updater != null) updater.close();
				releaseOnClient(() -> completed.accept(false));
				failure(
						e, "automodpack.error.update", FailureCategory.UPDATE,
						Throwables.findCause(e, HeadMovedBackwardsException.class) != null
								? () -> update(pack, completed)
								: null);
			}
		});
	}

	/** Declares local sovereignty for the active pack: a pure local statement that stops every sync until the player explicitly syncs again. */
	void stopSyncing(InstalledPacks.Pack pack, Runnable completed) {
		storageWork(
				"automodpack.error.storage", FailureCategory.STORAGE, completed,
				() -> workspace.stopSyncing(pack.modpackId()));
	}

	/** Writes the pack for other launchers; the toast names both files even when the player has left the screen by then. */
	private void export(InstalledPacks.Pack pack, Runnable completed) {
		storageWork("automodpack.error.export", FailureCategory.STORAGE, completed, () -> {
			Path mrpack = workspace.exportPacks(pack).mrpack().file();
			// The second file differs only in its ending, and one toast line holds no second path.
			String shown = storage().gameDirectory().relativize(mrpack) + " + .zip";
			releaseOnClient(
					() -> VersionedToasts
							.add(VersionedText.text("automodpack.management.exported"), VersionedText.literal(shown)));
		});
	}

	void repair(Screen parent, InstalledPacks.Pack pack, Consumer<Boolean> completed) {
		if (!pack.active()) {
			releaseOnClient(() -> completed.accept(false));
			return;
		}
		storageFlow("automodpack.error.repair", FailureCategory.STORAGE, () -> completed.accept(false), () -> {
			ClientOfflineRepair repair = new ClientOfflineRepair(storage(), LoaderServices.modpackLoader());
			OfflineRepair.Prepared prepared = repair.inspect();
			releaseOnClient(
					() -> ScreenImpl.setScreen(
							new OfflineRepairScreen(
									parent, pack.name(), repair, prepared,
									pack.connectionAvailable() ? () -> update(pack, completed) : null,
									() -> completed.accept(false))));
		});
	}

	void activate(InstalledPacks.Pack pack, Runnable released) {
		storageFlow("automodpack.error.corruptState", FailureCategory.CORRUPT_STATE, released, () -> {
			SelectionIntent desired = workspace.selection(pack.modpackId());
			PackSwitches.switchInstalled(
					storage(), pack.record(), workspace.appliedSelection(pack.modpackId()),
					desired == null ? SelectionIntent.DEFAULTS : desired, pack.name(), released,
					LoaderServices.modpackLoader());
		});
	}

	void releaseOnClient(Runnable released) {
		Minecraft.getInstance().execute(released);
	}

	static void storageFailure(Throwable cause) {
		failure(cause, "automodpack.error.storage", FailureCategory.STORAGE);
	}

	static void failure(Throwable cause, String messageKey, FailureCategory category) {
		failure(cause, messageKey, category, null);
	}

	static void failure(Throwable cause, String messageKey, FailureCategory category, Runnable retryAction) {
		ScreenManager.failure(
				FailureRequest.of(cause, messageKey, category, FailureDestination.CURRENT_SCREEN, retryAction));
	}

	// The screen-facing lifecycle entry points; every projection and mutation behind them lives in the workspace.

	void openHistory(InstalledPacks.Pack pack, Runnable released) {
		String modpackId = pack.modpackId();
		storageFlow(released, () -> {
			PackWorkspace.HistoryView view = workspace.history(modpackId);
			BiConsumer<JournalEntry, Runnable> restore = view.activePack()
					? (entry, done) -> PackSwitches.rollbackInstalled(storage(), modpackId, entry, pack.name(), () -> {
						done.run();
						released.run();
					}, LoaderServices.modpackLoader())
					: null;
			ScreenManager.history(
					new HistoryViewRequest(
							view.journal(), view.currentSeq(), pack.name(), released, view.restorableSeqs(), restore));
		});
	}

	/** The restart footer only offers the action; consent is the same removal preview the pack manager uses, one pack at a time. */
	void offerStalePackRemoval(Runnable completed) {
		storageFlow(completed, () -> previewStaleRemoval(workspace.stalePacks(), 0, completed));
	}

	/** Builds one pack's removal preview off the player thread and offers it on the client thread; forgetting it goes on to the next pack. */
	private void previewStaleRemoval(List<InstalledPacks.Stale> stale, int index, Runnable completed)
			throws IOException {
		if (index >= stale.size()) {
			releaseOnClient(completed);
			return;
		}
		InstalledPacks.Stale pack = stale.get(index);
		PackDocument record = workspace.newestRecord(pack.modpackId());
		if (record == null) throw new IOException("Stale pack has no installed generation: " + pack.modpackId());
		UpdatePreview preview = PackWorkspace.removalPreview(
				pack.modpackId(), record, ChangeSet.catalogue(record.manifest(), ChangeSet.Kind.REMOVED));
		showRemoval(preview, pack.modpackId(), pack.name(), completed, () -> storageFlow(completed, () -> {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			workspace.forget(pack.modpackId());
			// Still on the background task: read the next pack here instead of blocking the render thread.
			previewStaleRemoval(stale, index + 1, completed);
		}));
	}

	/** Shows what removing a pack deletes; {@code released} runs when the player backs out or nothing could be shown. */
	private void showRemoval(
			UpdatePreview preview,
			String modpackId,
			String name,
			Runnable released,
			Runnable confirmed) {
		String origin = workspace.originFor(modpackId);
		releaseOnClient(() -> {
			PreviewPayload payload = PreviewPayload.storageRemoval(preview, name, origin, null, confirmed, released);
			if (!ScreenManager.preview(payload)) released.run();
		});
	}

	/** Restores behind the wait screen, which hands over to the restart screen or, when nothing needs one, to {@code restoredLive}. */
	void restoreState(ClientStateJournal.Snapshot snapshot, Runnable restoredLive) {
		ScreenManager.waiting();
		// The player already confirmed and the work is local, so Cancel stays off from the first frame.
		WorkStatus.phase(WorkStatus.Phase.APPLYING);
		storageFlow(
				() -> {},
				() -> new PackSession(storage(), LoaderServices.modpackLoader(), null, PackSession.Source.offline())
						.restoreState(snapshot.seq(), restoredLive));
	}

	void deactivate(InstalledPacks.Pack pack, Runnable released, Runnable completed) {
		removeActive(pack, true, released, completed);
	}

	void remove(InstalledPacks.Pack pack, Runnable released, Runnable removed) {
		if (pack.active()) {
			removeActive(pack, false, released, removed);
			return;
		}
		storageFlow(released, () -> {
			UpdatePreview preview = PackWorkspace.removalPreview(pack.modpackId(), pack.record(), ChangeSet.empty());
			showRemoval(preview, pack.modpackId(), pack.name(), released, () -> forget(pack, released, removed));
		});
	}

	private void removeActive(InstalledPacks.Pack pack, boolean deactivation, Runnable released, Runnable removed) {
		storageFlow(
				released,
				() -> new PackSession(storage(), LoaderServices.modpackLoader(), null, PackSession.Source.offline())
						.removeOrDeactivate(deactivation, pack.name(), released, removed));
	}

	private void forget(InstalledPacks.Pack pack, Runnable released, Runnable removed) {
		storageFlow(released, () -> {
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			workspace.forget(pack.modpackId());
			releaseOnClient(() -> {
				released.run();
				removed.run();
			});
		});
	}

	/** Reads a pack again after its state changed; nulls when it is gone. */
	void reopen(String modpackId, BiConsumer<InstalledPacks.Pack, PackWorkspace.PackFacts> opened) {
		VersionedScreen.backgroundTask(() -> {
			InstalledPacks.Pack next = workspace.installedPack(modpackId);
			PackWorkspace.PackFacts facts = next == null ? null : workspace.packFacts(next);
			releaseOnClient(() -> opened.accept(next, facts));
		});
	}

	void openFiles(Screen parent, InstalledPacks.Pack pack) {
		GroupManifest manifest = pack.record().manifest();
		String tooltip = VersionedText.str("automodpack.management.exportTooltip");
		if (!manifest.mergedPaths().isEmpty()) {
			tooltip += " " + VersionedText.str("automodpack.management.exportMergedTooltip");
		}
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						parent, VersionedText.text("automodpack.files.title", pack.name()),
						VersionedText.text("automodpack.files.description"), ChangeSet.catalogue(manifest),
						PackWorkspace.groupNames(manifest)).withMerged(manifest.mergedPaths())
						.withWork(
								new ChangeBrowserScreen.BrowserWork(
										VersionedText.text("automodpack.management.export"),
										VersionedText.literal(tooltip), released -> export(pack, released))));
	}

	WaitingMusicPlayer waitingMusicPlayer() {
		return new WaitingMusicPlayer(this::storage);
	}
}
