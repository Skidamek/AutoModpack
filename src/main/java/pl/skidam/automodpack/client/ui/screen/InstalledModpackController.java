package pl.skidam.automodpack.client.ui.screen;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.stream.Stream;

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
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.change.PlatformReferences;
import pl.skidam.automodpack_core.client.ClientOfflineRepair;
import pl.skidam.automodpack_core.client.ConnectionStore;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.LaunchApplyState;
import pl.skidam.automodpack_core.client.ModpackApply;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.ReLauncher;
import pl.skidam.automodpack_core.client.SessionUpdateState;
import pl.skidam.automodpack_core.client.UpdateRecovery;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.cache.FileCache;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.PinnedMods;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.OfflineRepair;
import pl.skidam.automodpack_core.update.PackLifecycle;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.RelayConsent;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePreview;

/**
 * Owns local installed-pack discovery and lifecycle operations used by the pack manager screens.
 * The screens only choose an action and render its result; storage and update invariants stay here.
 */
final class InstalledModpackController {
	private static final Logger LOGGER = LogManager.getLogger(InstalledModpackController.class);
	private static final ExecutorService TOGGLE_WRITES = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "AutoModpack setting writer");
		thread.setDaemon(true);
		return thread;
	});

	/** The one thing discovery needs from the game: the vanilla server-list name for a saved origin. */
	private static final InstalledPacks.ServerNames SERVER_NAMES = VersionedServers::entryName;
	private volatile ClientStorage storage;
	private volatile Throwable discoveryFailure;

	InstalledModpackController() {}

	/** Opened on first use; ClientStorage.open caches the instance, so a racing second open returns the same one. */
	ClientStorage storage() {
		ClientStorage opened = storage;
		if (opened == null) storage = opened = ClientStorage.current();
		return opened;
	}

	SelectionIntent savedSelection(String modpackId) {
		try {
			return storage().selections().get(modpackId).orElse(null);
		} catch (RuntimeException e) {
			discoveryFailure = e;
			return null;
		}
	}

	/** The selection the active pointer committed under; the prior every switch, activation, and update plans against. */
	private SelectionIntent appliedSelection(String modpackId) throws IOException {
		return new ClientGenerationStore(storage()).appliedSelection(modpackId).orElse(null);
	}

	PackDocument activeRecord(String modpackId) {
		try {
			ClientStorageJsons.ClientGenerationStateFields state = storage().readActiveState();
			if (state == null || !modpackId.equals(state.modpackId)) return null;
			return new ClientGenerationStore(storage()).activeDocument().orElse(null);
		} catch (IOException | RuntimeException e) {
			discoveryFailure = e;
			return null;
		}
	}

	/** Save is the consent moment: the desire lands first, so backing out of the preview still keeps the intent. */
	void switchSelection(PackDocument record, SelectionIntent target, String modpackName, Runnable released) {
		VersionedScreen.backgroundTask(() -> {
			try {
				// The prior is read before the desire lands: legacy pointers fall back to this store for their applied selection.
				SelectionIntent applied = appliedSelection(record.manifest().modpackId());
				storage().selections().put(record.manifest().modpackId(), target);
				ModpackUpdater.switchInstalled(storage(), record, applied, target, modpackName, released, LoaderServices.modpackLoader());
			} catch (IOException e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.update", FailureCategory.UPDATE);
			}
		});
	}

	InstalledPacks.Pack installedPack(String modpackId) {
		for (InstalledPacks.Pack pack : installed()) if (pack.modpackId().equals(modpackId)) return pack;
		return null;
	}

	/** The whole catalogue, with the first read failure that hid any of it recorded for the screens. */
	List<InstalledPacks.Pack> installed() {
		InstalledPacks.Catalogue catalogue = InstalledPacks.read(storage(), SERVER_NAMES);
		if (catalogue.failure() != null) discoveryFailure = catalogue.failure();
		return catalogue.packs();
	}

	Throwable discoveryFailure() {
		return discoveryFailure;
	}

	ClientObjectStore.StorageReport inspectStorage() throws IOException {
		return ClientObjectStore.measure(storage());
	}

	PackLifecycle.CompactionResult compactStorage() throws IOException {
		return new PackLifecycle(storage()).compact();
	}

	/** Installed packs whose saved origin now serves the active pack instead: the leftovers of a republished server. */
	List<InstalledPacks.Stale> stalePacks() {
		try {
			return InstalledPacks.stale(storage(), SERVER_NAMES);
		} catch (IOException | RuntimeException e) {
			discoveryFailure = e;
			return List.of();
		}
	}

	/** The light name lookup: one document read, no catalogue projection. For labels; never for pack actions. */
	String packName(String modpackId) {
		return InstalledPacks.nameOf(storage(), modpackId, SERVER_NAMES);
	}

	/** The restart footer only offers the action; consent is the same removal preview the pack manager uses, one pack at a time. */
	void offerStalePackRemoval(Runnable completed) {
		VersionedScreen.backgroundTask(() -> previewStaleRemoval(stalePacks(), 0, completed));
	}

	/** Builds one pack's removal preview off the player thread and offers it on the client thread; the forget callback recurses to the next pack. */
	private void previewStaleRemoval(List<InstalledPacks.Stale> stale, int index, Runnable completed) {
		if (index >= stale.size()) {
			completed.run();
			return;
		}
		InstalledPacks.Stale pack = stale.get(index);
		try {
			PackDocument record = new ClientGenerationStore(storage()).newestDocument(pack.modpackId());
			if (record == null) throw new IOException("Stale pack has no installed generation: " + pack.modpackId());
			UpdatePreview preview = removalPreview(pack.modpackId(), record, ChangeSet.catalogue(record.manifest(), ChangeSet.Kind.REMOVED));
			String origin = originFor(pack.modpackId());
			releaseOnClient(() -> showStaleRemoval(stale, index, pack, preview, origin, completed));
		} catch (Exception e) {
			releaseOnClient(() -> {
				completed.run();
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			});
		}
	}

	private void showStaleRemoval(List<InstalledPacks.Stale> stale, int index, InstalledPacks.Stale pack, UpdatePreview preview, String origin, Runnable completed) {
		boolean shown = ScreenManager.preview(PreviewPayload.storageRemoval(preview, pack.name(), origin, null,
				(Runnable) () -> VersionedScreen.backgroundTask(() -> {
					try {
						new PackLifecycle(storage()).forgetModpack(pack.modpackId());
						releaseOnClient(() -> previewStaleRemoval(stale, index + 1, completed));
					} catch (Exception e) {
						releaseOnClient(completed);
						failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
					}
				}), completed));
		if (!shown) completed.run();
	}

	List<StateHistory.SnapshotView> stateViews() throws IOException {
		return StateHistory.views(storage());
	}

	Map<String, StateHistory.FileGate> stateFileGates(Collection<String> paths) throws IOException {
		return StateHistory.fileRestoreGates(storage(), paths);
	}

	Path restoreStateFile(long seq, UpdatePlan.Root root, String path) throws IOException {
		return StateHistory.restoreFile(storage(), seq, root, path);
	}

	Path saveStateFileCopy(long seq, UpdatePlan.Root root, String overlayPackId, String path) throws IOException {
		return StateHistory.saveFileCopy(storage(), seq, root, overlayPackId, path);
	}

	void restoreState(ClientStateJournal.Snapshot snapshot, Runnable released) {
		VersionedScreen.backgroundTask(() -> {
			try {
				StateHistory.CheckoutResult result = StateHistory.checkout(storage(), snapshot.seq());
				Changelogs changelogs = new Changelogs();
				changelogs.replaceWith(result.changes());
				if (!result.changes().changes().isEmpty()) SessionUpdateState.markAppliedContentNotLoaded();
				LOGGER.info("Restored instance timeline snapshot {} ({} changed paths; restart demand {})", snapshot.seq(), result.changes().changes().size(), result.restartDemand());
				releaseOnClient(() -> {
					released.run();
					if (result.restartDemand() != RestartDemand.NONE) ScreenManager.restart(UpdateType.UPDATE, changelogs);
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
		VersionedScreen.backgroundTask(() -> {
			try {
				StateHistory.forgetOlderThan(storage(), seq);
				releaseOnClient(released);
			} catch (Exception e) {
				released.run();
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	void openStateHistory(Screen parent, Runnable released) {
		ScreenImpl.setScreen(new StateHistoryScreen(parent, this, released));
	}

	/** Whether the saved desire composes a different pack than the applied one: pending work the update button must still offer. */
	boolean pendingGroupChanges(InstalledPacks.Pack pack) {
		try {
			SelectionIntent desired = storage().selections().get(pack.modpackId()).orElse(null);
			if (desired == null) return false;
			SelectionIntent applied = appliedSelection(pack.modpackId());
			return !desired.equals(applied) || !Objects.equals(ClientPlatform.effective(desired), ClientPlatform.effective(applied));
		} catch (IOException | RuntimeException e) {
			return false;
		}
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
							LOGGER.warn("Modpack {} is attached, but its projection files keep their private copies until the next sync re-links them", pack.modpackId(), attachError);
						}
						releaseOnClient(() -> completed.accept(true));
						return;
					}
					updater = new ModpackUpdater(storage(), LoaderServices.modpackLoader(), target,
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
						LOGGER.warn("Could not re-attach modpack {} while the server is unreachable", pack.modpackId(), attachError);
					}
				}
				boolean result = attachedLocally;
				releaseOnClient(() -> {
					VersionedToasts.add(VersionedText.text("automodpack.error.connection"), VersionedText.literal(pack.name()));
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
		VersionedScreen.backgroundTask(() -> {
			try {
				new ProjectionOwnership(storage()).declareDetached(pack.modpackId());
				releaseOnClient(completed);
			} catch (Exception e) {
				releaseOnClient(completed);
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	void repair(Screen parent, InstalledPacks.Pack pack, Consumer<Boolean> completed) {
		if (!pack.active()) {
			releaseOnClient(() -> completed.accept(false));
			return;
		}
		VersionedScreen.backgroundTask(() -> {
			try {
				ClientOfflineRepair repair = new ClientOfflineRepair(storage(), LoaderServices.modpackLoader());
				OfflineRepair.Prepared prepared = repair.inspect();
				releaseOnClient(() -> ScreenImpl.setScreen(new OfflineRepairScreen(parent, pack.name(), repair, prepared,
						pack.connectionAvailable() ? () -> update(pack, completed) : null, () -> completed.accept(false))));
			} catch (Exception e) {
				releaseOnClient(() -> completed.accept(false));
				failure(e, "automodpack.error.repair", FailureCategory.STORAGE);
			}
		});
	}

	void activate(InstalledPacks.Pack pack, Runnable released) {
		VersionedScreen.backgroundTask(() -> {
			try {
				SelectionIntent desired = storage().selections().get(pack.modpackId()).orElse(null);
				SelectionIntent targetSelection = desired == null ? SelectionIntent.DEFAULTS : desired;
				ModpackUpdater.switchInstalled(storage(), pack.record(), appliedSelection(pack.modpackId()), targetSelection, pack.name(), released, LoaderServices.modpackLoader());
			} catch (IOException | RuntimeException e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.corruptState", FailureCategory.CORRUPT_STATE);
			}
		});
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
				UpdatePreview preview = removalPreview(pack.modpackId(), pack.record(), ChangeSet.empty());
				String origin = originFor(pack.modpackId());
				releaseOnClient(() -> {
					boolean shown = ScreenManager.preview(PreviewPayload.storageRemoval(preview, pack.name(), origin, null,
							(Runnable) () -> VersionedScreen.backgroundTask(() -> forget(pack, released, removed)), released));
					if (!shown) released.run();
				});
			} catch (Exception e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	boolean launchWritesUnverified(InstalledPacks.Pack pack) {
		return LaunchApplyState.allowsUnverifiedLaunchWrites(storage(), pack.modpackId());
	}

	void setLaunchWritesUnverified(InstalledPacks.Pack pack, boolean allowed) {
		writeInOrder(() -> LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage(), pack.modpackId(), allowed));
	}

	record PackFacts(boolean launchWritesUnverified, boolean pendingGroupChanges, SelectionIntent savedSelection, String origin) {}

	PackFacts packFacts(InstalledPacks.Pack pack) {
		return new PackFacts(launchWritesUnverified(pack), pack.active() && pendingGroupChanges(pack), savedSelection(pack.modpackId()), originFor(pack.modpackId()));
	}

	record Reopened(InstalledPacks.Pack pack, PackFacts facts) {}

	void reopen(String modpackId, Consumer<Reopened> opened) {
		VersionedScreen.backgroundTask(() -> {
			InstalledPacks.Pack next = installedPack(modpackId);
			Reopened result = next == null ? null : new Reopened(next, packFacts(next));
			releaseOnClient(() -> opened.accept(result));
		});
	}

	void openHistory(InstalledPacks.Pack pack, Runnable released) {
		openHistory(null, pack.modpackId(), pack.name(), released);
	}

	/**
	 * Builds the history projection from the pack's journal mirror, the client's replica of the server journal.
	 * Screens receive only immutable display data; every journal entry already carries its own diff. The locally
	 * active generation is the current one, and only its older locally restorable generations at or after the last
	 * compaction boundary offer a restore - the cleanup retired everything older on this computer.
	 */
	void openHistory(Screen parent, String modpackId, String modpackName, Runnable closed) {
		Objects.requireNonNull(modpackId, "modpack id");
		Objects.requireNonNull(closed, "closed callback");
		VersionedScreen.backgroundTask(() -> {
			try {
				if (!Files.exists(storage().historyJournalFile(modpackId), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Installed modpack journal is missing: " + modpackId);
				List<JournalEntry> journal = new PackMirror(storage()).journalEntries(modpackId);
				ClientStorageJsons.ClientGenerationStateFields active = storage().readActiveState();
				boolean activePack = active != null && active.modpackId.equals(modpackId);
				long currentSeq = -1;
				Set<Long> restorableSeqs = new TreeSet<>();
				if (activePack) {
					long boundarySeq = new PackLifecycle(storage()).compactionReceipt(modpackId).map(PackLifecycle.CompactionReceipt::boundarySeq).orElse(0L);
					PackMirror mirror = new PackMirror(storage());
					for (JournalEntry entry : journal) {
						if (entry.contentToken().equals(active.contentToken)) currentSeq = entry.seq();
						else if (entry.seq() >= boundarySeq && mirror.locallyRestorable(modpackId, entry)) restorableSeqs.add(entry.seq());
					}
				}
				Consumer<JournalEntry> restore = activePack
						? entry -> ModpackUpdater.rollbackInstalled(storage(), modpackId, entry, modpackName, closed, LoaderServices.modpackLoader())
						: null;
				HistoryViewRequest request = new HistoryViewRequest(journal, currentSeq, modpackName, closed, restorableSeqs, restore);
				if (parent == null) ScreenManager.history(request);
				else Minecraft.getInstance().execute(() -> ScreenImpl.setScreen(new ContentHistoryScreen(parent, request)));
			} catch (Exception e) {
				Minecraft.getInstance().execute(closed);
				ScreenManager.failure(FailureRequest.of(e, "automodpack.error.storage", FailureCategory.STORAGE, FailureDestination.CURRENT_SCREEN, null));
			}
		});
	}

	String unseenLaunchApplyModpackId() {
		return LaunchApplyState.unseenNoticeModpackId(storage());
	}

	void openLaunchApplyHistory(Screen parent, String modpackId) {
		VersionedScreen.backgroundTask(() -> {
			try {
				if (!LaunchApplyState.takeUnseenApply(storage(), modpackId)) return;
				openHistory(parent, modpackId, packName(modpackId), () -> {});
			} catch (Exception e) {
				LOGGER.warn("The launch-apply history could not be opened", e);
			}
		});
	}

	/** The generation's complete file set when its policy document is still kept; null when it was cleaned away. */
	ChangeSet generationContents(JournalEntry entry) {
		try {
			GroupManifest manifest = new PackMirror(storage()).policyDocument(entry.policySha1());
			List<ChangeSet.Change> changes = new ArrayList<>();
			ContentTree.fromManifest(manifest).files().forEach((path, files) -> {
				List<ChangeSet.Occurrence> occurrences = new ArrayList<>();
				for (ContentRef file : files) occurrences.add(new ChangeSet.Occurrence("generation", path, file.size(), null, null, file.sha1(), null, List.of(), List.of()));
				changes.add(new ChangeSet.Change(path, ChangeSet.Kind.PRESERVED, occurrences));
			});
			return ChangeSet.of(changes);
		} catch (Exception unavailable) {
			return null;
		}
	}

	ChangeSet withCachedReferences(ChangeSet changes) throws IOException {
		if (changes == null) return null;
		try (PlatformCache platform = new PlatformCache(storage().platformCacheFile())) {
			return PlatformReferences.withCachedReferences(changes, platform);
		}
	}

	record Preferences(boolean playMusic, boolean autoPruneStorage, int autoPruneDays, List<String> pinnedModIds) {}

	Preferences preferences() {
		var current = storage().clientConfig().current();
		return current == null
				? new Preferences(true, true, 30, List.of())
				: new Preferences(current.playMusic, current.autoPruneStorage, Math.max(0, current.autoPruneDays), List.copyOf(PinnedMods.normalize(current.pinnedModIds)));
	}

	void setMusicEnabled(boolean enabled) {
		writeInOrder(() -> storage().clientConfig().commit(current -> current.withPlayMusic(enabled)));
	}

	void setPinnedModIds(List<String> ids) {
		List<String> copy = List.copyOf(ids);
		writeInOrder(() -> storage().clientConfig().commit(current -> current.withPinnedModIds(copy)));
	}

	void setAutoPruneStorage(boolean enabled) {
		writeInOrder(() -> storage().clientConfig().commit(current -> current.withAutoPruneStorage(enabled)));
	}

	record LiveMod(String modId, Set<String> ids, String fileName, Path path) {}

	List<LiveMod> liveMods() {
		List<LiveMod> mods = new ArrayList<>();
		try {
			ClientStorage storage = storage();
			Path modsDirectory = storage.modsDirectory();
			if (!Files.isDirectory(modsDirectory, LinkOption.NOFOLLOW_LINKS)) return List.of();
			try (var cache = new FileCache(storage.fileCacheFile()); var modCache = new ModFileCache(storage.modCacheFile()); Stream<Path> stream = Files.list(modsDirectory)) {
				for (Path path : stream.sorted().toList()) {
					if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
					JarFacts mod = modCache.getModOrNull(path, cache);
					if (mod == null || mod.ids().isEmpty() || mod.id() == null || mod.id().isBlank()) continue;
					if (ModpackPathPolicy.isSelfMod(mod.ids())) continue;
					String canonical = mod.id().strip().toLowerCase(Locale.ROOT);
					mods.add(new LiveMod(canonical, PinnedMods.ids(mod.ids()), path.getFileName().toString(), path));
				}
			}
		} catch (IOException e) {
			LOGGER.warn("Failed to list live mods for pinned-mod settings", e);
		}
		return List.copyOf(mods);
	}

	List<PlatformReferences.Page> cachedPlatformPages(Path file) {
		try {
			ClientStorage storage = storage();
			try (FileCache hashes = new FileCache(storage.fileCacheFile()); PlatformCache cache = new PlatformCache(storage.platformCacheFile())) {
				String sha1 = hashes.getHashOrNull(file);
				return sha1 == null ? List.of() : PlatformReferences.cachedPages(cache, sha1);
			}
		} catch (IOException | RuntimeException e) {
			return List.of();
		}
	}

	Map<String, String> fileLabels(Map<String, String> writtenHashes) throws IOException {
		try (PlatformCache platform = new PlatformCache(storage().platformCacheFile()); ModFileCache mods = new ModFileCache(storage().modCacheFile())) {
			return resolveFileLabels(writtenHashes, storage(), mods, platform);
		}
	}

	private static Map<String, String> resolveFileLabels(Map<String, String> writtenHashes, ClientStorage storage, ModFileCache mods, PlatformCache platform) {
		Map<String, PlatformCache.Record> records = platform.getAll(new HashSet<>(writtenHashes.values()));
		Map<String, String> labels = new HashMap<>();
		for (Map.Entry<String, String> entry : writtenHashes.entrySet()) {
			if (!JarUtils.hasJarExtension(entry.getKey())) continue;
			String label = modLabel(mods.getCachedFactsOrNull(entry.getValue(), storage.gamePath(entry.getKey())));
			if (label == null) label = storefrontLabel(records.get(entry.getValue()));
			if (label != null) labels.putIfAbsent(entry.getKey(), label);
		}
		return Map.copyOf(labels);
	}

	private static String modLabel(JarFacts inspection) {
		if (inspection == null || !inspection.hasMetadata()) return null;
		String name = inspection.id();
		if (name == null || name.isBlank()) name = inspection.ids().stream().filter(id -> id != null && !id.isBlank()).findFirst().orElse(null);
		String version = inspection.version();
		if (name == null || name.isBlank()) return version == null || version.isBlank() ? null : version;
		return version == null || version.isBlank() ? name : name + " " + version;
	}

	private static String storefrontLabel(PlatformCache.Record record) {
		if (record == null) return null;
		String fileName = record.modrinth() != null ? record.modrinth().fileName() : record.curseforge() != null ? record.curseforge().fileName() : null;
		if (fileName != null && !fileName.isBlank()) return stripJar(fileName);
		String version = record.modrinth() != null ? record.modrinth().fileVersion() : record.curseforge() != null ? record.curseforge().fileVersion() : null;
		return version == null || version.isBlank() ? null : version;
	}

	private static String stripJar(String fileName) {
		return fileName.toLowerCase(Locale.ROOT).endsWith(".jar") ? fileName.substring(0, fileName.length() - 4) : fileName;
	}

	record RelayState(String modpackId, boolean relayed) {}

	RelayState relayState() throws IOException {
		var active = storage().readActiveState();
		String modpackId = active == null || active.modpackId == null ? "" : active.modpackId;
		boolean relaying = !modpackId.isEmpty() && RelayConsent.isRelayed(storage(), modpackId);
		return new RelayState(modpackId, relaying);
	}

	void setRelayed(String modpackId, boolean relayed) throws IOException {
		RelayConsent.setRelayed(storage(), modpackId, relayed);
	}

	void openFiles(Screen parent, InstalledPacks.Pack pack) {
		ScreenImpl.setScreen(new ChangeBrowserScreen(parent, VersionedText.text("automodpack.files.title", pack.name()),
				VersionedText.text("automodpack.files.description"), ChangeSet.catalogue(pack.record().manifest()), groupNames(pack.record().manifest()), null, List.of(), 0, ""));
	}

	/** Display names for the active pack's groups, for browsers that only see group ids, like the changelog. */
	Map<String, String> activeGroupNames() {
		PackDocument record = activeRecord(activeModpackId());
		return record == null ? Map.of() : groupNames(record.manifest());
	}

	/** A group id to display-name map for a manifest; unnamed groups fall back to their id. */
	static Map<String, String> groupNames(GroupManifest manifest) {
		Map<String, String> names = new TreeMap<>();
		manifest.groups().forEach((groupId, group) -> names.put(groupId, manifest.displayName(groupId)));
		return Map.copyOf(names);
	}

	private void removeActive(InstalledPacks.Pack pack, boolean deactivation, Runnable released, Runnable removed) {
		VersionedScreen.backgroundTask(() -> {
			try {
				ModpackUpdater updater = new ModpackUpdater(storage(), LoaderServices.modpackLoader(), null, ModpackUpdater.Source.offline());
				updater.removeOrDeactivate(deactivation, pack.name(), released, removed);
			} catch (RuntimeException e) {
				releaseOnClient(released);
				failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
			}
		});
	}

	private void forget(InstalledPacks.Pack pack, Runnable released, Runnable removed) {
		try {
			new PackLifecycle(storage()).forgetModpack(pack.modpackId());
			releaseOnClient(() -> {
				released.run();
				removed.run();
			});
		} catch (Exception e) {
			releaseOnClient(released);
			failure(e, "automodpack.error.storage", FailureCategory.STORAGE);
		}
	}

	String activeModpackId() {
		try {
			ClientStorageJsons.ClientGenerationStateFields state = storage().readActiveState();
			return state == null || state.modpackId == null ? "" : state.modpackId;
		} catch (IOException | RuntimeException e) {
			discoveryFailure = e;
			return "";
		}
	}

	private ConnectionJsons.ConnectionInfo connection(String modpackId) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage(), modpackId);
			return fields.connection != null && fields.connection.isComplete() ? fields.connection : null;
		} catch (IOException | RuntimeException e) {
			discoveryFailure = e;
			return null;
		}
	}

	/** The display origin recorded for this pack, or "" when the pack has none (for example a locally imported record). */
	public String originFor(String modpackId) {
		ConnectionJsons.ConnectionInfo connection = connection(modpackId);
		return connection == null ? "" : InstalledPacks.displayOrigin(AddressHelpers.formatAddress(connection.origin));
	}

	/** The forget-this-pack preview: a removal plan over the installed record with no operations of its own. */
	private static UpdatePreview removalPreview(String modpackId, PackDocument record, ChangeSet changes) {
		UpdatePlan plan = new UpdatePlan(modpackId, PackTarget.from(record), List.of(), null, Set.of(), List.of(), changes);
		return UpdatePreview.create(plan, null, UpdatePreview.Mode.REMOVAL).withFeatureManifest(record.manifest());
	}

	private void releaseOnClient(Runnable released) {
		Minecraft.getInstance().execute(released);
	}

	/** Player toggles land in click order on one thread; the shared screen executor is a cached pool and could reorder two quick clicks. */
	private static void writeInOrder(Runnable write) {
		TOGGLE_WRITES.execute(() -> {
			try {
				write.run();
			} catch (Throwable failure) {
				LOGGER.error("A setting write failed", failure);
			}
		});
	}

	WaitingMusicPlayer waitingMusicPlayer() {
		return new WaitingMusicPlayer(this::storage);
	}

	private void failure(Throwable cause, String messageKey, FailureCategory category) {
		ScreenManager.failure(FailureRequest.of(cause, messageKey, category, FailureDestination.CURRENT_SCREEN, null));
	}

}
