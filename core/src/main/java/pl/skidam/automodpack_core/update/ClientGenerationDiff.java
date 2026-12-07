package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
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
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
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
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * One observation of the committed client generation against a target manifest: the projection and game-directory
 * path inventory, the object census, the mod census, drift, and the pending journal's staged state. {@link #reconcile}
 * is the one editable-state mutation, and {@link #afterAcquisition} fills the target-jar half once acquisition made its
 * bytes available. {@link ClientGenerationVerdict} gives the cheap login answer, {@link ClientGenerationInventory} the
 * full planning observation.
 */
public final class ClientGenerationDiff {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationDiff.class);
	// Receipt, 482 ATM10 jars inspected with a warm file cache: Linux 12 cpus 1 worker 880-1080 ms, 2 workers 460-480 ms,
	// 4 workers 280-320 ms, 8 workers 270-280 ms, 12 workers ~330 ms; Windows 11 NTFS 6 cpus 1 worker 2.2-3.5 s, 4 workers
	// 0.66-0.69 s, 8 workers 0.65-0.73 s. Past eight only contention grows.
	private static final int MAX_INSPECT_WORKERS = 8;
	// OS and file-browser litter that is never pack content unless the pack ships that exact path; removed best effort.
	private static final Set<String> JUNK_NAMES = Set.of(".ds_store", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db", "desktop.ini", ".directory");

	private ClientGenerationDiff() {}

	public enum Verdict {
		CURRENT, UPDATE
	}

	public record ObjectCensus(Set<String> targetHashes, Set<String> present, Set<String> corrupt, Set<String> missing, Map<String, List<Path>> sources,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items, List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems) {
		public static final ObjectCensus EMPTY = new ObjectCensus(Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of(), List.of());

		public ObjectCensus {
			targetHashes = canonical(targetHashes);
			present = canonical(present);
			corrupt = canonical(corrupt);
			missing = canonical(missing);
			Map<String, List<Path>> normalizedSources = new LinkedHashMap<>();
			if (sources != null) for (var entry : sources.entrySet()) normalizedSources.put(normalize(entry.getKey()), List.copyOf(entry.getValue()));
			sources = Collections.unmodifiableMap(normalizedSources);
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> normalizedItems = new LinkedHashMap<>();
			if (items != null) for (var entry : items.entrySet()) normalizedItems.put(normalize(entry.getKey()), entry.getValue());
			items = Collections.unmodifiableMap(normalizedItems);
			fetchItems = List.copyOf(fetchItems == null ? List.of() : fetchItems);
		}

		private static Set<String> canonical(Collection<String> values) {
			if (values == null) return Set.of();
			TreeSet<String> normalized = new TreeSet<>();
			for (String value : values) if (value != null) normalized.add(normalize(value));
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

	public record ModCensus(Set<String> forceCopyServices, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.StandardRoot> standardRoots,
			List<UpdatePlan.ModInfo> standardMods, List<UpdatePlanner.NestedCandidate> nestedCandidates) {
		public static final ModCensus EMPTY = new ModCensus(Set.of(), List.of(), List.of(), List.of(), List.of());

		public ModCensus {
			forceCopyServices = Collections.unmodifiableSet(new TreeSet<>(forceCopyServices == null ? Set.of() : forceCopyServices));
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
			if (availableObjectHashes != null) for (String hash : availableObjectHashes) if (hash != null) hashes.add(normalize(hash));
			availableObjectHashes = Collections.unmodifiableSet(hashes);
		}
	}

	public record Result(Verdict verdict, ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed,
			ClientStorageJsons.ClientGenerationStateFields active,
			ClientConfigJsons.ClientConfigFieldsV3 expectedConfig, ClientConfigJsons.ClientConfigFieldsV3 logicalConfig, ClientConfigJsons.ClientConfigFieldsV3 plannedConfig,
			PendingUpdateView pending, Map<FileKey, FileState> files, Map<FileKey, FileKey> sameFiles,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems, Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems,
			Set<FileKey> drift, ObjectCensus objects, ModCensus mods,
			ClientOverlaySnapshot overlay, ClientOverlaySnapshot installedOverlay, List<UpdatePlan.NestedCopy> previousCopies, UpdatePlanner.SelectionContext selection, Baseline baseline,
			boolean projectionChanged) {

		public Result {
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files == null ? Map.of() : files));
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			targetItems = targetItems == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(targetItems));
			installedItems = installedItems == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(installedItems));
			Set<FileKey> ordered = new TreeSet<>(FileKey.ORDER);
			if (drift != null) ordered.addAll(drift);
			drift = Collections.unmodifiableSet(ordered);
			objects = objects == null ? ObjectCensus.EMPTY : objects;
			mods = mods == null ? ModCensus.EMPTY : mods;
			previousCopies = List.copyOf(previousCopies == null ? List.of() : previousCopies);
			baseline = baseline == null ? Baseline.EMPTY : baseline;
			expectedConfig = expectedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(expectedConfig);
			logicalConfig = logicalConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
			plannedConfig = plannedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(plannedConfig);
		}

		/** Assembles the pure planner input from this one observation; the caller adds switch consequences and file-slot checks. */
		public UpdatePlanner.Input plannerInput(ClientConfigJsons.ClientConfigFieldsV3 planned, ExistingMods existingMods) {
			return new UpdatePlanner.Input(installed, target, files, mods.forceCopyServices(), mods.targetMods(), mods.standardMods(),
					previousCopies, mods.nestedCandidates(), selection, planned, existingMods, pending.owed(), sameFiles,
					targetItems, installedItems);
		}

		/** Assembles the removal planner input; the baseline was observed before reconcile, as removal requires. */
		public UpdatePlanner.RemovalInput removalInput(ClientConfigJsons.ClientConfigFieldsV3 planned) {
			return new UpdatePlanner.RemovalInput(installed, baseline.priorGameDir(), files, baseline.availableObjectHashes(), planned, pending.owed(), sameFiles);
		}
	}

	public static Result reconcile(ClientStorage storage, Result observed) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		FileCache cache = storage.identity().files;
		ModpackJsons.ModpackContentFields installed = observed.installed();
		if (installed == null || installed.list == null) return observed;

		Map<FileKey, FileState> files = new LinkedHashMap<>(observed.files());
		boolean samePackTarget = observed.target() != null && observed.target().modpackId.equals(installed.modpackId);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = samePackTarget ? observed.targetItems() : Map.of();
		Set<String> initialDeletedPaths = Set.copyOf(storage.readOverlayState(installed.modpackId).deletedPaths);
		Set<String> deletedPaths = new TreeSet<>(UpdatePlanner.retainedTombstones(initialDeletedPaths, installed));
		boolean[] snapshotted = {false};
		boolean mutated = false;
		int repairs = 0;
		Map<String, FileState> overlayFiles = observed.installedOverlay() == null ? null : new LinkedHashMap<>(observed.installedOverlay().files());

		for (var item : installed.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			String relative = LogicalPath.normalize(item.file);
			FileKey liveKey = new FileKey(Root.GAME_DIR, relative);
			FileState live = files.get(liveKey);
			if (!item.editable) {
				if (resetDriftedServerFile(storage, cache, observed.pending(), installed, targetItems, item, live, snapshotted)) {
					files.put(liveKey, new FileState(item.sha1, item.size, true));
					repairs++;
					mutated = true;
				}
				continue;
			}
			Path livePath = storage.gamePath(relative);
			var targetItem = samePackTarget ? targetItems.get(relative) : null;
			if (live == null || !live.regularFile()) {
				if (observed.pending().matchesPendingGameState(relative, new FileState(null, -1, false))) continue;
				if (targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
					if (overlayFiles != null && overlayFiles.remove(relative) != null) {
						snapshotBeforeReconcile(storage, installed, snapshotted);
						mutated = true;
					}
					deletedPaths.remove(relative);
					continue;
				}
				if (overlayFiles != null && overlayFiles.remove(relative) != null) {
					snapshotBeforeReconcile(storage, installed, snapshotted);
					mutated = true;
				}
				if (overlayFiles != null) overlayFiles.put(relative, new FileState(null, -1, false));
				deletedPaths.add(relative);
				mutated = true;
				continue;
			}
			FileState state = new FileState(live.sha1(), live.size(), true);
			if (observed.pending().matchesPendingGameState(relative, state)) continue;
			if (item.sha1.equalsIgnoreCase(state.sha1()) && item.size == state.size() || targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
				if (overlayFiles != null && overlayFiles.remove(relative) != null) {
					snapshotBeforeReconcile(storage, installed, snapshotted);
					mutated = true;
				}
				deletedPaths.remove(relative);
				continue;
			}
			if (!HashUtils.isSha1(state.sha1()) || state.size() < 0) continue;
			snapshotBeforeReconcile(storage, installed, snapshotted);
			Path object = storage.objectFile(state.sha1());
			if (!FileIntegrity.matchesNamed(object, state.size(), state.sha1(), cache))
				VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(livePath, object, state.size(), state.sha1(), VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).cache(cache));
			if (overlayFiles != null) overlayFiles.put(relative, state);
			deletedPaths.remove(relative);
			mutated = true;
		}

		if (!deletedPaths.equals(initialDeletedPaths)) {
			snapshotBeforeReconcile(storage, installed, snapshotted);
			storage.writeOverlayState(installed.modpackId, deletedPaths);
			mutated = true;
		}
		if (mutated && overlayFiles != null) storage.replaceOverlayFiles(installed.modpackId, overlayFiles);
		ClientOverlaySnapshot patchedOverlay = observed.installedOverlay();
		if (mutated && overlayFiles != null) {
			for (String removed : initialDeletedPaths) if (!deletedPaths.contains(removed) && !overlayFiles.containsKey(removed)) overlayFiles.remove(removed);
			for (String deleted : deletedPaths) overlayFiles.put(deleted, new FileState(null, -1, false));
			patchedOverlay = ClientOverlaySnapshot.of(overlayFiles);
		}
		if (repairs > 0)
			StateHistory.snapshotIfDirty(storage, reconcileExtraKeys(installed), ClientStateJournal.Kind.SYNC_BACK, installed.modpackId, "put-back-" + repairs);
		boolean sameOverlay = observed.target() == null || observed.target().modpackId.equals(installed.modpackId);
		ClientOverlaySnapshot plannedOverlay = sameOverlay ? patchedOverlay : observed.overlay();
		if (sameOverlay && patchedOverlay != null) {
			files.keySet().removeIf(key -> key.root() == Root.OVERLAY);
			for (var entry : patchedOverlay.files().entrySet()) files.put(new FileKey(Root.OVERLAY, entry.getKey()), entry.getValue());
		}
		UpdatePlanner.SelectionContext selection = observed.selection();
		if (selection != null && patchedOverlay != null)
			selection = new UpdatePlanner.SelectionContext(selection.previousModpackId(), selection.previousManifest(), patchedOverlay.files(), selection.priorGameDir(),
					selection.availableBaselineObjects(), selection.deselectedPaths());
		Map<FileKey, FileKey> sameFiles = sameFiles(storage, files, observed.target() == null ? installed.modpackId : observed.target().modpackId);
		return new Result(observed.verdict(), observed.target(), observed.installed(), observed.active(),
				observed.expectedConfig(), observed.logicalConfig(), observed.plannedConfig(), observed.pending(), files, sameFiles, observed.targetItems(),
				observed.installedItems(), observed.drift(), observed.objects(), observed.mods(), plannedOverlay, patchedOverlay, observed.previousCopies(), selection,
				observed.baseline(), observed.projectionChanged());
	}

	public static Result afterAcquisition(ClientStorage storage, Result observed, ModpackLoaderService loader) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		Objects.requireNonNull(loader, "loader");
		FileCache cache = storage.identity().files;
		if (observed.target() == null) return observed;
		Set<String> unresolved = observed.objects().unresolved();
		Set<String> verified = new TreeSet<>();
		for (String hash : unresolved) {
			var item = observed.objects().items().get(normalize(hash));
			if (item != null && FileIntegrity.matchesNamed(storage.objectFile(hash), item.size, hash, cache)) verified.add(hash);
		}
		if (verified.size() != unresolved.size())
			throw new IOException("Verified selected-target objects are still missing after acquisition: " + (unresolved.size() - verified.size()));
		ObjectCensus objects = observed.objects().verified(verified);
		ActiveModInspection activeMods = inspectActiveMods(storage, observed.targetItems(), objects, loader);
		List<UpdatePlanner.NestedCandidate> nestedCandidates = inspectNestedCopies(storage, activeMods.targetMods(), activeMods.packRoots(), observed.mods().standardRoots(),
				observed.previousCopies(), activeMods.forceCopyServices(), loader);
		ModCensus mods = new ModCensus(activeMods.forceCopyServices(), activeMods.targetMods(), observed.mods().standardRoots(), observed.mods().standardMods(), nestedCandidates);
		return new Result(observed.verdict(), observed.target(), observed.installed(), observed.active(),
				observed.expectedConfig(), observed.logicalConfig(), observed.plannedConfig(), observed.pending(), observed.files(), observed.sameFiles(), observed.targetItems(),
				observed.installedItems(), observed.drift(), objects, mods, observed.overlay(), observed.installedOverlay(), observed.previousCopies(), observed.selection(),
				observed.baseline(), observed.projectionChanged());
	}

	/** A projection path that is OS or file-browser litter rather than pack content. */
	private static boolean isJunk(String relativePath) {
		String name = relativePath.substring(relativePath.lastIndexOf('/') + 1);
		return JUNK_NAMES.contains(name.toLowerCase(Locale.ROOT)) || name.startsWith("._") || name.startsWith(".nfs");
	}

	static Map<String, FileState> readProjection(ClientStorage storage, ClientStorageJsons.ClientGenerationStateFields active, ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending) throws IOException {
		FileCache cache = storage.identity().files;
		Map<String, FileState> staged = pending.stagedProjectionFiles();
		if (!staged.isEmpty()) return staged;
		Map<String, FileState> files = new LinkedHashMap<>();
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(activeDirectory)) return files;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> published = publishedItems(installed);
		FileCache.walkRegularFiles(activeDirectory, (path, snapshot) -> {
			String relative = LogicalPath.normalize(activeDirectory.relativize(path).toString());
			var item = published.get(relative);
			// Finder, Explorer and NFS litter is no drift: a staged swap drops it, and it never makes an update.
			if (item == null && isJunk(relative)) return;
			long size = snapshot.size();
			if (item != null && item.sha1 != null && item.size == size && FileIntegrity.matchesObject(path, snapshot, storage.objectFile(item.sha1), item.size, item.sha1, cache))
				files.put(relative, new FileState(HashUtils.normalizeSha1(item.sha1), size, true));
			else
				files.put(relative, new FileState(cache.getOrComputeHash(path, snapshot), size, true));
		});
		return files;
	}

	static boolean tokenMatches(ModpackJsons.ModpackContentFields installed, ModpackJsons.ModpackContentFields target) {
		return installed != null && target != null && installed.modpackId.equals(target.modpackId) && installed.contentToken.equals(target.contentToken);
	}

	static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> publishedItems(ModpackJsons.ModpackContentFields manifest) {
		if (manifest == null || manifest.list == null) return Map.of();
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new TreeMap<>();
		for (var item : manifest.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			items.put(LogicalPath.normalize(item.file), item);
		}
		return Collections.unmodifiableMap(items);
	}

	static Map<String, FileState> advertisedLiveFiles(Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems) {
		Map<String, FileState> advertised = new HashMap<>();
		installedItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		targetItems.values().forEach(item -> putAdvertisedLive(advertised, item));
		return advertised;
	}

	private static void putAdvertisedLive(Map<String, FileState> advertised, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		if (item == null || item.file == null || item.sha1 == null) return;
		advertised.put(LogicalPath.normalize(item.file), new FileState(item.sha1, item.size, true));
	}

	static Set<String> gamePaths(Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems, ModpackJsons.ModpackContentFields installed, PendingUpdateView pending) throws IOException {
		Set<String> paths = new HashSet<>(targetItems.keySet());
		paths.addAll(installedItems.keySet());
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null)
			for (var entry : installed.ownershipLedger.entries) if (entry != null) paths.add(LogicalPath.normalize(entry.logicalPath));
		paths.addAll(pending.gamePaths());
		return paths;
	}

	static void putFileState(ClientStorage storage, Map<FileKey, FileState> files, Root root, Path normalizedRoot, Path path, FileCache cache, Map<String, FileState> advertised)
			throws IOException {
		String relative = LogicalPath.normalize(normalizedRoot.toAbsolutePath().normalize().relativize(path.toAbsolutePath().normalize()).toString());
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
		String hash = expected != null && expected.regularFile() ? FileIntegrity.observedHash(path, expected.size(), expected.sha1(), cache, snapshot) : cache.getOrComputeHash(path, snapshot);
		files.put(key, new FileState(hash, size, true));
	}

	static Set<FileKey> drift(Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems, Map<FileKey, FileState> files) {
		Set<FileKey> drift = new TreeSet<>(FileKey.ORDER);
		for (var entry : installedItems.entrySet()) {
			FileState observed = files.get(new FileKey(Root.PROJECTION, entry.getKey()));
			boolean matches = observed != null && observed.regularFile() && (entry.getValue().editable || observed.size() == entry.getValue().size && entry.getValue().sha1.equalsIgnoreCase(observed.sha1()));
			if (!matches) drift.add(new FileKey(Root.PROJECTION, entry.getKey()));
		}
		return drift;
	}

	private static boolean resetDriftedServerFile(ClientStorage storage, FileCache cache, PendingUpdateView pending, ModpackJsons.ModpackContentFields activeTarget,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems, ModpackJsons.ModpackContentFields.ModpackContentItem item, FileState live, boolean[] snapshotted)
			throws IOException {
		if (targetItems.isEmpty()) return false;
		String relative = LogicalPath.normalize(item.file);
		var targetItem = targetItems.get(relative);
		if (targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1) || ModpackPathPolicy.isActiveCanonicalMod(relative)) return false;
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
		if (!FileIntegrity.matchesNamed(driftObject, size, live.sha1(), cache))
			VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(livePath, driftObject, size, live.sha1(), VerifiedFileTransfer.How.COPY,
					VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).cache(cache));
		VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(object, livePath, item.size, item.sha1, VerifiedFileTransfer.How.COPY,
				VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).cache(cache));
		return true;
	}

	private static Set<InstanceTree.Key> reconcileExtraKeys(ModpackJsons.ModpackContentFields activeTarget) {
		Set<InstanceTree.Key> extra = new TreeSet<>(InstanceTree.Key.ORDER);
		if (activeTarget.list == null) return extra;
		for (var item : activeTarget.list) {
			if (item == null || item.file == null) continue;
			String rel = LogicalPath.normalize(item.file);
			if (item.editable || !ModpackPathPolicy.isActiveCanonicalMod(rel)) extra.add(new InstanceTree.Key(Root.GAME_DIR, "", rel));
		}
		return extra;
	}

	private static void snapshotBeforeReconcile(ClientStorage storage, ModpackJsons.ModpackContentFields activeTarget, boolean[] snapshotted) throws IOException {
		if (snapshotted[0]) return;
		snapshotted[0] = true;
		StateHistory.snapshotIfDirty(storage, reconcileExtraKeys(activeTarget), ClientStateJournal.Kind.LIVE, activeTarget.modpackId, "before-reconcile");
	}

	private static Map<FileKey, FileKey> sameFiles(ClientStorage storage, Map<FileKey, FileState> files, String modpackId) throws IOException {
		Map<FileKey, List<FileKey>> candidates = new HashMap<>();
		for (FileKey key : files.keySet().stream().sorted(FileKey.ORDER).toList())
			candidates.computeIfAbsent(new FileKey(key.root(), PathFold.key(key.relativePath())), ignored -> new ArrayList<>()).add(key);
		Map<FileKey, FileKey> sameFiles = new HashMap<>();
		for (List<FileKey> spellings : candidates.values()) for (int index = 1; index < spellings.size(); index++) {
			FileKey spelling = spellings.get(index);
			for (FileKey first : spellings.subList(0, index)) {
				if (sameFiles.containsKey(first)) continue;
				if (PathFold.sameFile(storage.root(first.root(), modpackId), first.relativePath(), spelling.relativePath())) {
					sameFiles.put(spelling, first);
					break;
				}
			}
		}
		return sameFiles;
	}

	private record ActiveModInspection(Set<String> forceCopyServices, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.PackRoot> packRoots) {}

	private record ActiveModEntry(ModpackJsons.ModpackContentFields.ModpackContentItem item, String relative, Path source, JarFacts cached) {}

	private static ActiveModInspection inspectActiveMods(ClientStorage storage, Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ObjectCensus objects, ModpackLoaderService loader) throws InterruptedIOException {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		Set<String> requiredServices = loader.forceCopyServices();
		boolean checkServices = requiredServices != null && !requiredServices.isEmpty();
		boolean collectPackRoots = loader.discoversNestedConflicts();
		List<ActiveModEntry> entries = new ArrayList<>();
		for (var item : targetItems.values().stream().filter(value -> ModpackPathPolicy.isActiveCanonicalMod(LogicalPath.normalize(value.file)))
				.sorted(Comparator.comparing(value -> value.file)).toList()) {
			String hash = normalize(item.sha1);
			if (!objects.present().contains(hash)) continue;
			Path source = storage.objectFile(item.sha1);
			entries.add(new ActiveModEntry(item, LogicalPath.normalize(item.file), source, modCache.getCachedFactsOrNull(item.sha1, source)));
		}
		List<ActiveModEntry> missed = entries.stream().filter(entry -> entry.cached() == null).toList();
		Map<String, JarFacts> inspectedMisses = new HashMap<>();
		if (!missed.isEmpty()) {
			List<JarFacts> inspected = BoundedFanOut.map("AutoModpackModInspect", Math.min(MAX_INSPECT_WORKERS, Runtime.getRuntime().availableProcessors()), missed, entry -> {
				try {
					return modCache.inspect(entry.source(), entry.item().sha1, cache);
				} catch (IOException e) {
					LOGGER.error("Failed to inspect mod metadata for path: {}", entry.source(), e);
					return null;
				}
			});
			for (int i = 0; i < missed.size(); i++) if (inspected.get(i) != null) inspectedMisses.put(missed.get(i).relative(), inspected.get(i));
		}
		Set<String> forceCopyPaths = new TreeSet<>();
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		List<NestedConflicts.PackRoot> packRoots = new ArrayList<>();
		for (ActiveModEntry entry : entries) {
			JarFacts inspection = entry.cached() != null ? entry.cached() : inspectedMisses.get(entry.relative());
			if (inspection == null) continue;
			if (checkServices && inspection.providesAny(requiredServices)) forceCopyPaths.add(entry.relative());
			if (!inspection.hasMetadata()) continue;
			mods.add(new UpdatePlan.ModInfo(entry.relative(), entry.item().sha1, entry.item().size, inspection.version(), inspection.ids(), inspection.deps()));
			if (collectPackRoots && !ModpackPathPolicy.isSelfMod(inspection.ids())) packRoots.add(new NestedConflicts.PackRoot(entry.relative(), inspection));
		}
		return new ActiveModInspection(Set.copyOf(forceCopyPaths), mods, packRoots);
	}

	private static List<UpdatePlanner.NestedCandidate> inspectNestedCopies(ClientStorage storage, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.PackRoot> packRoots,
			List<NestedConflicts.StandardRoot> standardRoots, List<UpdatePlan.NestedCopy> previousCopies, Set<String> forceCopyPaths, ModpackLoaderService loader) throws IOException {
		FileCache cache = storage.identity().files;
		if (!loader.discoversNestedConflicts()) return List.of();
		Set<String> packRootIds = new HashSet<>();
		for (UpdatePlan.ModInfo mod : targetMods) if (!ModpackPathPolicy.isSelfMod(mod.ids())) packRootIds.addAll(mod.ids());
		List<GeneratedBundle.Item> items = new ArrayList<>();
		Set<NestedConflicts.Collider> colliders = new LinkedHashSet<>();
		Set<String> previouslyCopiedPaths = previousCopies.stream().map(UpdatePlan.NestedCopy::relativePath).collect(Collectors.toSet());
		for (NestedConflicts.Candidate candidate : NestedConflicts.detect(packRoots, standardRoots, packRootIds, previouslyCopiedPaths, forceCopyPaths)) {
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
			if (!FileIntegrity.matchesNamed(storeFile, size, hash, cache))
				VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(staging, storeFile, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).cache(cache));
		} finally {
			Files.deleteIfExists(staging);
		}
		String relativePath = ModpackPathPolicy.generatedBundlePath();
		Path liveBundle = storage.gameDirectory().resolve(relativePath);
		if (Files.exists(liveBundle, LinkOption.NOFOLLOW_LINKS) && !isGeneratedBundle(liveBundle, relativePath, hash, previousCopies, cache)) {
			LOGGER.warn("A foreign file occupies the reserved generated-bundle path {}; this plan installs no generated dependency copies", relativePath);
			return List.of();
		}
		return List.of(new UpdatePlanner.NestedCandidate(new UpdatePlan.NestedCopy(relativePath, hash, size), colliders));
	}

	private static boolean isGeneratedBundle(Path liveBundle, String relativePath, String bundleHash, List<UpdatePlan.NestedCopy> previousCopies, FileCache cache) throws IOException {
		if (!Files.isRegularFile(liveBundle, LinkOption.NOFOLLOW_LINKS)) return false;
		String observed = cache.getOrComputeHash(liveBundle);
		if (observed.equalsIgnoreCase(bundleHash)) return true;
		for (UpdatePlan.NestedCopy previous : previousCopies)
			if (previous.relativePath().equalsIgnoreCase(relativePath) && previous.sha1().equalsIgnoreCase(observed)) return true;
		return false;
	}

	static String normalize(String hash) {
		return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
	}
}
