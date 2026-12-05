package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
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
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.FileInspection;
import pl.skidam.automodpack_core.loader.GeneratedBundle;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.JarUtils;
import pl.skidam.automodpack_core.utils.PathFold;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * One observation of the committed client generation against a target manifest: the projection and game-directory
 * path inventory, the object census, the mod census, drift, unknown names, and the pending journal's staged state.
 * The read is stat-first and repeats no observation per operation. {@link #reconcile} is the one editable-state
 * mutation, and {@link #afterAcquisition} fills the target-jar half once acquisition made its bytes available.
 *
 * <p>
 * The projection marker is read here and nowhere else in this pass, only through
 * {@link ProjectionMarker#inspect(ClientStorage)}.
 */
public final class ClientGenerationDiff {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationDiff.class);
	// Receipt, 482 ATM10 jars inspected with a warm file cache: Linux 12 cpus 1 worker 880-1080 ms, 2 workers 460-480 ms,
	// 4 workers 280-320 ms, 8 workers 270-280 ms, 12 workers ~330 ms; Windows 11 NTFS 6 cpus 1 worker 2.2-3.5 s, 4 workers
	// 0.66-0.69 s, 8 workers 0.65-0.73 s. Past eight only contention grows.
	private static final int MAX_INSPECT_WORKERS = 8;

	private ClientGenerationDiff() {}

	public enum Scope {
		VERDICT, JOIN, PLAN, REMOVAL, OBJECTS
	}

	public enum Mode {
		INCREMENTAL, FULL
	}

	public enum Doubt {
		NO_ACTIVE_STATE,
		NO_PROJECTION,
		MARKER_ABSENT,
		MARKER_CONVERGING,
		MARKER_UNREADABLE,
		MARKER_UNAVAILABLE,
		MARKER_DIGEST_MISMATCH,
		PENDING_JOURNAL,
		JOURNAL_UNUSABLE,
		REPAIR_PENDING,
		DETACHED,
		PROJECTION_ROOT_UNSAFE,
		UNSEALED_PROJECTION,
		CORRUPT_OBJECT,
		GENERATED_INDEX_LOST
	}

	public enum Verdict {
		CURRENT, UPDATE, NO_ACTIVE_STATE
	}

	public record Request(SelectedModpackTarget target, ClientConfigJsons.ClientConfigFieldsV3 currentConfig, Scope scope) {
		public Request {
			Objects.requireNonNull(scope, "scope");
			if (scope != Scope.REMOVAL) Objects.requireNonNull(target, "target");
			currentConfig = currentConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(currentConfig);
		}
	}

	public record PathSets(Set<FileKey> changed, Set<FileKey> removed, Set<FileKey> drift, Set<FileKey> unknownNames, Set<FileKey> unownedMods) {
		public PathSets {
			changed = ordered(changed);
			removed = ordered(removed);
			drift = ordered(drift);
			unknownNames = ordered(unknownNames);
			unownedMods = ordered(unownedMods);
		}

		private static Set<FileKey> ordered(Set<FileKey> keys) {
			Set<FileKey> ordered = new TreeSet<>(FileKey.ORDER);
			if (keys != null) ordered.addAll(keys);
			return Collections.unmodifiableSet(ordered);
		}
	}

	public record ObjectCensus(Set<String> targetHashes, Set<String> present, Set<String> corrupt, Set<String> missing, Set<String> newHashes, Map<String, List<Path>> sources,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items, List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems) {
		public static final ObjectCensus EMPTY = new ObjectCensus(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of(), List.of());

		public ObjectCensus {
			targetHashes = canonical(targetHashes);
			present = canonical(present);
			corrupt = canonical(corrupt);
			missing = canonical(missing);
			newHashes = canonical(newHashes);
			Map<String, List<Path>> normalizedSources = new LinkedHashMap<>();
			if (sources != null) for (Map.Entry<String, List<Path>> entry : sources.entrySet()) normalizedSources.put(normalize(entry.getKey()), List.copyOf(entry.getValue()));
			sources = Collections.unmodifiableMap(normalizedSources);
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> normalizedItems = new LinkedHashMap<>();
			if (items != null)
				for (Map.Entry<String, ModpackJsons.ModpackContentFields.ModpackContentItem> entry : items.entrySet())
					normalizedItems.put(normalize(entry.getKey()), entry.getValue());
			items = Collections.unmodifiableMap(normalizedItems);
			fetchItems = List.copyOf(fetchItems == null ? List.of() : fetchItems);
		}

		private static Set<String> canonical(Collection<String> values) {
			Set<String> normalized = new TreeSet<>();
			if (values != null) for (String value : values) if (value != null) normalized.add(normalize(value));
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
			return new ObjectCensus(targetHashes, present, corrupt, missing, newHashes, sources, items, fetchItems);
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

	public record SilentRepair(FileKey key, FileState observed, String packHash, long packSize) {}

	public record Result(Mode mode, List<Doubt> doubts, Verdict verdict, ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields committed,
			ModpackJsons.ModpackContentFields stagedTarget, ModpackJsons.ModpackContentFields installed, ClientStorageJsons.ClientGenerationStateFields active,
			ClientConfigJsons.ClientConfigFieldsV3 expectedConfig, ClientConfigJsons.ClientConfigFieldsV3 logicalConfig, ClientConfigJsons.ClientConfigFieldsV3 plannedConfig,
			PendingUpdateView pending, Map<FileKey, FileState> files, Map<FileKey, FileKey> sameFiles, PathSets paths, ObjectCensus objects, ModCensus mods,
			ClientOverlaySnapshot overlay, ClientOverlaySnapshot installedOverlay, GeneratedCopyState previousCopies, UpdatePlanner.SelectionContext selection, Baseline baseline,
			List<SilentRepair> repairs,
			boolean identityChanged, boolean configChanged, boolean projectionChanged) {

		public Result {
			doubts = List.copyOf(doubts == null ? List.of() : doubts);
			files = Collections.unmodifiableMap(new LinkedHashMap<>(files == null ? Map.of() : files));
			sameFiles = Map.copyOf(sameFiles == null ? Map.of() : sameFiles);
			paths = paths == null ? new PathSets(Set.of(), Set.of(), Set.of(), Set.of(), Set.of()) : paths;
			objects = objects == null ? ObjectCensus.EMPTY : objects;
			mods = mods == null ? ModCensus.EMPTY : mods;
			baseline = baseline == null ? Baseline.EMPTY : baseline;
			repairs = List.copyOf(repairs == null ? List.of() : repairs);
			expectedConfig = expectedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(expectedConfig);
			logicalConfig = logicalConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);
			plannedConfig = plannedConfig == null ? new ClientConfigJsons.ClientConfigFieldsV3() : new ClientConfigJsons.ClientConfigFieldsV3(plannedConfig);
		}

		/** Assembles the pure planner input from this one observation; the caller adds switch consequences and file-slot checks. */
		public UpdatePlanner.Input plannerInput(ClientConfigJsons.ClientConfigFieldsV3 planned, ExistingMods existingMods) {
			return new UpdatePlanner.Input(installed, target, files, mods.forceCopyServices(), mods.targetMods(), mods.standardMods(),
					previousCopies == null ? List.of() : previousCopies.nestedCopies(), mods.nestedCandidates(), selection, planned, existingMods, pending.owed(), sameFiles);
		}

		/** Assembles the removal planner input; the baseline was observed before reconcile, as removal requires. */
		public UpdatePlanner.RemovalInput removalInput(ClientConfigJsons.ClientConfigFieldsV3 planned) {
			return new UpdatePlanner.RemovalInput(installed, baseline.priorGameDir(), files, baseline.availableObjectHashes(), planned, pending.owed(), sameFiles);
		}

		/** Safe read-only candidates for one manifest item without exposing the storage layout. */
		public List<Path> sourceCandidates(ClientStorage storage, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
			String hash = normalize(item.sha1);
			List<Path> candidates = new ArrayList<>();
			String relative = LogicalPath.normalize(item.file);
			candidates.add(storage.activePath(relative));
			candidates.add(storage.objectFile(hash));
			UpdateTransaction pendingTransaction = pending == null ? null : pending.pending();
			if (pendingTransaction != null && pendingTransaction.plan().projectedFinalState() != null) {
				for (UpdatePlan.ProjectedFile projected : pendingTransaction.plan().projectedFinalState()) {
					if (projected == null || projected.root() != Root.PROJECTION || !projected.present()) continue;
					if (!relative.equals(LogicalPath.normalize(projected.relativePath())) || !HashUtils.isSha1(projected.expectedHash())) continue;
					candidates.add(storage.objectFile(projected.expectedHash()));
				}
			}
			return List.copyOf(candidates);
		}
	}

	public static Result read(ClientStorage storage, Request request, FileCache cache, ModFileCache modCache, ModpackLoaderService loader) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(request, "request");
		Objects.requireNonNull(cache, "cache");
		if (request.scope() == Scope.PLAN) Objects.requireNonNull(modCache, "modCache");

		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		boolean transactionPresent = Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS);
		PendingUpdateView pending = PendingUpdateView.observe(storage);
		boolean journalUnusable = transactionPresent && pending.journal() == null;
		ProjectionMarker.Inspection marker = ProjectionMarker.inspect(storage);
		boolean repairPending = Files.exists(storage.repairJournalFile(), LinkOption.NOFOLLOW_LINKS);

		ModpackJsons.ModpackContentFields committed = null;
		if (active != null) {
			try {
				committed = new ClientGenerationStore(storage).readActiveTarget(active).map(SelectedModpackTarget::flatTarget).orElse(null);
			} catch (IOException | RuntimeException unavailable) {
				if (request.scope() == Scope.PLAN || request.scope() == Scope.REMOVAL) throw unavailable;
				LOGGER.info("The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			}
		}
		ModpackJsons.ModpackContentFields target = request.target() == null ? null : request.target().flatTarget();
		ModpackJsons.ModpackContentFields staged = pending.stagedTarget();
		ModpackJsons.ModpackContentFields installed = pending.installed(committed);
		ClientConfigJsons.ClientConfigFieldsV3 expectedConfig = TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseGet(ClientConfigJsons.ClientConfigFieldsV3::new);
		ClientConfigJsons.ClientConfigFieldsV3 logicalConfig = pending.logicalConfig(request.currentConfig(), expectedConfig);
		ClientConfigJsons.ClientConfigFieldsV3 plannedConfig = new ClientConfigJsons.ClientConfigFieldsV3(logicalConfig);

		List<Doubt> doubts = doubts(storage, active, committed, marker, pending, journalUnusable, repairPending);
		boolean generatedIndexLost = request.scope() == Scope.PLAN && installed != null && generatedIndexLost(storage, installed);
		if (generatedIndexLost) {
			List<Doubt> withLostIndex = new ArrayList<>(doubts);
			withLostIndex.add(Doubt.GENERATED_INDEX_LOST);
			doubts = List.copyOf(withLostIndex);
		}
		Mode mode = doubts.isEmpty() ? Mode.INCREMENTAL : Mode.FULL;

		Map<FileKey, FileState> files = new LinkedHashMap<>();
		boolean skipProjection = request.scope() == Scope.OBJECTS || (request.scope() == Scope.VERDICT || request.scope() == Scope.JOIN)
				&& (active == null || !Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)
						|| target != null && !target.contentToken.isBlank() && !target.contentToken.equals(active.contentToken));
		Map<String, FileState> projection = skipProjection ? Map.of() : readProjection(storage, active, installed, pending, cache);
		boolean unsealed = false;
		boolean pendingProjection = !pending.stagedProjectionFiles().isEmpty();
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = pendingProjection ? Map.of() : publishedItems(installed);
		for (Map.Entry<String, FileState> entry : projection.entrySet()) {
			files.put(new FileKey(Root.PROJECTION, entry.getKey()), entry.getValue());
			if (pendingProjection) continue;
			ModpackJsons.ModpackContentFields.ModpackContentItem item = installedItems.get(entry.getKey());
			if (item != null && item.sha1 != null && entry.getValue().sha1() != null && entry.getValue().size() == item.size && entry.getValue().sha1().equalsIgnoreCase(item.sha1)
					&& !FileIntegrity.matchesObject(storage.activePath(entry.getKey()), storage.objectFile(item.sha1), item.size, item.sha1, cache))
				unsealed = true;
		}
		if (unsealed && !doubts.contains(Doubt.UNSEALED_PROJECTION)) {
			doubts = new ArrayList<>(doubts);
			doubts.add(Doubt.UNSEALED_PROJECTION);
			mode = Mode.FULL;
		}

		ClientOverlaySnapshot overlay = null;
		ClientOverlaySnapshot installedOverlay = null;
		ClientOverlaySnapshot previousOverlay = null;
		List<NestedConflicts.StandardRoot> standardRoots = List.of();
		List<UpdatePlan.ModInfo> standardMods = List.of();
		Map<String, UpdatePlan.FileState> advertised = advertisedLiveFiles(target, installed);
		Set<String> listedMods = null;
		if (request.scope() == Scope.PLAN || request.scope() == Scope.REMOVAL) {
			String targetOverlayPack = target == null ? null : target.modpackId;
			if (targetOverlayPack != null && !targetOverlayPack.isBlank()) overlay = storage.overlaySnapshot(targetOverlayPack, cache);
			String installedOverlayPack = installed == null ? targetOverlayPack : installed.modpackId;
			installedOverlay = overlay;
			if (installedOverlayPack != null && !installedOverlayPack.isBlank() && !installedOverlayPack.equals(targetOverlayPack))
				installedOverlay = storage.overlaySnapshot(installedOverlayPack, cache);
			if (overlay != null) for (Map.Entry<String, FileState> entry : overlay.files().entrySet()) files.put(new FileKey(Root.OVERLAY, entry.getKey()), entry.getValue());
			List<Path> modChildren = List.of();
			if (Files.isDirectory(storage.modsDirectory(), LinkOption.NOFOLLOW_LINKS)) {
				try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
					modChildren = stream.toList();
				}
				for (Path path : modChildren) putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), path, cache, advertised);
			}
			listedMods = new HashSet<>();
			for (Path path : modChildren) listedMods.add(PathFold.key("mods/" + path.getFileName()));
			if (request.scope() == Scope.PLAN) {
				standardRoots = standardRoots(storage, cache, modCache, modChildren);
				standardMods = standardMods(standardRoots);
			}
		}

		Set<String> gamePaths = gamePaths(target, installed, pending, projection);
		for (String gamePath : gamePaths) {
			if (listedMods != null && isDirectModsChild(gamePath) && !listedMods.contains(PathFold.key(gamePath))) continue;
			putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(gamePath), cache, advertised);
		}
		if (installed != null && installed.ownershipLedger != null) {
			OwnershipLedger ledger = OwnershipLedger.fromFields(installed.ownershipLedger);
			for (String logicalPath : ledger.entries().keySet()) {
				Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
				if (cleanup.isEmpty() || cleanup.get().root() != Root.GAME_DIR || files.containsKey(cleanup.get())) continue;
				putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(cleanup.get().relativePath()), cache, advertised);
			}
		}
		if (target != null && target.ownershipLedger != null) {
			OwnershipLedger ledger = OwnershipLedger.fromFields(target.ownershipLedger);
			for (String logicalPath : ledger.entries().keySet()) {
				Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
				if (cleanup.isEmpty() || cleanup.get().root() != Root.GAME_DIR || files.containsKey(cleanup.get())) continue;
				putFileState(storage, files, Root.GAME_DIR, storage.gameDirectory(), storage.gamePath(cleanup.get().relativePath()), cache, advertised);
			}
		}

		Baseline baseline = Baseline.EMPTY;
		UpdatePlanner.SelectionContext selection = null;
		Set<String> deselected = Set.of();
		if (request.scope() == Scope.PLAN && installed != null && target != null) {
			if (!installed.modpackId.equals(target.modpackId)) previousOverlay = storage.overlaySnapshot(installed.modpackId, cache);
			deselected = deselectedPaths(installed, request.target());
			boolean switches = !installed.modpackId.equals(target.modpackId);
			if (switches || !deselected.isEmpty()) {
				Set<String> leavingKeys = deselected.stream().map(PathFold::key).collect(Collectors.toSet());
				baseline = readBaseline(storage, path -> switches || leavingKeys.contains(PathFold.key(path)));
			}
		}
		if (request.scope() == Scope.REMOVAL && installed != null) baseline = readBaseline(storage, path -> true);

		PathSets paths = request.scope() == Scope.OBJECTS ? new PathSets(Set.of(), Set.of(), Set.of(), Set.of(), Set.of()) : pathSets(target, installed, overlay, files, projection);
		ObjectCensus objects = request.scope() == Scope.PLAN || request.scope() == Scope.REMOVAL || request.scope() == Scope.OBJECTS
				? census(storage, target, installed, baseline, paths, pending, cache)
				: ObjectCensus.EMPTY;
		if (request.scope() == Scope.PLAN && !objects.corrupt().isEmpty()) {
			List<Doubt> withCorruption = new ArrayList<>(doubts);
			withCorruption.add(Doubt.CORRUPT_OBJECT);
			doubts = List.copyOf(withCorruption);
			mode = Mode.FULL;
		}

		ModCensus mods = new ModCensus(Set.of(), List.of(), standardRoots, standardMods, List.of());
		GeneratedCopyState previousCopies = request.scope() == Scope.PLAN ? previousCopies(storage, installed, pending) : null;
		if ((request.scope() == Scope.PLAN || request.scope() == Scope.REMOVAL) && !baseline.priorGameDir().isEmpty()) {
			Set<String> available = new TreeSet<>();
			for (InstanceTree.TrackedFile file : baseline.priorGameDir().values()) if (objects.present().contains(normalize(file.sha1()))) available.add(normalize(file.sha1()));
			baseline = new Baseline(baseline.priorGameDir(), available);
		}
		if (request.scope() == Scope.PLAN && installed != null && target != null) {
			Map<String, FileState> previousEditableOverlays = previousOverlay != null ? previousOverlay.files() : overlay == null ? Map.of() : overlay.files();
			selection = new UpdatePlanner.SelectionContext(installed.modpackId, installed, previousEditableOverlays, baseline.priorGameDir(), baseline.availableObjectHashes(), deselected);
		}

		boolean identityChanged = installed == null || target == null || !packIdentity(installed).equals(packIdentity(target));
		boolean configChanged = !plannedConfig.equals(logicalConfig);
		Verdict verdict = doubts.contains(Doubt.NO_PROJECTION) && (request.scope() == Scope.VERDICT || request.scope() == Scope.JOIN)
				? Verdict.UPDATE
				: verdict(request.scope(), active, target, files, projection);
		boolean projectionChanged = verdict == Verdict.UPDATE && tokenMatches(installed, target);
		if (verdict == Verdict.CURRENT) projectionChanged = false;

		Result result = new Result(mode, doubts, verdict, target, committed, staged, installed, active, expectedConfig, logicalConfig, plannedConfig, pending, files, Map.of(), paths,
				objects, mods, overlay, installedOverlay, previousCopies, selection, baseline, List.of(), identityChanged, configChanged, projectionChanged);
		return result;
	}

	public static Result reconcile(ClientStorage storage, Result observed, FileCache cache) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		Objects.requireNonNull(cache, "cache");
		Result result = observed;
		ModpackJsons.ModpackContentFields installed = result.installed();
		if (installed == null || installed.list == null) return result;

		Map<FileKey, FileState> files = new LinkedHashMap<>(result.files());
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = new HashMap<>();
		boolean samePackTarget = result.target() != null && result.target().modpackId.equals(installed.modpackId);
		if (samePackTarget && result.target().list != null) result.target().list.forEach(item -> targetItems.put(LogicalPath.normalize(item.file), item));
		Set<String> initialDeletedPaths = Set.copyOf(storage.readOverlayState(installed.modpackId).deletedPaths);
		Set<String> deletedPaths = new TreeSet<>(UpdatePlanner.retainedTombstones(initialDeletedPaths, installed));
		boolean[] snapshotted = {false};
		boolean mutated = false;
		List<SilentRepair> repairs = new ArrayList<>();
		Map<String, FileState> overlayFiles = result.installedOverlay() == null ? null : new LinkedHashMap<>(result.installedOverlay().files());

		for (var item : installed.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			String relative = LogicalPath.normalize(item.file);
			FileKey liveKey = new FileKey(Root.GAME_DIR, relative);
			FileState live = files.get(liveKey);
			if (!item.editable) {
				SilentRepair repair = resetDriftedServerFile(storage, cache, result.pending(), installed, targetItems, item, live, snapshotted);
				if (repair != null) {
					files.put(liveKey, new FileState(item.sha1, item.size, true));
					repairs.add(repair);
					mutated = true;
				}
				continue;
			}
			Path livePath = storage.gamePath(relative);
			Path overlay = storage.overlayFile(installed.modpackId, item.file);
			var targetItem = samePackTarget ? targetItems.get(relative) : null;
			if (live == null || !live.regularFile()) {
				if (result.pending().matchesPendingGameState(relative, new FileState(null, -1, false))) continue;
				if (targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
					if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
						snapshotBeforeReconcile(storage, installed, snapshotted);
						Files.deleteIfExists(overlay);
						if (overlayFiles != null) overlayFiles.remove(relative);
					}
					deletedPaths.remove(relative);
					mutated = mutated || overlayFiles != null;
					continue;
				}
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(storage, installed, snapshotted);
					Files.deleteIfExists(overlay);
					mutated = true;
				}
				if (overlayFiles != null) overlayFiles.put(relative, new FileState(null, -1, false));
				deletedPaths.add(relative);
				mutated = true;
				continue;
			}
			FileState state = new FileState(live.sha1(), live.size(), true);
			if (result.pending().matchesPendingGameState(relative, state)) continue;
			if (item.sha1.equalsIgnoreCase(state.sha1()) && item.size == state.size()) {
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(storage, installed, snapshotted);
					Files.deleteIfExists(overlay);
					mutated = true;
				}
				if (overlayFiles != null) overlayFiles.remove(relative);
				deletedPaths.remove(relative);
				continue;
			}
			if (targetItem != null && !targetItem.sha1.equalsIgnoreCase(item.sha1)) {
				if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)) {
					snapshotBeforeReconcile(storage, installed, snapshotted);
					Files.deleteIfExists(overlay);
					mutated = true;
				}
				if (overlayFiles != null) overlayFiles.remove(relative);
				deletedPaths.remove(relative);
				continue;
			}
			if (!HashUtils.isSha1(state.sha1()) || state.size() < 0) continue;
			snapshotBeforeReconcile(storage, installed, snapshotted);
			Path object = storage.objectFile(state.sha1());
			if (!FileIntegrity.matchesNamed(object, state.size(), state.sha1(), cache))
				VerifiedFileTransfer.copyAtomicImmutable(livePath, object, state.size(), state.sha1(), cache);
			VerifiedFileTransfer.copyAtomic(object, overlay, state.size(), state.sha1(), cache);
			if (overlayFiles != null) overlayFiles.put(relative, state);
			deletedPaths.remove(relative);
			mutated = true;
		}

		if (!deletedPaths.equals(initialDeletedPaths)) {
			snapshotBeforeReconcile(storage, installed, snapshotted);
			storage.writeOverlayState(installed.modpackId, deletedPaths);
			mutated = true;
		}
		ClientOverlaySnapshot patchedOverlay = result.installedOverlay();
		if (mutated && overlayFiles != null) {
			for (String removed : initialDeletedPaths) if (!deletedPaths.contains(removed) && !overlayFiles.containsKey(removed)) overlayFiles.remove(removed);
			for (String deleted : deletedPaths) overlayFiles.put(deleted, new FileState(null, -1, false));
			patchedOverlay = ClientOverlaySnapshot.of(overlayFiles);
		}
		if (!repairs.isEmpty()) {
			Set<InstanceTree.Key> extra = reconcileExtraKeys(installed);
			StateHistory.snapshotIfDirty(storage, extra, ClientStateJournal.Kind.SYNC_BACK, installed.modpackId, "put-back-" + repairs.size());
		}
		boolean sameOverlay = result.target() == null || installed != null && result.target().modpackId.equals(installed.modpackId);
		ClientOverlaySnapshot plannedOverlay = sameOverlay ? patchedOverlay : result.overlay();
		if (sameOverlay && patchedOverlay != null) {
			files.keySet().removeIf(key -> key.root() == Root.OVERLAY);
			for (Map.Entry<String, FileState> entry : patchedOverlay.files().entrySet()) files.put(new FileKey(Root.OVERLAY, entry.getKey()), entry.getValue());
		}
		UpdatePlanner.SelectionContext selection = result.selection();
		if (selection != null && patchedOverlay != null)
			selection = new UpdatePlanner.SelectionContext(selection.previousModpackId(), selection.previousManifest(), patchedOverlay.files(), selection.priorGameDir(),
					selection.availableBaselineObjects(), selection.deselectedPaths());
		Map<FileKey, FileKey> sameFiles = sameFiles(storage, files, result.target() == null ? installed.modpackId : result.target().modpackId);
		return new Result(result.mode(), result.doubts(), result.verdict(), result.target(), result.committed(), result.stagedTarget(), result.installed(), result.active(),
				result.expectedConfig(), result.logicalConfig(), result.plannedConfig(), result.pending(), files, sameFiles, result.paths(), result.objects(), result.mods(),
				plannedOverlay, patchedOverlay, result.previousCopies(), selection, result.baseline(), repairs, result.identityChanged(), result.configChanged(), result.projectionChanged());
	}

	public static Result afterAcquisition(ClientStorage storage, Result observed, FileCache cache, ModFileCache modCache, ModpackLoaderService loader) throws IOException {
		Objects.requireNonNull(storage, "storage");
		Objects.requireNonNull(observed, "observed");
		Objects.requireNonNull(cache, "cache");
		Objects.requireNonNull(modCache, "modCache");
		Objects.requireNonNull(loader, "loader");
		Result result = observed;
		if (result.target() == null) return result;

		Set<String> unresolved = result.objects().unresolved();
		Set<String> verified = new TreeSet<>();
		for (String hash : unresolved) {
			ModpackJsons.ModpackContentFields.ModpackContentItem item = result.objects().items().get(normalize(hash));
			if (item == null || !FileIntegrity.matchesNamed(storage.objectFile(hash), item.size, hash, cache)) continue;
			verified.add(hash);
		}
		if (verified.size() != unresolved.size())
			throw new IOException("Verified selected-target objects are still missing after acquisition: " + (unresolved.size() - verified.size()));
		ObjectCensus objects = result.objects().verified(verified);

		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = result.target().list == null
				? Map.of()
				: result.target().list.stream()
						.collect(Collectors.toMap(item -> LogicalPath.normalize(item.file), item -> item, (first, second) -> first, LinkedHashMap::new));
		ActiveModInspection activeMods = inspectActiveMods(storage, result.target(), targetItems, objects, cache, modCache, loader);
		List<UpdatePlanner.NestedCandidate> nestedCandidates = inspectNestedCopies(storage, cache, activeMods.targetMods(), activeMods.packRoots(), result.mods().standardRoots(),
				result.previousCopies() == null ? List.of() : result.previousCopies().nestedCopies(), activeMods.forceCopyServices(), loader);
		ModCensus mods = new ModCensus(activeMods.forceCopyServices(), activeMods.targetMods(), result.mods().standardRoots(), result.mods().standardMods(), nestedCandidates);
		return new Result(result.mode(), result.doubts(), result.verdict(), result.target(), result.committed(), result.stagedTarget(), result.installed(), result.active(),
				result.expectedConfig(), result.logicalConfig(), result.plannedConfig(), result.pending(), result.files(), result.sameFiles(), result.paths(), objects, mods,
				result.overlay(), result.installedOverlay(), result.previousCopies(), result.selection(), result.baseline(), result.repairs(), result.identityChanged(),
				result.configChanged(), result.projectionChanged());
	}

	/** The player's own jars directly in the mods folder, with the ids pinning and conflicts are judged by. */
	public static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, FileCache cache, ModFileCache modCache) throws IOException {
		if (!Files.isDirectory(storage.modsDirectory())) return List.of();
		try (Stream<Path> stream = Files.list(storage.modsDirectory())) {
			return standardRoots(storage, cache, modCache, stream.toList());
		}
	}

	/** The same roots over a listing the caller already took, so one planning pass lists the mods folder once. */
	private static List<NestedConflicts.StandardRoot> standardRoots(ClientStorage storage, FileCache cache, ModFileCache modCache, List<Path> children) {
		List<NestedConflicts.StandardRoot> roots = new ArrayList<>();
		for (Path path : children.stream().filter(Files::isRegularFile).sorted().toList()) {
			FileInspection.Mod mod = modCache.getModOrNull(path, cache);
			if (mod == null) continue;
			String relativePath = LogicalPath.normalize(storage.gameDirectory().relativize(path.toAbsolutePath().normalize()).toString());
			if (ModpackPathPolicy.isGeneratedBundlePath(relativePath)) continue;
			if (ModpackPathPolicy.isSelfMod(mod.IDs())) continue;
			roots.add(new NestedConflicts.StandardRoot(relativePath, mod));
		}
		return roots;
	}

	private static List<Doubt> doubts(ClientStorage storage, ClientStorageJsons.ClientGenerationStateFields active, ModpackJsons.ModpackContentFields committed,
			ProjectionMarker.Inspection marker, PendingUpdateView pending, boolean journalUnusable, boolean repairPending) {
		List<Doubt> doubts = new ArrayList<>();
		if (active == null) doubts.add(Doubt.NO_ACTIVE_STATE);
		Path activeDirectory = storage.activeDirectory();
		boolean projectionPresent = Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS);
		if (!projectionPresent) doubts.add(Doubt.NO_PROJECTION);
		else if (FileTrees.isRedirectingLink(activeDirectory)) doubts.add(Doubt.PROJECTION_ROOT_UNSAFE);
		switch (marker.standing()) {
			case SETTLED -> {
				if (marker.state() == null || marker.state().treeDigest() == null) doubts.add(Doubt.MARKER_ABSENT);
				else if (committed != null && !marker.state().treeDigest().equals(ProjectionMarker.digest(committedRows(committed)))) doubts.add(Doubt.MARKER_DIGEST_MISMATCH);
			}
			case CONVERGING -> doubts.add(Doubt.MARKER_CONVERGING);
			case UNREADABLE -> doubts.add(Doubt.MARKER_UNREADABLE);
			case UNAVAILABLE -> doubts.add(Doubt.MARKER_UNAVAILABLE);
		}
		if (pending.pending() != null) doubts.add(Doubt.PENDING_JOURNAL);
		if (journalUnusable) doubts.add(Doubt.JOURNAL_UNUSABLE);
		if (repairPending) doubts.add(Doubt.REPAIR_PENDING);
		if (active != null && active.detached) doubts.add(Doubt.DETACHED);
		return doubts;
	}

	private static boolean generatedIndexLost(ClientStorage storage, ModpackJsons.ModpackContentFields installed) {
		List<ClientStorageJsons.ClientGeneratedCopyFields> raw = storage.stateFiles().readRuntimeLenient().generatedCopies;
		if (raw == null || raw.isEmpty() || raw.stream().noneMatch(fields -> fields != null && installed.modpackId.equals(fields.modpackId))) return false;
		try {
			return GeneratedCopyState.loadAll(storage).stream().noneMatch(state -> state.modpackId().equals(installed.modpackId));
		} catch (IOException unreadable) {
			return true;
		}
	}

	private static List<ProjectionMarker.Row> committedRows(ModpackJsons.ModpackContentFields committed) {
		if (committed == null || committed.list == null) return List.of();
		List<ProjectionMarker.Row> rows = new ArrayList<>();
		for (var item : committed.list) {
			if (item == null || item.file == null || !HashUtils.isSha1(item.sha1) || item.size < 0) continue;
			rows.add(new ProjectionMarker.Row(item.file, item.sha1, item.size));
		}
		return rows;
	}

	private static Map<String, FileState> readProjection(ClientStorage storage, ClientStorageJsons.ClientGenerationStateFields active, ModpackJsons.ModpackContentFields installed,
			PendingUpdateView pending, FileCache cache) throws IOException {
		Map<String, FileState> staged = pending.stagedProjectionFiles();
		if (!staged.isEmpty()) return staged;
		Map<String, FileState> files = new LinkedHashMap<>();
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(activeDirectory)) return files;
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> published = publishedItems(installed);
		FileCache.walkRegularFiles(activeDirectory, (path, snapshot) -> {
			String relative = LogicalPath.normalize(activeDirectory.relativize(path).toString());
			var item = published.get(relative);
			// Finder, Explorer and NFS litter is no drift: the convergence clears it best effort, and it never makes an update.
			if (item == null && ProjectionJunk.isJunk(relative)) return;
			long size = snapshot.size();
			if (item != null && item.sha1 != null && item.size == size && FileIntegrity.matchesObject(path, snapshot, storage.objectFile(item.sha1), item.size, item.sha1, cache)) {
				files.put(relative, new FileState(HashUtils.normalizeSha1(item.sha1), size, true));
				return;
			}
			files.put(relative, new FileState(cache.getOrComputeHash(path, snapshot), size, true));
		});
		return files;
	}

	private static Verdict verdict(Scope scope, ClientStorageJsons.ClientGenerationStateFields active, ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		if (scope != Scope.VERDICT && scope != Scope.JOIN) return Verdict.CURRENT;
		if (active == null) return Verdict.NO_ACTIVE_STATE;
		if (target == null || target.list == null) return Verdict.UPDATE;
		if (!target.contentToken.isBlank() && !target.contentToken.equals(active.contentToken)) return Verdict.UPDATE;
		for (var item : target.list) {
			if (item == null || item.file == null || item.sha1 == null) return Verdict.UPDATE;
			FileState observed = files.get(new FileKey(Root.PROJECTION, LogicalPath.normalize(item.file)));
			if (observed == null || !observed.regularFile()) return Verdict.UPDATE;
			if (item.editable) continue;
			if (observed.size() != item.size || !item.sha1.equalsIgnoreCase(observed.sha1())) return Verdict.UPDATE;
		}
		Set<String> targetPaths = target.list.stream().map(item -> LogicalPath.normalize(item.file)).collect(Collectors.toSet());
		for (String relative : projection.keySet()) if (!targetPaths.contains(relative)) return Verdict.UPDATE;
		return Verdict.CURRENT;
	}

	private static boolean tokenMatches(ModpackJsons.ModpackContentFields installed, ModpackJsons.ModpackContentFields target) {
		return installed != null && target != null && installed.modpackId.equals(target.modpackId) && installed.contentToken.equals(target.contentToken);
	}

	private static PackIdentity packIdentity(ModpackJsons.ModpackContentFields manifest) {
		return new PackIdentity(manifest.modpackId, manifest.contentToken, manifest.policySha1, manifest.ownershipLedger == null ? "" : manifest.ownershipLedger.digest);
	}

	private record PackIdentity(String modpackId, String contentToken, String policySha1, String ledgerDigest) {}

	private static Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> publishedItems(ModpackJsons.ModpackContentFields manifest) {
		if (manifest == null || manifest.list == null) return Map.of();
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		for (var item : manifest.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			items.put(LogicalPath.normalize(item.file), item);
		}
		return items;
	}

	private static Map<String, FileState> advertisedLiveFiles(ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed) {
		Map<String, FileState> advertised = new HashMap<>();
		if (installed != null && installed.list != null) for (var item : installed.list) putAdvertisedLive(advertised, item);
		if (target != null && target.list != null) for (var item : target.list) putAdvertisedLive(advertised, item);
		return advertised;
	}

	private static void putAdvertisedLive(Map<String, FileState> advertised, ModpackJsons.ModpackContentFields.ModpackContentItem item) {
		if (item == null || item.file == null || item.sha1 == null) return;
		advertised.put(LogicalPath.normalize(item.file), new FileState(item.sha1, item.size, true));
	}

	private static Set<String> gamePaths(ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed, PendingUpdateView pending, Map<String, FileState> projection)
			throws IOException {
		Set<String> paths = new HashSet<>();
		if (target != null && target.list != null) target.list.forEach(item -> paths.add(LogicalPath.normalize(item.file)));
		if (installed != null && installed.list != null) installed.list.forEach(item -> paths.add(LogicalPath.normalize(item.file)));
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null)
			installed.ownershipLedger.entries.forEach(entry -> {
				if (entry != null) paths.add(LogicalPath.normalize(entry.logicalPath));
			});
		paths.addAll(pending.gamePaths());
		return paths;
	}

	/** A direct child of {@code mods/}: the directory listing already observed every one that exists, so one it did not list is absent. */
	private static boolean isDirectModsChild(String logicalPath) {
		return logicalPath.startsWith("mods/") && logicalPath.indexOf('/', "mods/".length()) < 0;
	}

	private static void putFileState(ClientStorage storage, Map<FileKey, FileState> files, Root root, Path normalizedRoot, Path path, FileCache cache, Map<String, FileState> advertised)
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

	private static PathSets pathSets(ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed, ClientOverlaySnapshot overlay, Map<FileKey, FileState> files,
			Map<String, FileState> projection) {
		Set<FileKey> changed = new TreeSet<>(FileKey.ORDER);
		Set<FileKey> removed = new TreeSet<>(FileKey.ORDER);
		Set<FileKey> drift = new TreeSet<>(FileKey.ORDER);
		Set<FileKey> unknown = new TreeSet<>(FileKey.ORDER);
		Set<FileKey> unownedMods = new TreeSet<>(FileKey.ORDER);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems = publishedItems(target);
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> installedItems = publishedItems(installed);
		for (var entry : targetItems.entrySet()) {
			var previous = installedItems.get(entry.getKey());
			if (previous == null || !entry.getValue().sha1.equalsIgnoreCase(previous.sha1) || entry.getValue().size != previous.size || entry.getValue().editable != previous.editable)
				changed.add(new FileKey(Root.PROJECTION, entry.getKey()));
		}
		for (String path : installedItems.keySet()) if (!targetItems.containsKey(path)) removed.add(new FileKey(Root.PROJECTION, path));
		for (var entry : installedItems.entrySet()) {
			FileState observed = files.get(new FileKey(Root.PROJECTION, entry.getKey()));
			boolean matches = observed != null && observed.regularFile() && (entry.getValue().editable || observed.size() == entry.getValue().size && entry.getValue().sha1.equalsIgnoreCase(observed.sha1()));
			if (!matches) drift.add(new FileKey(Root.PROJECTION, entry.getKey()));
		}
		for (String path : projection.keySet()) if (!targetItems.containsKey(path) && !installedItems.containsKey(path)) unknown.add(new FileKey(Root.PROJECTION, path));
		if (overlay != null) {
			for (var entry : overlay.files().entrySet()) {
				if (entry.getValue() == null || !entry.getValue().regularFile()) continue;
				var installedItem = installedItems.get(entry.getKey());
				var targetItem = targetItems.get(entry.getKey());
				if (installedItem != null && !targetItems.containsKey(entry.getKey()) || targetItem != null && !targetItem.editable)
					unknown.add(new FileKey(Root.OVERLAY, entry.getKey()));
			}
		}
		if (target == null && installed != null) {
			Map<String, Boolean> knownMods = new HashMap<>();
			if (installed.list != null) for (var item : installed.list) knownMods.put(LogicalPath.normalize(item.file), Boolean.TRUE);
			for (var key : files.keySet()) {
				if (key.root() != Root.GAME_DIR || !ModpackPathPolicy.isModPath(key.relativePath())) continue;
				if (knownMods.containsKey(key.relativePath())) continue;
				unownedMods.add(key);
			}
		}
		return new PathSets(changed, removed, drift, unknown, unownedMods);
	}

	private static Baseline readBaseline(ClientStorage storage, Predicate<String> leaving) throws IOException {
		return new Baseline(StateHistory.priorGameDir(storage, leaving), Set.of());
	}

	private static ObjectCensus census(ClientStorage storage, ModpackJsons.ModpackContentFields target, ModpackJsons.ModpackContentFields installed, Baseline baseline, PathSets paths,
			PendingUpdateView pending, FileCache cache) throws IOException {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		Map<String, Long> sizes = new LinkedHashMap<>();
		Set<String> targetHashes = new TreeSet<>();
		Set<String> committedHashes = new TreeSet<>();
		if (target != null && target.list != null) for (var item : target.list) {
			if (item == null || item.sha1 == null) continue;
			String hash = normalize(item.sha1);
			targetHashes.add(hash);
			items.putIfAbsent(hash, item);
			sizes.putIfAbsent(hash, item.size);
		}
		if (installed != null && installed.list != null) for (var item : installed.list) {
			if (item == null || item.sha1 == null) continue;
			committedHashes.add(normalize(item.sha1));
			items.putIfAbsent(normalize(item.sha1), item);
			sizes.putIfAbsent(normalize(item.sha1), item.size);
		}
		Set<String> required = new TreeSet<>(targetHashes);
		for (FileKey key : paths.drift()) {
			String driftHash = hashForPath(installed, key.relativePath());
			if (driftHash != null) required.add(normalize(driftHash));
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
			ModpackJsons.ModpackContentFields.ModpackContentItem item = items.get(hash);
			Long knownSize = sizes.get(hash);
			long size = knownSize == null ? -1 : knownSize;
			Path object = storage.objectFile(hash);
			if (FileIntegrity.matchesNamed(object, size, hash, cache)) {
				present.add(hash);
				continue;
			}
			// A baseline object that is not in CAS is already reported by the empty availability set; it is never fetched.
			if (baselineHashes.contains(hash) && !targetHashes.contains(hash) && !committedHashes.contains(hash)) continue;
			if (Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) corrupt.add(hash);
			List<Path> verified = new ArrayList<>();
			for (Path candidate : candidatePaths(storage, item, pending)) {
				if (!FileIntegrity.matchesObject(candidate, object, size, hash, cache)) continue;
				verified.add(candidate);
			}
			if (!verified.isEmpty()) sources.put(hash, List.copyOf(verified));
			else missing.add(hash);
		}
		Set<String> newHashes = new TreeSet<>(targetHashes);
		newHashes.removeAll(committedHashes);
		List<ModpackJsons.ModpackContentFields.ModpackContentItem> fetchItems = new ArrayList<>();
		if (target != null && target.list != null) {
			Set<String> seen = new HashSet<>();
			for (var item : target.list) {
				if (item == null || item.sha1 == null) continue;
				String hash = normalize(item.sha1);
				if (!missing.contains(hash) || !seen.add(hash)) continue;
				fetchItems.add(item);
			}
		}
		return new ObjectCensus(targetHashes, present, corrupt, missing, newHashes, sources, items, fetchItems);
	}

	private static String hashForPath(ModpackJsons.ModpackContentFields manifest, String relativePath) {
		if (manifest == null || manifest.list == null) return null;
		for (var item : manifest.list) if (item != null && item.file != null && logicalPathEquals(relativePath, item.file)) return normalize(item.sha1);
		return null;
	}

	private static boolean logicalPathEquals(String first, String second) {
		return LogicalPath.normalize(first).equals(LogicalPath.normalize(second));
	}

	private static List<Path> candidatePaths(ClientStorage storage, ModpackJsons.ModpackContentFields.ModpackContentItem item, PendingUpdateView pending) {
		if (item == null || item.file == null) return List.of();
		String relative = LogicalPath.normalize(item.file);
		List<Path> candidates = new ArrayList<>();
		candidates.add(storage.gamePath(relative));
		candidates.add(storage.activePath(relative));
		UpdateTransaction transaction = pending.pending();
		if (transaction != null && transaction.plan().projectedFinalState() != null) {
			for (UpdatePlan.ProjectedFile projected : transaction.plan().projectedFinalState()) {
				if (projected == null || projected.root() != Root.PROJECTION || !projected.present() || !HashUtils.isSha1(projected.expectedHash())) continue;
				if (!relative.equals(LogicalPath.normalize(projected.relativePath()))) continue;
				candidates.add(storage.objectFile(projected.expectedHash()));
			}
		}
		return candidates;
	}

	private static GeneratedCopyState previousCopies(ClientStorage storage, ModpackJsons.ModpackContentFields installed, PendingUpdateView pending) throws IOException {
		UpdateTransaction transaction = pending.pending();
		if (transaction != null) {
			if (transaction.purpose == UpdateTransaction.Purpose.TIMELINE_RESTORE) return null;
			try {
				return GeneratedCopyState.fromCopies(transaction.plan().modpackId(), transaction.plan().packTarget().contentToken(), transaction.selectionDigest(),
						transaction.plan().generatedCopies());
			} catch (RuntimeException e) {
				throw new IOException("Pending generated-copy state is invalid", e);
			}
		}
		if (installed == null) return null;
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(installed.modpackId).orElse(null);
		if (applied == null) return null;
		try {
			return GeneratedCopyState.read(storage, installed.modpackId, installed.contentToken, UpdateTransaction.digest(applied));
		} catch (RuntimeException e) {
			throw new IOException("Generated-copy state is invalid", e);
		}
	}

	private static List<UpdatePlan.ModInfo> standardMods(List<NestedConflicts.StandardRoot> roots) throws IOException {
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		for (NestedConflicts.StandardRoot root : roots)
			mods.add(new UpdatePlan.ModInfo(root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(), root.mod().IDs(), root.mod().deps()));
		return mods;
	}

	private static SilentRepair resetDriftedServerFile(ClientStorage storage, FileCache cache, PendingUpdateView pending, ModpackJsons.ModpackContentFields activeTarget,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems, ModpackJsons.ModpackContentFields.ModpackContentItem item, FileState live, boolean[] snapshotted)
			throws IOException {
		if (targetItems.isEmpty()) return null;
		String relative = LogicalPath.normalize(item.file);
		var targetItem = targetItems.get(relative);
		if (targetItem == null || !targetItem.sha1.equalsIgnoreCase(item.sha1) || ModpackPathPolicy.isActiveCanonicalMod(relative)) return null;
		if (live == null || !live.regularFile() || !HashUtils.isSha1(live.sha1())) return null;
		long size = live.size();
		if (size == item.size && item.sha1.equalsIgnoreCase(live.sha1())) return null;
		if (pending.matchesPendingGameState(relative, live)) return null;
		Path object = storage.objectFile(item.sha1);
		if (!FileIntegrity.matchesNamed(object, item.size, item.sha1, cache)) {
			LOGGER.warn("Pack version is unavailable locally; keeping the drifted file in place: {}", item.file);
			return null;
		}
		snapshotBeforeReconcile(storage, activeTarget, snapshotted);
		Path livePath = storage.gamePath(relative);
		Path driftObject = storage.objectFile(live.sha1());
		if (!FileIntegrity.matchesNamed(driftObject, size, live.sha1(), cache))
			VerifiedFileTransfer.copyAtomicImmutable(livePath, driftObject, size, live.sha1(), cache);
		VerifiedFileTransfer.copyAtomic(object, livePath, item.size, item.sha1, cache);
		return new SilentRepair(new FileKey(Root.GAME_DIR, relative), live, item.sha1, item.size);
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

	private record ActiveModEntry(ModpackJsons.ModpackContentFields.ModpackContentItem item, String relative, Path source, FileInspection.Inspection cached) {}

	private static ActiveModInspection inspectActiveMods(ClientStorage storage, ModpackJsons.ModpackContentFields target, Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> targetItems,
			ObjectCensus objects, FileCache cache, ModFileCache modCache, ModpackLoaderService loader) throws InterruptedIOException {
		Set<String> requiredServices = loader.forceCopyServices();
		boolean checkServices = requiredServices != null && !requiredServices.isEmpty();
		boolean collectPackRoots = loader.discoversNestedConflicts();
		List<ActiveModEntry> entries = new ArrayList<>();
		for (var item : targetItems.values().stream().filter(value -> ModpackPathPolicy.isActiveCanonicalMod(LogicalPath.normalize(value.file)))
				.sorted(Comparator.comparing(value -> value.file)).toList()) {
			String hash = normalize(item.sha1);
			if (!objects.present().contains(hash)) continue;
			Path source = storage.objectFile(item.sha1);
			String relative = LogicalPath.normalize(item.file);
			FileInspection.Inspection cached = modCache.getCachedInspectionOrNull(item.sha1, source);
			entries.add(new ActiveModEntry(item, relative, source, cached));
		}
		Map<String, FileInspection.Inspection> inspectedMisses = inspectMisses(entries, cache, modCache);
		Set<String> forceCopyPaths = new TreeSet<>();
		List<UpdatePlan.ModInfo> mods = new ArrayList<>();
		List<NestedConflicts.PackRoot> packRoots = new ArrayList<>();
		for (ActiveModEntry entry : entries) {
			FileInspection.Inspection inspection = entry.cached() != null ? entry.cached() : inspectedMisses.get(entry.relative());
			if (inspection == null) continue;
			if (checkServices && inspection.providesAny(requiredServices)) forceCopyPaths.add(entry.relative());
			FileInspection.Mod mod = inspection.metadata();
			if (mod != null) {
				mods.add(new UpdatePlan.ModInfo(entry.relative(), entry.item().sha1, entry.item().size, mod.version(), mod.IDs(), mod.deps()));
				if (collectPackRoots && !ModpackPathPolicy.isSelfMod(mod.IDs())) packRoots.add(new NestedConflicts.PackRoot(entry.relative(), mod));
			}
		}
		return new ActiveModInspection(Set.copyOf(forceCopyPaths), mods, packRoots);
	}

	private static Map<String, FileInspection.Inspection> inspectMisses(List<ActiveModEntry> entries, FileCache cache, ModFileCache modCache) throws InterruptedIOException {
		List<ActiveModEntry> missed = entries.stream().filter(entry -> entry.cached() == null).toList();
		if (missed.isEmpty()) return Map.of();
		List<FileInspection.Inspection> inspected = BoundedFanOut.map("AutoModpackModInspect", Math.min(MAX_INSPECT_WORKERS, Runtime.getRuntime().availableProcessors()), missed, entry -> {
			try {
				return modCache.inspect(entry.source(), entry.item().sha1, cache);
			} catch (IOException e) {
				LOGGER.error("Failed to inspect mod metadata for path: {}", entry.source(), e);
				return null;
			}
		});
		Map<String, FileInspection.Inspection> results = new HashMap<>(missed.size() * 2);
		for (int i = 0; i < missed.size(); i++) if (inspected.get(i) != null) results.put(missed.get(i).relative(), inspected.get(i));
		return results;
	}

	private static List<UpdatePlanner.NestedCandidate> inspectNestedCopies(ClientStorage storage, FileCache cache, List<UpdatePlan.ModInfo> targetMods, List<NestedConflicts.PackRoot> packRoots,
			List<NestedConflicts.StandardRoot> standardRoots, List<UpdatePlan.NestedCopy> previousCopies, Set<String> forceCopyPaths, ModpackLoaderService loader) throws IOException {
		if (!loader.discoversNestedConflicts()) return List.of();

		Set<String> packRootIds = new HashSet<>();
		targetMods.forEach(mod -> {
			if (!ModpackPathPolicy.isSelfMod(mod.ids())) packRootIds.addAll(mod.ids());
		});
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
			CountingDigestStream counting = new CountingDigestStream(Files.newOutputStream(staging));
			try (OutputStream out = counting) {
				GeneratedBundle.generate(items, out);
			}
			hash = HexFormat.of().formatHex(counting.digest());
			size = counting.size;
			Path storeFile = storage.objectFile(hash);
			if (!FileIntegrity.matchesNamed(storeFile, size, hash, cache)) VerifiedFileTransfer.copyAtomicImmutable(staging, storeFile, size, hash, cache);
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

	/** Hashes and counts the bundle bytes while they stream to the staging file, so its identity never needs a second pass. */
	private static final class CountingDigestStream extends DigestOutputStream {
		private long size;

		CountingDigestStream(OutputStream out) {
			super(out, HashUtils.newSha1Digest());
		}

		byte[] digest() {
			return getMessageDigest().digest();
		}

		@Override
		public void write(int b) throws IOException {
			super.write(b);
			size++;
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			super.write(b, off, len);
			size += len;
		}
	}

	private static Set<String> deselectedPaths(ModpackJsons.ModpackContentFields installed, SelectedModpackTarget target) {
		if (installed.selectedGroups == null || !installed.modpackId.equals(target.manifest().modpackId())) return Set.of();
		Set<String> paths = new HashSet<>();
		target.manifest().groups().forEach((groupId, group) -> {
			if (installed.selectedGroups.contains(groupId) && !target.selection().selectedGroups().contains(groupId))
				group.files().keySet().forEach(path -> paths.add(LogicalPath.normalize(path)));
		});
		return paths;
	}

	private static String normalize(String hash) {
		return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
	}
}
