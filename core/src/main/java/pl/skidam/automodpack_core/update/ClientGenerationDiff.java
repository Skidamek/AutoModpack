package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.loader.GeneratedBundle;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One observation of the committed client generation against a target manifest: the projection and game-directory
 * path inventory, the object census, the mod census, drift, and the pending journal's staged state. {@link #reconcile}
 * is the one editable-state mutation, and {@link #afterAcquisition} fills the target-jar half once acquisition made its
 * bytes available. {@link ClientGenerationVerdict} gives the quick sync verdict, {@link ClientGenerationInventory} the
 * full planning observation.
 */
public final class ClientGenerationDiff {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationDiff.class);
	// Receipt, 482 ATM10 jars inspected with a warm file cache: Linux 12 cpus 1 worker 880-1080 ms, 2 workers 460-480 ms,
	// 4 workers 280-320 ms, 8 workers 270-280 ms, 12 workers ~330 ms; Windows 11 NTFS 6 cpus 1 worker 2.2-3.5 s, 4 workers
	// 0.66-0.69 s, 8 workers 0.65-0.73 s. Past eight only contention grows.
	private static final int MAX_INSPECT_WORKERS = 8;
	// OS and file-browser litter that is never pack content unless the pack ships that exact path; removed best effort.
	private static final Set<String> JUNK_NAMES = Set
			.of(".ds_store", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db", "desktop.ini", ".directory");

	private ClientGenerationDiff() {}

	public enum Verdict {
		CURRENT, UPDATE
	}

	public record ObjectCensus(
			Set<String> targetHashes,
			Set<String> present,
			Set<String> corrupt,
			Set<String> missing,
			Map<String, List<Path>> sources,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items,
			List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems) {
		public static final ObjectCensus EMPTY = new ObjectCensus(
				Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of(), List.of());

		public ObjectCensus {
			targetHashes = canonical(targetHashes);
			present = canonical(present);
			corrupt = canonical(corrupt);
			missing = canonical(missing);
			Map<String, List<Path>> normalizedSources = new LinkedHashMap<>();
			if (sources != null) {
				for (var entry : sources.entrySet()) {
					normalizedSources.put(normalize(entry.getKey()), List.copyOf(entry.getValue()));
				}
			}
			sources = Collections.unmodifiableMap(normalizedSources);
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> normalizedItems = new LinkedHashMap<>();
			if (items != null) {
				for (var entry : items.entrySet()) normalizedItems.put(normalize(entry.getKey()), entry.getValue());
			}
			items = Collections.unmodifiableMap(normalizedItems);
			fetchItems = List.copyOf(fetchItems == null ? List.of() : fetchItems);
		}

		private static Set<String> canonical(Collection<String> values) {
			if (values == null) return Set.of();
			TreeSet<String> normalized = new TreeSet<>();
			for (String value : values) {
				if (value != null) normalized.add(normalize(value));
			}
			return Collections.unmodifiableSet(normalized);
		}

		/** The hashes not yet proven present, one named-tripwire check each after acquisition. */
		public Set<String> unresolved() {
			Set<String> hashes = new TreeSet<>(missing);
			hashes.addAll(corrupt);
			return hashes;
		}

		public ObjectCensus verified(Set<String> hashes) {
			Set<String> verified = canonical(hashes);
			Set<String> present = new TreeSet<>(this.present);
			present.addAll(verified);
			Set<String> missing = new TreeSet<>(this.missing);
			missing.removeAll(verified);
			Set<String> corrupt = new TreeSet<>(this.corrupt);
			corrupt.removeAll(verified);
			return new ObjectCensus(targetHashes, present, corrupt, missing, sources, items, fetchItems);
		}
	}

	public record ModCensus(
			Set<String> forceCopyServices,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.StandardRoot> standardRoots,
			List<UpdatePlan.ModInfo> standardMods,
			List<UpdatePlanner.NestedCandidate> nestedCandidates) {
		public static final ModCensus EMPTY = new ModCensus(Set.of(), List.of(), List.of(), List.of(), List.of());

		public ModCensus {
			forceCopyServices = Collections
					.unmodifiableSet(new TreeSet<>(forceCopyServices == null ? Set.of() : forceCopyServices));
			targetMods = List.copyOf(targetMods == null ? List.of() : targetMods);
			standardRoots = List.copyOf(standardRoots == null ? List.of() : standardRoots);
			standardMods = List.copyOf(standardMods == null ? List.of() : standardMods);
			nestedCandidates = List.copyOf(nestedCandidates == null ? List.of() : nestedCandidates);
		}
	}

	public record Baseline(Map<String, InstanceTree.TrackedFile> priorGameDir, Set<String> availableObjectHashes) {
		public static final Baseline EMPTY = new Baseline(Map.of(), Set.of());

		public Baseline {
			priorGameDir = Map.copyOf(priorGameDir == null ? Map.of() : priorGameDir);
			Set<String> hashes = new TreeSet<>();
			if (availableObjectHashes != null) {
				for (String hash : availableObjectHashes) {
					if (hash != null) hashes.add(normalize(hash));
				}
			}
			availableObjectHashes = Collections.unmodifiableSet(hashes);
		}
	}

	public record Result(
			Verdict verdict,
			ModpackJsons.ModpackContentFields target,
			ModpackJsons.ModpackContentFields installed,
			ClientStorageJsons.ClientGenerationStateFields active,
			ClientConfigJsons.ClientConfigFieldsV3 expectedConfig,
			ClientConfigJsons.ClientConfigFieldsV3 logicalConfig,
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig,
			PendingUpdateView pending,
			Map<FileKey, FileState> files,
			Map<FileKey, FileKey> sameFiles,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Set<FileKey> drift,
			ObjectCensus objects,
			ModCensus mods,
			ClientOverlaySnapshot overlay,
			ClientOverlaySnapshot installedOverlay,
			List<UpdatePlan.NestedCopy> previousCopies,
			UpdatePlanner.SelectionContext selection,
			Baseline baseline,
			boolean projectionChanged) {

		public Result {
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files == null ? Map.of() : files));
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			targetItems = targetItems == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(targetItems));
			installedItems = installedItems == null ? Map.of()
					: Collections.unmodifiableMap(new TreeMap<>(installedItems));
			Set<FileKey> ordered = new TreeSet<>(FileKey.ORDER);
			if (drift != null) ordered.addAll(drift);
			drift = Collections.unmodifiableSet(ordered);
			objects = objects == null ? ObjectCensus.EMPTY : objects;
			mods = mods == null ? ModCensus.EMPTY : mods;
			previousCopies = List.copyOf(previousCopies == null ? List.of() : previousCopies);
			baseline = baseline == null ? Baseline.EMPTY : baseline;
			expectedConfig = expectedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3()
					: new ClientConfigJsons.ClientConfigFieldsV3(expectedConfig);
			logicalConfig = logicalConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3()
					: new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
			plannedConfig = plannedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3()
					: new ClientConfigJsons.ClientConfigFieldsV3(plannedConfig);
		}

		/** Assembles the pure planner input from this one observation; the caller adds switch consequences and file-slot checks. */
		public UpdatePlanner.Input plannerInput(
				ClientConfigJsons.ClientConfigFieldsV3 planned,
				ExistingMods existingMods) {
			return UpdatePlanner.Input.builder(installed, target, files)
					.forceCopyServicePaths(mods.forceCopyServices())
					.targetMods(mods.targetMods())
					.standardMods(mods.standardMods())
					.previousNestedCopies(previousCopies)
					.nestedCandidates(mods.nestedCandidates())
					.selection(selection)
					.plannedClientConfig(planned)
					.existingMods(existingMods)
					.owed(pending.owed())
					.sameFiles(sameFiles)
					.targetItems(targetItems)
					.installedItems(installedItems)
					.targetOverlay(overlay)
					.build();
		}

		/** Assembles the removal planner input; the baseline was observed before reconcile, as removal requires. */
		public UpdatePlanner.RemovalInput removalInput(ClientConfigJsons.ClientConfigFieldsV3 planned) {
			return UpdatePlanner.RemovalInput.builder(installed, files, planned)
					.baseline(baseline.priorGameDir(), baseline.availableObjectHashes())
					.owed(pending.owed())
					.sameFiles(sameFiles)
					.installedOverlay(installedOverlay)
					.build();
		}
	}

	/**
	 * The one editable-state mutation: records what the player did to every editable path of the installed generation, as
	 * an overlay row against the exact version installed there. Live bytes equal to that version forget its row, a missing
	 * file records a removal, and anything else records the player's bytes. It never looks at the target, so it answers
	 * the same before and after the player's consent. A path an in-game commit wrote this session is the exception: a
	 * change over the written bytes came from the game still running on what it launched with, so it is an edit of that
	 * launched version. Pack-owned files that drifted are put back (the sync-back).
	 */
	public static Result reconcile(ClientStorage storage, Result observed) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		FileCache cache = storage.identity().files;
		ModpackJsons.ModpackContentFields installed = observed.installed();
		if (installed == null || installed.list == null) return observed;

		Map<FileKey, FileState> files = new LinkedHashMap<>(observed.files());
		boolean samePackTarget = observed.target() != null && observed.target().modpackId.equals(installed.modpackId);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = samePackTarget
				? observed.targetItems()
				: Map.of();
		boolean[] snapshotted = {false};
		int repairs = 0;
		// The quick sync verdict observes no overlay and captures nothing; every plan captures before it reads rows.
		boolean capture = observed.installedOverlay() != null;
		if (capture) OverlayCapture.settleLegacyBases(storage);
		SessionWrites session = capture ? storage.sessionWrites() : SessionWrites.NONE;
		OverlayCapture captures = new OverlayCapture(storage);
		Set<String> captured = new HashSet<>();

		for (var item : installed.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			String relative = LogicalPath.normalize(item.file);
			FileKey liveKey = new FileKey(Root.GAME_DIR, relative);
			FileState live = files.get(liveKey);
			if (!item.editable) {
				if (resetDriftedServerFile(
						storage, cache, observed.pending(), installed, targetItems, item, live, snapshotted)) {
					files.put(liveKey, new FileState(item.sha1, item.size, true));
					repairs++;
				}
				continue;
			}
			if (!capture) continue;
			captured.add(relative);
			FileState state = live == null || !live.regularFile() ? ClientOverlaySnapshot.REMOVED
					: new FileState(live.sha1(), live.size(), true);
			if (observed.pending().matchesPendingGameState(relative, state)) continue;
			SessionWrites.Entry written = session.get(relative);
			if (written != null && !written.holds(state)) {
				if (written.hasBase()) {
					captures.record(written.pack(), relative, written.baseSha1(), written.baseSize(), state, false);
				}
				continue;
			}
			captures.record(installed.modpackId, relative, item.sha1, item.size, state, true);
		}
		// A session write the installed generation no longer ships as editable still came from the launched game.
		for (SessionWrites.Entry written : session.entries().values()) {
			if (!written.hasBase() || captured.contains(written.path())) continue;
			FileState live = files.get(new FileKey(Root.GAME_DIR, written.path()));
			FileState state = live == null || !live.regularFile() ? ClientOverlaySnapshot.REMOVED : live;
			if (!written.holds(state)) {
				captures.record(written.pack(), written.path(), written.baseSha1(), written.baseSize(), state, false);
			}
		}
		captures.persist();

		if (repairs > 0) {
			StateHistory.snapshotIfDirty(
					storage, reconcileExtraKeys(installed), ClientStateJournal.Kind.SYNC_BACK, installed.modpackId,
					"put-back-" + repairs);
		}
		if (!capture) {
			return new Result(
					observed.verdict(), observed.target(), observed.installed(), observed.active(),
					observed.expectedConfig(), observed.logicalConfig(), observed.plannedConfig(), observed.pending(),
					files, observed.sameFiles(), observed.targetItems(), observed.installedItems(), observed.drift(),
					observed.objects(), observed.mods(), observed.overlay(), observed.installedOverlay(),
					observed.previousCopies(), observed.selection(), observed.baseline(), observed.projectionChanged());
		}
		ClientOverlaySnapshot installedOverlay = storage.overlaySnapshot(installed.modpackId);
		ClientOverlaySnapshot targetOverlay = observed.target() == null || samePackTarget ? installedOverlay
				: storage.overlaySnapshot(observed.target().modpackId);
		UpdatePlanner.SelectionContext selection = observed.selection();
		if (selection != null) selection = selection.withInstalledOverlay(installedOverlay);
		Map<FileKey, FileKey> sameFiles = sameFiles(
				storage, files, observed.target() == null ? installed.modpackId : observed.target().modpackId);
		return new Result(
				observed.verdict(), observed.target(), observed.installed(), observed.active(),
				observed.expectedConfig(), observed.logicalConfig(), observed.plannedConfig(), observed.pending(),
				files, sameFiles, observed.targetItems(), observed.installedItems(), observed.drift(),
				observed.objects(), observed.mods(), targetOverlay, installedOverlay, observed.previousCopies(),
				selection, observed.baseline(), observed.projectionChanged());
	}

	/**
	 * The boot's first step after a session whose in-game commits wrote editable files: the game that kept running may
	 * have written its launched copy back over them. Its bytes are kept as an edit of the version it launched with, the
	 * written bytes go back in place so this boot runs on the new version, and the record is cleared. A path the pending
	 * transaction still owes is left to its replay.
	 */
	public static void settleSessionWrites(ClientStorage storage) throws IOException {
		Objects.requireNonNull(storage, "storage");
		if (!storage.sessionWrites().started()) return;
		ClientStorageMutation.run(storage, () -> {
			SessionWrites session = storage.sessionWrites();
			if (!session.started()) return null;
			Set<String> owed = new HashSet<>();
			UpdateJournal.Cursor pending = new UpdateJournal(storage).read();
			if (pending != null) {
				for (FileEdit operation : pending.transaction().plan().operations()) {
					if (operation.root() == Root.GAME_DIR) {
						owed.add(PathFold.key(LogicalPath.normalize(operation.relativePath())));
					}
				}
			}
			FileCache cache = storage.identity().files;
			OverlayCapture captures = new OverlayCapture(storage);
			Map<SessionWrites.Entry, FileState> diverged = new LinkedHashMap<>();
			for (SessionWrites.Entry written : session.entries().values()) {
				if (owed.contains(PathFold.key(written.path()))) continue;
				FileState live = observeLive(storage.gamePath(written.path()), cache);
				if (written.holds(live)) continue;
				FileState state = live == null ? ClientOverlaySnapshot.REMOVED : live;
				if (written.hasBase()) {
					captures.record(
							written.pack(), written.path(), written.baseSha1(), written.baseSize(), state, false);
				}
				diverged.put(written, state);
			}
			captures.persist();
			if (!diverged.isEmpty()) {
				Set<InstanceTree.Key> keys = new TreeSet<>(InstanceTree.Key.ORDER);
				for (SessionWrites.Entry written : diverged.keySet()) {
					keys.add(new InstanceTree.Key(Root.GAME_DIR, "", written.path()));
				}
				String modpackId = activeModpackId(storage);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.LIVE, modpackId, "before-session-settle");
				for (SessionWrites.Entry written : diverged.keySet()) restoreWritten(storage, cache, written);
				StateHistory.snapshotIfDirty(
						storage, keys, ClientStateJournal.Kind.SYNC_BACK, modpackId,
						"session-settle-" + diverged.size());
			}
			storage.writeSessionWrites(SessionWrites.NONE);
			return null;
		});
	}

	private static FileState observeLive(Path live, FileCache cache) throws IOException {
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(live);
		} catch (NoSuchFileException missing) {
			return null;
		}
		if (!snapshot.isTrackedRegularFile()) return null;
		return new FileState(cache.getOrComputeHashEditable(live, snapshot), snapshot.size(), true);
	}

	private static void restoreWritten(ClientStorage storage, FileCache cache, SessionWrites.Entry written)
			throws IOException {
		Path live = storage.gamePath(written.path());
		if (!written.written().regularFile()) {
			if (Files.deleteIfExists(live)) {
				LOGGER.info("Removed {} again: the running game wrote it back", written.path());
			}
			return;
		}
		Path object = storage.objectFile(written.written().sha1());
		if (!FileIntegrity.matchesNamed(object, written.written().size(), written.written().sha1(), cache)) {
			LOGGER.warn(
					"The updated version of {} is unavailable locally; keeping what the game wrote", written.path());
			return;
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(written.written().sha1()));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						object, live, written.written().size(), written.written().sha1(), VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).cache(cache));
		LOGGER.info("Put the updated {} back: the running game wrote its launched copy over it", written.path());
	}

	private static String activeModpackId(ClientStorage storage) throws IOException {
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		return active == null ? null : active.modpackId;
	}

	public static Result afterAcquisition(ClientStorage storage, Result observed, ModpackLoaderService loader)
			throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		Objects.requireNonNull(loader, "loader");
		FileCache cache = storage.identity().files;
		if (observed.target() == null) return observed;
		Set<String> unresolved = observed.objects().unresolved();
		Set<String> verified = new TreeSet<>();
		for (String hash : unresolved) {
			var item = observed.objects().items().get(normalize(hash));
			if (item != null && FileIntegrity.matchesNamed(storage.objectFile(hash), item.size, hash, cache)) {
				verified.add(hash);
			}
		}
		if (verified.size() != unresolved.size()) {
			throw new IOException(
					"Verified selected-target objects are still missing after acquisition: "
							+ (unresolved.size() - verified.size()));
		}
		ObjectCensus objects = observed.objects().verified(verified);
		ActiveModInspection activeMods = inspectActiveMods(storage, observed.targetItems(), objects, loader);
		List<UpdatePlanner.NestedCandidate> nestedCandidates = inspectNestedCopies(
				storage, activeMods.targetMods(), activeMods.packRoots(), observed.mods().standardRoots(),
				observed.previousCopies(), activeMods.forceCopyServices(), loader);
		ModCensus mods = new ModCensus(
				activeMods.forceCopyServices(), activeMods.targetMods(), observed.mods().standardRoots(),
				observed.mods().standardMods(), nestedCandidates);
		return new Result(
				observed.verdict(), observed.target(), observed.installed(), observed.active(),
				observed.expectedConfig(), observed.logicalConfig(), observed.plannedConfig(), observed.pending(),
				observed.files(), observed.sameFiles(), observed.targetItems(), observed.installedItems(),
				observed.drift(), objects, mods, observed.overlay(), observed.installedOverlay(),
				observed.previousCopies(), observed.selection(), observed.baseline(), observed.projectionChanged());
	}

	/** A projection path that is OS or file-browser litter rather than pack content. */
	private static boolean isJunk(String relativePath) {
		String name = relativePath.substring(relativePath.lastIndexOf('/') + 1);
		return JUNK_NAMES.contains(name.toLowerCase(Locale.ROOT)) || name.startsWith("._") || name.startsWith(".nfs");
	}

	static Map<String, FileState> readProjection(
			ClientStorage storage,
			ClientStorageJsons.ClientGenerationStateFields active,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, FileState> staged = pending.stagedProjectionFiles();
		if (!staged.isEmpty()) return staged;
		Map<String, FileState> files = new LinkedHashMap<>();
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)
				|| FileTrees.isRedirectingLink(activeDirectory)) {
			return files;
		}
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> published = publishedItems(installed);
		FileCache.walkRegularFiles(activeDirectory, (path, snapshot) -> {
			String relative = LogicalPath.normalize(activeDirectory.relativize(path).toString());
			var item = published.get(relative);
			// Finder, Explorer and NFS litter is no drift: a staged swap drops it, and it never makes an update.
			if (item == null && isJunk(relative)) return;
			long size = snapshot.size();
			if (item != null && item.sha1 != null && item.size == size && FileIntegrity
					.matchesObject(path, snapshot, storage.objectFile(item.sha1), item.size, item.sha1, cache)) {
				files.put(relative, new FileState(HashUtils.normalizeSha1(item.sha1), size, true));
			} else {
				files.put(relative, new FileState(cache.getOrComputeHash(path, snapshot), size, true));
			}
		});
		return files;
	}

	static boolean tokenMatches(ModpackJsons.ModpackContentFields installed, ModpackJsons.ModpackContentFields target) {
		return installed != null && target != null && installed.modpackId.equals(target.modpackId)
				&& installed.contentToken.equals(target.contentToken);
	}

	static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> publishedItems(
			ModpackJsons.ModpackContentFields manifest) {
		if (manifest == null || manifest.list == null) return Map.of();
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new TreeMap<>();
		for (var item : manifest.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			items.put(LogicalPath.normalize(item.file), item);
		}
		return Collections.unmodifiableMap(items);
	}

	static Map<String, FileState> advertisedLiveFiles(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems) {
		Map<String, FileState> advertised = new HashMap<>();
		installedItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		targetItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		return advertised;
	}

	private static void putAdvertisedLive(
			Map<String, FileState> advertised,
			ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		if (item == null || item.file == null || item.sha1 == null) return;
		advertised.put(LogicalPath.normalize(item.file), new FileState(item.sha1, item.size, true));
	}

	static Set<String> gamePaths(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		Set<String> paths = new HashSet<>(targetItems.keySet());
		paths.addAll(installedItems.keySet());
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null) {
			for (var entry : installed.ownershipLedger.entries) {
				if (entry != null) paths.add(LogicalPath.normalize(entry.logicalPath));
			}
		}
		paths.addAll(pending.gamePaths());
		return paths;
	}

	static void putFileState(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			Root root,
			Path normalizedRoot,
			Path path,
			FileCache cache,
			Map<String, FileState> advertised) throws IOException {
		String relative = LogicalPath.normalize(
				normalizedRoot.toAbsolutePath().normalize().relativize(path.toAbsolutePath().normalize()).toString());
		FileKey key = new FileKey(root, relative);
		if (files.containsKey(key)) return;
		FileCache.StatSnapshot snapshot;
		try {
			snapshot = FileCache.statSnapshot(path);
		} catch (IOException missing) {
			return;
		}
		if (!snapshot.isTrackedRegularFile()) return;
		long size = snapshot.size();
		FileState expected = advertised.get(relative);
		String hash = expected != null && expected.regularFile()
				? FileIntegrity.observedHash(path, expected.size(), expected.sha1(), cache, snapshot)
				: cache.getOrComputeHash(path, snapshot);
		files.put(key, new FileState(hash, size, true));
	}

	static Set<FileKey> drift(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Map<FileKey, FileState> files) {
		Set<FileKey> drift = new TreeSet<>(FileKey.ORDER);
		for (var entry : installedItems.entrySet()) {
			FileState observed = files.get(new FileKey(Root.PROJECTION, entry.getKey()));
			boolean matches = observed != null && observed.regularFile()
					&& (entry.getValue().editable || observed.size() == entry.getValue().size
							&& entry.getValue().sha1.equalsIgnoreCase(observed.sha1()));
			if (!matches) drift.add(new FileKey(Root.PROJECTION, entry.getKey()));
		}
		return drift;
	}

	private static boolean resetDriftedServerFile(
			ClientStorage storage,
			FileCache cache,
			PendingUpdateView pending,
			ModpackJsons.ModpackContentFields activeTarget,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			FileState live,
			boolean[] snapshotted) throws IOException {
		if (targetItems.isEmpty()) return false;
		String relative = LogicalPath.normalize(item.file);
		var targetItem = targetItems.get(relative);
		if (targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1)
				|| ModpackPathPolicy.isActiveCanonicalMod(relative)) {
			return false;
		}
		if (live == null || !live.regularFile() || !HashUtils.isSha1(live.sha1())) return false;
		long size = live.size();
		if (size == item.size && item.sha1.equalsIgnoreCase(live.sha1())) return false;
		if (pending.matchesPendingGameState(relative, live)) return false;
		Path object = storage.objectFile(item.sha1);
		if (!FileIntegrity.matchesNamed(object, item.size, item.sha1, cache)) {
			LOGGER.warn("Pack version is unavailable locally; keeping the drifted file in place: {}", item.file);
			return false;
		}
		snapshotBeforeReconcile(storage, activeTarget, snapshotted);
		Path livePath = storage.gamePath(relative);
		Path driftObject = storage.objectFile(live.sha1());
		// Each planned object is leased across its write; a shared-root collection cannot remove bytes the plan has not
		// journaled yet.
		ClientObjectStore.leaseForPlan(storage, Set.of(live.sha1()));
		if (!FileIntegrity.matchesNamed(driftObject, size, live.sha1(), cache)) {
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									livePath, driftObject, size, live.sha1(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache));
		}
		ClientObjectStore.leaseForPlan(storage, Set.of(item.sha1));
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								object, livePath, item.size, item.sha1, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE)
						.cache(cache));
		return true;
	}

	private static Set<InstanceTree.Key> reconcileExtraKeys(ModpackJsons.ModpackContentFields activeTarget) {
		Set<InstanceTree.Key> extra = new TreeSet<>(InstanceTree.Key.ORDER);
		if (activeTarget.list == null) return extra;
		for (var item : activeTarget.list) {
			if (item == null || item.file == null) continue;
			String rel = LogicalPath.normalize(item.file);
			if (item.editable || !ModpackPathPolicy.isActiveCanonicalMod(rel)) {
				extra.add(new InstanceTree.Key(Root.GAME_DIR, "", rel));
			}
		}
		return extra;
	}

	private static void snapshotBeforeReconcile(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields activeTarget,
			boolean[] snapshotted) throws IOException {
		if (snapshotted[0]) return;
		snapshotted[0] = true;
		StateHistory.snapshotIfDirty(
				storage, reconcileExtraKeys(activeTarget), ClientStateJournal.Kind.LIVE, activeTarget.modpackId,
				"before-reconcile");
	}

	private static Map<FileKey, FileKey> sameFiles(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			String modpackId) throws IOException {
		Map<FileKey, List<FileKey>> candidates = new HashMap<>();
		for (FileKey key : files.keySet().stream().sorted(FileKey.ORDER).toList()) {
			candidates
					.computeIfAbsent(
							new FileKey(key.root(), PathFold.key(key.relativePath())), ignored -> new ArrayList<>())
					.add(key);
		}
		Map<FileKey, FileKey> sameFiles = new HashMap<>();
		for (List<FileKey> spellings : candidates.values()) {
			for (int index = 1; index < spellings.size(); index++) {
				FileKey spelling = spellings.get(index);
				for (FileKey first : spellings.subList(0, index)) {
					if (sameFiles.containsKey(first)) continue;
					if (PathFold.sameFile(storage.root(first.root()), first.relativePath(), spelling.relativePath())) {
						sameFiles.put(spelling, first);
						break;
					}
				}
			}
		}
		return sameFiles;
	}

	private record ActiveModInspection(
			Set<String> forceCopyServices,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.PackRoot> packRoots) {}

	private record ActiveModEntry(
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			String relative,
			Path source,
			JarFacts cached) {}

	private static ActiveModInspection inspectActiveMods(
			ClientStorage storage,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ObjectCensus objects,
			ModpackLoaderService loader) throws InterruptedIOException {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		Set<String> requiredServices = loader.forceCopyServices();
		boolean checkServices = requiredServices != null && !requiredServices.isEmpty();
		boolean collectPackRoots = loader.discoversNestedConflicts();
		List<ActiveModEntry> entries = new ArrayList<>();
		for (var item : targetItems.values()
				.stream()
				.filter(value -> ModpackPathPolicy.isActiveCanonicalMod(LogicalPath.normalize(value.file)))
				.sorted(Comparator.comparing(value -> value.file))
				.toList()) {
			String hash = normalize(item.sha1);
			if (!objects.present().contains(hash)) continue;
			Path source = storage.objectFile(item.sha1);
			entries.add(
					new ActiveModEntry(
							item, LogicalPath.normalize(item.file), source,
							modCache.getCachedFactsOrNull(item.sha1, source)));
		}
		List<ActiveModEntry> missed = entries.stream().filter(entry -> entry.cached() == null).toList();
		Map<String, JarFacts> inspectedMisses = new HashMap<>();
		if (!missed.isEmpty()) {
			List<JarFacts> inspected = BoundedFanOut.map(
					"AutoModpackModInspect", Math.min(MAX_INSPECT_WORKERS, Runtime.getRuntime().availableProcessors()),
					missed, entry -> {
						try {
							return modCache.inspect(entry.source(), entry.item().sha1, cache);
						} catch (IOException e) {
							LOGGER.error("Failed to inspect mod metadata for path: {}", entry.source(), e);
							return null;
						}
					});
			for (int i = 0; i < missed.size(); i++) {
				if (inspected.get(i) != null) inspectedMisses.put(missed.get(i).relative(), inspected.get(i));
			}
		}
		Set<String> forceCopyPaths = new TreeSet<>();
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		List<NestedConflicts.PackRoot> packRoots = new ArrayList<>();
		for (ActiveModEntry entry : entries) {
			JarFacts inspection = entry.cached() != null ? entry.cached() : inspectedMisses.get(entry.relative());
			if (inspection == null) continue;
			if (checkServices && inspection.providesAny(requiredServices)) forceCopyPaths.add(entry.relative());
			if (!inspection.hasMetadata()) continue;
			mods.add(
					new UpdatePlan.ModInfo(
							entry.relative(), entry.item().sha1, entry.item().size, inspection.version(),
							inspection.ids(), inspection.deps()));
			if (collectPackRoots && !ModpackPathPolicy.isSelfMod(inspection.ids())) {
				packRoots.add(new NestedConflicts.PackRoot(entry.relative(), inspection));
			}
		}
		return new ActiveModInspection(Set.copyOf(forceCopyPaths), mods, packRoots);
	}

	private static List<UpdatePlanner.NestedCandidate> inspectNestedCopies(
			ClientStorage storage,
			List<UpdatePlan.ModInfo> targetMods,
			List<NestedConflicts.PackRoot> packRoots,
			List<NestedConflicts.StandardRoot> standardRoots,
			List<UpdatePlan.NestedCopy> previousCopies,
			Set<String> forceCopyPaths,
			ModpackLoaderService loader) throws IOException {
		FileCache cache = storage.identity().files;
		if (!loader.discoversNestedConflicts()) return List.of();
		Set<String> packRootIds = new HashSet<>();
		for (UpdatePlan.ModInfo mod : targetMods) {
			if (!ModpackPathPolicy.isSelfMod(mod.ids())) packRootIds.addAll(mod.ids());
		}
		List<GeneratedBundle.Item> items = new ArrayList<>();
		Set<NestedConflicts.Collider> colliders = new LinkedHashSet<>();
		Set<String> previouslyCopiedPaths = previousCopies.stream()
				.map(UpdatePlan.NestedCopy::relativePath)
				.collect(Collectors.toSet());
		for (NestedConflicts.Candidate candidate : NestedConflicts
				.detect(packRoots, standardRoots, packRootIds, previouslyCopiedPaths, forceCopyPaths)) {
			JarUtils.validateStreamedJar(candidate.source().open());
			items.add(new GeneratedBundle.Item(candidate.entryName(), candidate.source()));
			colliders.addAll(candidate.colliders());
		}
		if (items.isEmpty()) return List.of();
		Path staging = Files.createTempFile(storage.stagingDirectory(), "bundle-", ".jar");
		String hash;
		long size;
		try {
			var digest = HashUtils.newSha1Digest();
			try (var out = new DigestOutputStream(Files.newOutputStream(staging), digest)) {
				GeneratedBundle.generate(items, out);
			}
			hash = HexFormat.of().formatHex(digest.digest());
			size = Files.size(staging);
			Path storeFile = storage.objectFile(hash);
			ClientObjectStore.leaseForPlan(storage, Set.of(hash));
			if (!FileIntegrity.matchesNamed(storeFile, size, hash, cache)) {
				VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request.of(
								staging, storeFile, size, hash, VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(cache));
			}
		} finally {
			Files.deleteIfExists(staging);
		}
		String relativePath = ModpackPathPolicy.generatedBundlePath();
		Path liveBundle = storage.gameDirectory().resolve(relativePath);
		if (Files.exists(liveBundle, LinkOption.NOFOLLOW_LINKS)
				&& !isGeneratedBundle(liveBundle, relativePath, hash, previousCopies, cache)) {
			LOGGER.warn(
					"A foreign file occupies the reserved generated-bundle path {}; this plan installs no generated dependency copies",
					relativePath);
			return List.of();
		}
		return List
				.of(new UpdatePlanner.NestedCandidate(new UpdatePlan.NestedCopy(relativePath, hash, size), colliders));
	}

	private static boolean isGeneratedBundle(
			Path liveBundle,
			String relativePath,
			String bundleHash,
			List<UpdatePlan.NestedCopy> previousCopies,
			FileCache cache) throws IOException {
		if (!Files.isRegularFile(liveBundle, LinkOption.NOFOLLOW_LINKS)) return false;
		String observed = cache.getOrComputeHash(liveBundle);
		if (observed.equalsIgnoreCase(bundleHash)) return true;
		for (UpdatePlan.NestedCopy previous : previousCopies) {
			if (previous.relativePath().equalsIgnoreCase(relativePath) && previous.sha1().equalsIgnoreCase(observed)) {
				return true;
			}
		}
		return false;
	}

	/** The one observation entry point: the quick sync verdict, the full planning inventory, the removal inventory, or the object report. */
	enum Mode {
		VERDICT, PLAN, REMOVAL, OBJECTS
	}

	static Result observe(
			ClientStorage storage,
			SelectedModpackTarget selectedTarget,
			ClientConfigJsons.ClientConfigFieldsV3 currentConfig,
			Mode mode) throws IOException {
		Objects.requireNonNull(storage, "storage");
		FileCache cache = storage.identity().files;
		ClientConfigJsons.ClientConfigFieldsV3 config = currentConfig == null
				? new ClientConfigJsons.ClientConfigFieldsV3()
				: new ClientConfigJsons.ClientConfigFieldsV3(currentConfig);
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		ModpackJsons.ModpackContentFields committed = committed(
				storage, active, mode == Mode.OBJECTS || mode == Mode.VERDICT);
		ModpackJsons.ModpackContentFields target = selectedTarget == null ? null : selectedTarget.flatTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs
				.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = pending.logicalConfig(config, expectedConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = new ClientConfigJsons.ClientConfigFieldsV3(
				logicalConfig);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = target == null ? Map.of()
				: publishedItems(target);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = publishedItems(installed);
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		if (mode == Mode.OBJECTS) {
			Set<FileKey> drift = Set.of();
			return new Result(
					Verdict.CURRENT, target, installed, active, expectedConfig, logicalConfig, plannedConfig, pending,
					files, Map.of(), targetItems, installedItems, drift,
					census(storage, targetItems, installedItems, Baseline.EMPTY, drift, pending), ModCensus.EMPTY, null,
					null, null, null, Baseline.EMPTY, false);
		}
		if (mode == Mode.VERDICT) {
			return verdict(
					storage, cache, target, installed, active, expectedConfig, logicalConfig, plannedConfig, pending,
					targetItems, installedItems, files);
		}

		for (var entry : readProjection(storage, active, installed, pending).entrySet()) {
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());
		}
		Map<String, FileState> advertised = advertisedLiveFiles(targetItems, installedItems);
		ClientOverlaySnapshot overlay = null;
		ClientOverlaySnapshot installedOverlay;
		String targetOverlayPack = target == null ? null : target.modpackId;
		if (targetOverlayPack != null && !targetOverlayPack.isBlank()) {
			overlay = storage.overlaySnapshot(targetOverlayPack);
		}
		String installedOverlayPack = installed == null ? targetOverlayPack : installed.modpackId;
		installedOverlay = overlay;
		if (installedOverlayPack != null && !installedOverlayPack.isBlank()
				&& !installedOverlayPack.equals(targetOverlayPack)) {
			installedOverlay = storage.overlaySnapshot(installedOverlayPack);
		}

		List<Path> modChildren = List.of();
		// A relocated mods/ directory is a supported setup, so the root itself may resolve through a symbolic link or
		// junction; every entry inside it is still checked on its own.
		if (Files.isDirectory(storage.modsDirectory())) {
			try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
				modChildren = stream.toList();
			}
			for (Path path : modChildren) {
				putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), path, cache, advertised);
			}
		}
		Set<String> listedMods = new HashSet<>();
		for (Path path : modChildren) listedMods.add(PathFold.key("mods/" + path.getFileName()));
		List<NestedConflicts.StandardRoot> standardRoots = List.of();
		List<UpdatePlan.ModInfo> standardMods = List.of();
		if (target != null) {
			standardRoots = standardRoots(storage, modChildren);
			standardMods = standardMods(standardRoots);
		}
		for (String gamePath : gamePaths(targetItems, installedItems, installed, pending)) {
			if (isDirectModsChild(gamePath) && !listedMods.contains(PathFold.key(gamePath))) continue;
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache,
					advertised);
		}
		putLedgerPaths(storage, files, installed, advertised);
		putLedgerPaths(storage, files, target, advertised);

		Baseline baseline = Baseline.EMPTY;
		UpdatePlanner.SelectionContext selection = null;
		Set<String> deselected = Set.of();
		if (target != null && installed != null) {
			deselected = deselectedPaths(installed, selectedTarget);
			boolean switches = !installed.modpackId.equals(target.modpackId);
			if (switches || !deselected.isEmpty()) {
				Set<String> leavingKeys = deselected.stream().map(PathFold::key).collect(Collectors.toSet());
				baseline = readBaseline(storage, path -> switches || leavingKeys.contains(PathFold.key(path)));
			}
		}
		if (target == null && installed != null) baseline = readBaseline(storage, path -> true);

		Set<FileKey> drift = drift(installedItems, files);
		ObjectCensus objects = census(storage, targetItems, installedItems, baseline, drift, pending);
		ModCensus mods = new ModCensus(Set.of(), List.of(), standardRoots, standardMods, List.of());
		List<UpdatePlan.NestedCopy> previousCopies = target == null ? List.of()
				: previousCopies(storage, installed, pending);
		if (!baseline.priorGameDir().isEmpty()) {
			Set<String> available = new TreeSet<>();
			for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) {
				if (objects.present().contains(normalize(file.sha1()))) available.add(normalize(file.sha1()));
			}
			baseline = new Baseline(baseline.priorGameDir(), available);
		}
		if (target != null && installed != null) {
			selection = new UpdatePlanner.SelectionContext(
					installed.modpackId, installed, installedOverlay, baseline.priorGameDir(),
					baseline.availableObjectHashes(), deselected);
		}
		return new Result(
				Verdict.CURRENT, target, installed, active, expectedConfig, logicalConfig, plannedConfig, pending,
				files, Map.of(), targetItems, installedItems, drift, objects, mods, overlay, installedOverlay,
				previousCopies, selection, baseline, false);
	}

	private static Result verdict(
			ClientStorage storage,
			FileCache cache,
			ModpackJsons.ModpackContentFields target,
			ModpackJsons.ModpackContentFields installed,
			ClientStorageJsons.ClientGenerationStateFields active,
			ClientConfigJsons.ClientConfigFieldsV3 expectedConfig,
			ClientConfigJsons.ClientConfigFieldsV3 logicalConfig,
			ClientConfigJsons.ClientConfigFieldsV3 plannedConfig,
			PendingUpdateView pending,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Map<FileKey, FileState> files) throws IOException {
		boolean projectionPresent = Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
		boolean projectionUsable = projectionPresent && active != null
				&& (target.contentToken.isBlank() || target.contentToken.equals(active.contentToken));
		Map<String, FileState> projection = projectionUsable ? readProjection(storage, active, installed, pending)
				: Map.of();
		for (var entry : projection.entrySet()) {
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());
		}
		Map<String, FileState> advertised = advertisedLiveFiles(targetItems, installedItems);
		for (String gamePath : gamePaths(Map.of(), installedItems, installed, pending)) {
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache,
					advertised);
		}
		Verdict verdict = projectionPresent ? evaluate(active, target, files, projection) : Verdict.UPDATE;
		boolean projectionChanged = verdict == Verdict.UPDATE && tokenMatches(installed, target);
		return new Result(
				verdict, target, installed, active, expectedConfig, logicalConfig, plannedConfig, pending, files,
				Map.of(), targetItems, installedItems, drift(installedItems, files), ObjectCensus.EMPTY,
				ModCensus.EMPTY, null, null, null, null, Baseline.EMPTY, projectionChanged);
	}

	private static ModpackJsons.ModpackContentFields committed(
			ClientStorage storage,
			ClientStorageJsons.ClientGenerationStateFields active,
			boolean tolerant) throws IOException {
		if (active == null) return null;
		try {
			return new ClientGenerationStore(storage).readActiveTarget(active)
					.map(SelectedModpackTarget::flatTarget)
					.orElse(null);
		} catch (IOException unavailable) {
			if (!tolerant) throw unavailable;
			LOGGER.info(
					"The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			return null;
		} catch (RuntimeException unavailable) {
			if (!tolerant) throw unavailable;
			LOGGER.info(
					"The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			return null;
		}
	}

	private static void putLedgerPaths(
			ClientStorage storage,
			Map<FileKey, FileState> files,
			ModpackJsons.ModpackContentFields manifest,
			Map<String, FileState> advertised) throws IOException {
		if (manifest == null || manifest.ownershipLedger == null) return;
		FileCache cache = storage.identity().files;
		for (String logicalPath : OwnershipLedger.fromFields(manifest.ownershipLedger).entries().keySet()) {
			Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
			if (cleanup.isEmpty() || cleanup.get().root() != Root.GAME_DIR || files.containsKey(cleanup.get())) {
				continue;
			}
			putFileState(
					storage, files, Root.GAME_DIR, storage.gameDirectory(),
					storage.gamePath(cleanup.get().relativePath()), cache, advertised);
		}
	}

	/** The player's own jars directly in the mods folder, with the ids pinning and conflicts are judged by. */
	public static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage) throws IOException {
		if (!Files.isDirectory(storage.modsDirectory())) return List.of();
		try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
			return standardRoots(storage, stream.toList());
		}
	}

	/** The same roots over a listing the caller already took, so one planning pass lists the mods folder once. */
	private static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, List<Path> children)
			throws IOException {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		List<NestedConflicts.StandardRoot> roots = new ArrayList<>();
		for (Path path : children.stream().filter(Files::isRegularFile).sorted().toList()) {
			JarFacts mod = modCache.getModOrNull(path, cache);
			if (mod == null) continue;
			String relativePath = LogicalPath
					.normalize(storage.gameDirectory().relativize(path.toAbsolutePath().normalize()).toString());
			if (ModpackPathPolicy.isGeneratedBundlePath(relativePath) || ModpackPathPolicy.isSelfMod(mod.ids())) {
				continue;
			}
			roots.add(new NestedConflicts.StandardRoot(relativePath, mod));
		}
		return roots;
	}

	/** A direct child of {@code mods/}: the directory listing already observed every one that exists, so one it did not list is absent. */
	private static boolean isDirectModsChild(String logicalPath) {
		return logicalPath.startsWith("mods/") && logicalPath.indexOf('/', "mods/".length()) < 0;
	}

	private static Baseline readBaseline(ClientStorage storage, Predicate<String> leaving) throws IOException {
		return new Baseline(StateHistory.priorGameDir(storage, leaving), Set.of());
	}

	private static ObjectCensus census(
			ClientStorage storage,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Baseline baseline,
			Set<FileKey> drift,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		Map<String, Long> sizes = new LinkedHashMap<>();
		Set<String> targetHashes = new TreeSet<>();
		Set<String> committedHashes = new TreeSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			targetHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		for (var item : installedItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			committedHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		Set<String> required = new TreeSet<>(targetHashes);
		for (FileKey key : drift) {
			var item = installedItems.get(key.relativePath());
			if (item != null && item.sha1 != null) required.add(normalize(item.sha1));
		}
		Set<String> baselineHashes = new TreeSet<>();
		for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) {
			String hash = normalize(file.sha1());
			baselineHashes.add(hash);
			required.add(hash);
			sizes.putIfAbsent(hash, file.size());
		}
		Set<String> present = new TreeSet<>();
		Set<String> corrupt = new TreeSet<>();
		Set<String> missing = new TreeSet<>();
		Map<String, List<Path>> sources = new LinkedHashMap<>();
		for (String hash : required) {
			var item = items.get(hash);
			Long knownSize = sizes.get(hash);
			long size = knownSize == null ? -1 : knownSize;
			Path object = storage.objectFile(hash);
			if (FileIntegrity.matchesNamed(object, size, hash, cache)) {
				present.add(hash);
				continue;
			}
			// A baseline object that is not in CAS is already reported by the empty availability set; it is never fetched.
			if (baselineHashes.contains(hash) && !targetHashes.contains(hash) && !committedHashes.contains(hash)) {
				continue;
			}
			if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) corrupt.add(hash);
			List<Path> verified = new ArrayList<>();
			for (Path candidate : candidatePaths(storage, item, pending)) {
				if (FileIntegrity.matchesObject(candidate, object, size, hash, cache)) verified.add(candidate);
			}
			if (!verified.isEmpty()) sources.put(hash, List.copyOf(verified));
			else missing.add(hash);
		}
		List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (var item : targetItems.values()) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			if (!missing.contains(hash) || !seen.add(hash)) continue;
			fetchItems.add(item);
		}
		return new ObjectCensus(targetHashes, present, corrupt, missing, sources, items, fetchItems);
	}

	static List<Path> candidatePaths(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			PendingUpdateView pending) {
		if (item == null || item.file == null) return List.of();
		String relative = LogicalPath.normalize(item.file);
		List<Path> candidates = new ArrayList<>();
		candidates.add(storage.gamePath(relative));
		candidates.add(storage.activePath(relative));
		UpdateTransaction transaction = pending.pending();
		if (transaction != null && transaction.plan().files() != null) {
			for (UpdatePlan.FileEdit projected : transaction.plan().files()) {
				if (projected == null || projected.root() != Root.PROJECTION || projected.after() == null
						|| !HashUtils.isSha1(projected.expectedHash())) {
					continue;
				}
				if (!relative.equals(LogicalPath.normalize(projected.relativePath()))) continue;
				candidates.add(storage.objectFile(projected.expectedHash()));
			}
		}
		return candidates;
	}

	private static List<UpdatePlan.NestedCopy> previousCopies(
			ClientStorage storage,
			ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		UpdateTransaction transaction = pending.pending();
		if (transaction != null) {
			if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return List.of();
			return transaction.plan().generatedCopies();
		}
		if (installed == null) return List.of();
		UpdatePlan.NestedCopy bundle = storage.activeBundle();
		return bundle == null ? List.of() : List.of(bundle);
	}

	private static List<UpdatePlan.ModInfo> standardMods(List<NestedConflicts.StandardRoot> roots) throws IOException {
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		for (NestedConflicts.StandardRoot root : roots) {
			mods.add(
					new UpdatePlan.ModInfo(
							root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(),
							root.mod().ids(), root.mod().deps()));
		}
		return mods;
	}

	private static Set<String> deselectedPaths(
			ModpackJsons.ModpackContentFields installed,
			SelectedModpackTarget target) {
		if (installed.selectedGroups == null || !installed.modpackId.equals(target.manifest().modpackId())) {
			return Set.of();
		}
		Set<String> paths = new HashSet<>();
		target.manifest().groups().forEach((groupId, group) -> {
			if (installed.selectedGroups.contains(groupId) && !target.selection().selectedGroups().contains(groupId)) {
				group.files().keySet().forEach(path -> paths.add(LogicalPath.normalize(path)));
			}
		});
		return paths;
	}

	/** Pure: the pointer the target token names holds, every advertised projection name is present and matching, and none is extra. */
	static Verdict evaluate(
			ClientStorageJsons.ClientGenerationStateFields active,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		if (active == null) return Verdict.UPDATE;
		if (target == null || target.list == null) return Verdict.UPDATE;
		if (!target.contentToken.isBlank() && !target.contentToken.equals(active.contentToken)) return Verdict.UPDATE;
		for (var item : target.list) {
			if (item == null || item.file == null || item.sha1 == null) return Verdict.UPDATE;
			FileState observed = files.get(new FileKey(Root.PROJECTION, LogicalPath.normalize(item.file)));
			if (observed == null || !observed.regularFile()) return Verdict.UPDATE;
			if (item.editable) continue;
			if (observed.size() != item.size || !item.sha1.equalsIgnoreCase(observed.sha1())) return Verdict.UPDATE;
		}
		Set<String> targetPaths = target.list.stream()
				.map(item -> LogicalPath.normalize(item.file))
				.collect(Collectors.toSet());
		for (String relative : projection.keySet()) {
			if (!targetPaths.contains(relative)) return Verdict.UPDATE;
		}
		return Verdict.CURRENT;
	}

	static String normalize(String hash) {
		return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
	}
}
