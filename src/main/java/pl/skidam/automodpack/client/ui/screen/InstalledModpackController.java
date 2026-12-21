package pl.skidam.automodpack.client.ui.screen;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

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
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.client.ReLauncher;
import pl.skidam.automodpack_core.client.UpdateRecovery;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.OfflineRepair;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdatePreview;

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
			cause -> Minecraft.getInstance()
					.execute(() -> failure(cause, "automodpack.error.storage", FailureCategory.STORAGE)));

	InstalledModpackController() {}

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

	/** Save is the consent moment: the desire lands first, so backing out of the preview still keeps the intent. */
	void switchSelection(PackDocument record, SelectionIntent target, String modpackName, Runnable released) {
		VersionedScreen.backgroundTask(() -> {
			try {
				// The prior is read before the desire lands: legacy pointers fall back to this store for their applied selection.
				SelectionIntent applied = workspace.appliedSelection(record.manifest().modpackId());
				workspace.saveSelection(record.manifest().modpackId(), target);
				ModpackUpdater.switchInstalled(
						storage(), record, applied, target, modpackName, released, LoaderServices.modpackLoader());
			} catch (Throwable e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.update", FailureCategory.UPDATE);
			}
		});
	}

	void update(InstalledPacks.Pack pack, Consumer<Boolean> completed) {
		if (!pack.active() || !pack.connectionAvailable()) {
			releaseOnClient(() -> completed.accept(false));
			return;
		}
		VersionedScreen.backgroundTask(() -> {
			ModpackUpdater updater = null;
			try {
				ModpackSync sync = new ModpackSync(storage(), LoaderServices.modpackLoader());
				SelectedModpackTarget target;
				ModpackSync.Fetched fetched = sync.fetchStored(pack.modpackId(), true);
				try (fetched) {
					target = sync.resolve(fetched, null);
					ModpackSync.Verdict verdict = sync.verdict(target, fetched.connection());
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
					updater = new ModpackUpdater(
							storage(), LoaderServices.modpackLoader(), target,
							ModpackUpdater.Source.live(fetched.connection(), fetched.takeTransport()));
				}
				// An explicitly requested sync ends attached whatever it had to do; for an attached pack both clears are no-ops.
				updater.requestAttach();
				// The outcome is honest: APPLIED only when the update ran inline; a review owns the screen, a restart was deferred, or the flow failed otherwise.
				ModpackUpdater.UpdateOutcome outcome = updater.processModpackUpdate(false);
				releaseOnClient(() -> completed.accept(outcome == ModpackUpdater.UpdateOutcome.APPLIED));
			} catch (ModpackSync.FetchFailure e) {
				if (updater != null) updater.close();
				if (!e.serverUnreachable()) {
					releaseOnClient(() -> completed.accept(false));
					failure(e, "automodpack.error.update", FailureCategory.UPDATE);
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
				failure(e, "automodpack.error.update", FailureCategory.UPDATE);
			}
		});
	}

	/** Declares local sovereignty for the active pack: a pure local statement that stops every sync until the player explicitly syncs again. */
	void stopSyncing(InstalledPacks.Pack pack, Runnable completed) {
		storageWork(
				"automodpack.error.storage", FailureCategory.STORAGE, completed,
				() -> workspace.stopSyncing(pack.modpackId()));
	}

	/** Writes the pack as a {@code .mrpack}; the toast names the file even when the player has left the screen by then. */
	private void export(InstalledPacks.Pack pack, Runnable completed) {
		storageWork("automodpack.error.export", FailureCategory.STORAGE, completed, () -> {
			Path archive = workspace.exportMrpack(pack).archive();
			String shown = storage().gameDirectory().relativize(archive).toString();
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
			ModpackUpdater.switchInstalled(
					storage(), pack.record(), workspace.appliedSelection(pack.modpackId()),
					desired == null ? SelectionIntent.DEFAULTS : desired, pack.name(), released,
					LoaderServices.modpackLoader());
		});
	}

	record Reopened(InstalledPacks.Pack pack, PackWorkspace.PackFacts facts) {}

	void releaseOnClient(Runnable released) {
		Minecraft.getInstance().execute(released);
	}

	void failure(Throwable cause, String messageKey, FailureCategory category) {
		ScreenManager.failure(FailureRequest.of(cause, messageKey, category, FailureDestination.CURRENT_SCREEN, null));
	}

	// The screen-facing lifecycle entry points; every projection and mutation behind them lives in the workspace.

	void openStateHistory(Screen parent, Runnable released) {
		ScreenImpl.setScreen(new StateHistoryScreen(parent, this, released));
	}

	void openHistory(InstalledPacks.Pack pack, Runnable released) {
		openHistory(null, pack.modpackId(), pack.name(), released);
	}

	void openHistory(Screen parent, String modpackId, String modpackName, Runnable closed) {
		Objects.requireNonNull(modpackId, "modpack id");
		Objects.requireNonNull(closed, "closed callback");
		VersionedScreen.backgroundTask(() -> {
			try {
				PackWorkspace.HistoryView view = workspace.history(modpackId);
				Consumer<JournalEntry> restore = view.activePack()
						? entry -> ModpackUpdater.rollbackInstalled(
								storage(), modpackId, entry, modpackName, closed, LoaderServices.modpackLoader())
						: null;
				HistoryViewRequest request = new HistoryViewRequest(
						view.journal(), view.currentSeq(), modpackName, closed, view.restorableSeqs(), restore);
				if (parent == null) ScreenManager.history(request);
				else {
					Minecraft.getInstance()
							.execute(() -> ScreenImpl.setScreen(new ContentHistoryScreen(parent, request)));
				}
			} catch (Exception e) {
				Minecraft.getInstance().execute(closed);
				ScreenManager.failure(
						FailureRequest.of(
								e, "automodpack.error.storage", FailureCategory.STORAGE,
								FailureDestination.CURRENT_SCREEN, null));
			}
		});
	}

	void openLaunchApplyHistory(Screen parent, String modpackId) {
		VersionedScreen.backgroundTask(() -> {
			try {
				if (!workspace.takeUnseenApply(modpackId)) return;
				openHistory(parent, modpackId, workspace.packName(modpackId), () -> {});
			} catch (Exception e) {
				LOGGER.warn("The launch-apply history could not be opened", e);
			}
		});
	}

	/** The restart footer only offers the action; consent is the same removal preview the pack manager uses, one pack at a time. */
	void offerStalePackRemoval(Runnable completed) {
		VersionedScreen.backgroundTask(() -> previewStaleRemoval(workspace.stalePacks(), 0, completed));
	}

	/** Builds one pack's removal preview off the player thread and offers it on the client thread; the forget callback recurses to the next pack. */
	private void previewStaleRemoval(List<InstalledPacks.Stale> stale, int index, Runnable completed) {
		if (index >= stale.size()) {
			releaseOnClient(completed);
			return;
		}
		InstalledPacks.Stale pack = stale.get(index);
		try {
			PackDocument record = workspace.newestRecord(pack.modpackId());
			if (record == null) throw new IOException("Stale pack has no installed generation: " + pack.modpackId());
			UpdatePreview preview = PackWorkspace.removalPreview(
					pack.modpackId(), record, ChangeSet.catalogue(record.manifest(), ChangeSet.Kind.REMOVED));
			String origin = workspace.originFor(pack.modpackId());
			releaseOnClient(() -> showStaleRemoval(stale, index, pack, preview, origin, completed));
		} catch (Exception e) {
			releaseOnClient(() -> {
				completed.run();
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			});
		}
	}

	private void showStaleRemoval(
			List<InstalledPacks.Stale> stale,
			int index,
			InstalledPacks.Stale pack,
			UpdatePreview preview,
			String origin,
			Runnable completed) {
		boolean shown = ScreenManager.preview(
				PreviewPayload.storageRemoval(
						preview, pack.name(), origin, null, (Runnable) () -> VersionedScreen.backgroundTask(() -> {
							try {
								workspace.forget(pack.modpackId());
								// Still on the background task: read the next pack here instead of blocking the render thread.
								previewStaleRemoval(stale, index + 1, completed);
							} catch (Exception e) {
								releaseOnClient(completed);
								failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
							}
						}), completed));
		if (!shown) completed.run();
	}

	void restoreState(ClientStateJournal.Snapshot snapshot, Runnable released) {
		VersionedScreen.backgroundTask(() -> {
			try {
				PackWorkspace.RestoredState restored = workspace.restoreState(snapshot.seq());
				LOGGER.info(
						"Restored instance timeline snapshot {} ({} changed paths; restart demand {})", snapshot.seq(),
						restored.result().changes().changes().size(), restored.result().restartDemand());
				releaseOnClient(() -> {
					released.run();
					if (restored.result().restartDemand() != RestartDemand.NONE) {
						ScreenManager.restart(UpdateType.UPDATE, restored.changelogs());
					}
				});
			} catch (UpdateDeferredException e) {
				UpdateRecovery.handoffToHelper(e);
				releaseOnClient(() -> {
					released.run();
					new ReLauncher(UpdateType.UPDATE, new Changelogs()).restart(false);
				});
			} catch (Exception e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	void forgetOlderThan(long seq, Runnable released) {
		storageWork(
				"automodpack.error.storage", FailureCategory.STORAGE, released, () -> workspace.forgetOlderThan(seq));
	}

	void deactivate(InstalledPacks.Pack pack, Runnable released, Runnable completed) {
		removeActive(pack, true, released, completed);
	}

	void remove(InstalledPacks.Pack pack, Runnable released, Runnable removed) {
		if (pack.active()) {
			removeActive(pack, false, released, removed);
			return;
		}
		VersionedScreen.backgroundTask(() -> {
			try {
				UpdatePreview preview = PackWorkspace
						.removalPreview(pack.modpackId(), pack.record(), ChangeSet.empty());
				String origin = workspace.originFor(pack.modpackId());
				releaseOnClient(() -> {
					boolean shown = ScreenManager.preview(
							PreviewPayload.storageRemoval(
									preview, pack.name(), origin, null,
									(Runnable) () -> forget(pack, released, removed), released));
					if (!shown) released.run();
				});
			} catch (Exception e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	private void removeActive(InstalledPacks.Pack pack, boolean deactivation, Runnable released, Runnable removed) {
		storageFlow(
				"automodpack.error.storage", FailureCategory.STORAGE, released,
				() -> new ModpackUpdater(
						storage(), LoaderServices.modpackLoader(), null, ModpackUpdater.Source.offline())
						.removeOrDeactivate(deactivation, pack.name(), released, removed));
	}

	private void forget(InstalledPacks.Pack pack, Runnable released, Runnable removed) {
		storageFlow("automodpack.error.storage", FailureCategory.STORAGE, released, () -> {
			workspace.forget(pack.modpackId());
			releaseOnClient(() -> {
				released.run();
				removed.run();
			});
		});
	}

	void reopen(String modpackId, Consumer<Reopened> opened) {
		VersionedScreen.backgroundTask(() -> {
			InstalledPacks.Pack next = workspace.installedPack(modpackId);
			Reopened result = next == null ? null : new Reopened(next, workspace.packFacts(next));
			releaseOnClient(() -> opened.accept(result));
		});
	}

	void openFiles(Screen parent, InstalledPacks.Pack pack) {
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						parent, VersionedText.text("automodpack.files.title", pack.name()),
						VersionedText.text("automodpack.files.description"),
						ChangeSet.catalogue(pack.record().manifest()),
						PackWorkspace.groupNames(pack.record().manifest()), null, "", 0, "")
						.withMerged(pack.record().manifest().mergedPaths())
						.withWork(
								new ChangeBrowserScreen.BrowserWork(
										VersionedText.text("automodpack.management.export"), exportTooltip(pack),
										released -> export(pack, released))));
	}

	private static Component exportTooltip(InstalledPacks.Pack pack) {
		String tooltip = VersionedText.str("automodpack.management.exportTooltip");
		if (pack.record().manifest().mergedPaths().isEmpty()) return VersionedText.literal(tooltip);
		return VersionedText.literal(tooltip + " " + VersionedText.str("automodpack.management.exportMergedTooltip"));
	}

	WaitingMusicPlayer waitingMusicPlayer() {
		return new WaitingMusicPlayer(this::storage);
	}
}
