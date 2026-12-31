package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.merge.MergeReceipt;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.PathFold;
import pl.skidam.automodpack_core.fs.Sha512Cache;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.NestedConflicts.StandardRoot;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.ModpackContentFields.ModpackContentItem;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.ModInfo;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.update.UpdatePlanner.NestedCandidate;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/**
 * One observation of the committed client generation against a target manifest: the projection and game-directory
 * path inventory, the object census, the mod census, and drift, all seen through {@link OwedFiles}. {@link ClientGenerationReconcile#reconcile}
 * is the one editable-state mutation, and {@link ClientGenerationMods#afterAcquisition} fills the target-jar half once acquisition made its
 * bytes available. {@link Mode} says how much
 * of it one question needs.
 */
public final class ClientGenerationDiff {
	private static final Logger LOGGER = LogManager.getLogger(ClientGenerationDiff.class);
	// OS and file-browser litter that is never pack content unless the pack ships that exact path; removed best effort.
	private static final Set<String> JUNK_NAMES = Set
			.of(".ds_store", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db", "desktop.ini", ".directory");

	private ClientGenerationDiff() {}

	public enum Verdict {
		CURRENT, UPDATE
	}

	/**
	 * Which of the target's objects the store holds, which other files on the disk hold the bytes of, and which exist
	 * nowhere here and must be fetched. Hashes are lowercase.
	 */
	public record ObjectCensus(
			Set<String> targetHashes,
			Set<String> present,
			Set<String> missing,
			Map<String, List<Path>> sources,
			Map<String, ModpackContentItem> items,
			List<ModpackContentItem> fetchItems) {
		public static final ObjectCensus EMPTY = new ObjectCensus(
				Set.of(), Set.of(), Set.of(), Map.of(), Map.of(), List.of());

		/** The hashes not yet proven present, one named-tripwire check each after acquisition. */
		public Set<String> unresolved() {
			Set<String> hashes = new TreeSet<>(missing);
			hashes.addAll(sources.keySet());
			return hashes;
		}

		/** The census once every unresolved object landed in the store. */
		ObjectCensus acquired() {
			Set<String> stored = new TreeSet<>(present);
			stored.addAll(unresolved());
			return new ObjectCensus(targetHashes, stored, Set.of(), Map.of(), items, fetchItems);
		}
	}

	public record ModCensus(
			Set<String> forceCopyServices,
			List<ModInfo> targetMods,
			List<StandardRoot> standardRoots,
			List<ModInfo> standardMods,
			List<NestedCandidate> nestedCandidates) {
		public static final ModCensus EMPTY = new ModCensus(Set.of(), List.of(), List.of(), List.of(), List.of());

	}

	/** The player's own files from before the pack held each path, and which of their bytes the store still has. */
	public record Baseline(Map<String, TrackedFile> priorGameDir, Set<String> availableObjectHashes) {
		public static final Baseline EMPTY = new Baseline(Map.of(), Set.of());
	}

	/** Everything one observation found. A {@link Mode} that does not look at a part leaves it empty. */
	public record Result(
			Verdict verdict,
			ModpackContentFields target,
			ModpackContentFields installed,
			ActivePointerView active,
			PlanInputs planInputs,
			OwedFiles owed,
			Map<FileKey, FileState> files,
			Map<FileKey, FileKey> sameFiles,
			Map<String, ModpackContentItem> targetItems,
			Map<String, ModpackContentItem> installedItems,
			Set<FileKey> drift,
			ObjectCensus objects,
			ModCensus mods,
			ClientOverlaySnapshot overlay,
			ClientOverlaySnapshot installedOverlay,
			List<NestedCopy> previousCopies,
			Set<String> deselectedPaths,
			Baseline baseline) {
		/** This observation once the player's edits are recorded: the rows as they are now, and which spellings name one file. */
		Result reconciled(
				Map<FileKey, FileKey> spellings,
				ClientOverlaySnapshot targetRows,
				ClientOverlaySnapshot installedRows) {
			return new Result(
					verdict, target, installed, active, planInputs, owed, files, spellings, targetItems, installedItems,
					drift, objects, mods, targetRows, installedRows, previousCopies, deselectedPaths, baseline);
		}

		/** This observation once the target's bytes are here and its jars were read. */
		Result inspected(ObjectCensus acquired, ModCensus inspected) {
			return new Result(
					verdict, target, installed, active, planInputs, owed, files, sameFiles, targetItems, installedItems,
					drift, acquired, inspected, overlay, installedOverlay, previousCopies, deselectedPaths, baseline);
		}

		/** Refuses a pack with a file this computer cannot write, before anything is downloaded or changed for it. */
		public void requireWritable(ClientStorage storage) throws IOException {
			boolean held = targetItems.entrySet()
					.stream()
					.allMatch(item -> holds(item.getValue(), files.get(new FileKey(Root.PROJECTION, item.getKey()))));
			if (!held) ActiveProjection.requireWritable(storage, targetItems.keySet());
		}

		/** Whether the installed generation is the target's own, only its files are not. */
		public boolean projectionChanged() {
			return verdict == Verdict.UPDATE && installed != null && target != null
					&& installed.modpackId.equals(target.modpackId)
					&& installed.contentToken.equals(target.contentToken);
		}

		/** The pure planner input over this one observation; the caller adds switch consequences and file-slot checks. */
		public UpdatePlanner.Input plannerInput(
				ExistingMods existingMods,
				Map<String, ClientMergeResolver.ResolvedEdit> mergeEdits) {
			return new UpdatePlanner.Input(installed, target, files).forceCopyServicePaths(mods.forceCopyServices())
					.targetMods(mods.targetMods())
					.standardMods(mods.standardMods())
					.previousNestedCopies(previousCopies)
					.nestedCandidates(mods.nestedCandidates())
					.pins(planInputs.pinnedModIds)
					.existingMods(existingMods)
					.sameFiles(sameFiles)
					.targetOverlay(overlay)
					.installedOverlay(installedOverlay)
					.baseline(baseline.priorGameDir(), baseline.availableObjectHashes())
					.deselectedPaths(deselectedPaths)
					.mergeEdits(mergeEdits);
		}
	}

	/** A projection path that is OS or file-browser litter rather than pack content. */
	private static boolean isJunk(String relativePath) {
		return isJunkFileName(relativePath.substring(relativePath.lastIndexOf('/') + 1));
	}

	static boolean isJunkFileName(String name) {
		if (name == null) return false;
		String lower = name.toLowerCase(Locale.ROOT);
		return JUNK_NAMES.contains(lower) || lower.startsWith("._") || lower.startsWith(".nfs");
	}

	private static void readProjection(
			ClientStorage storage,
			ModpackContentFields installed,
			OwedFiles owed,
			Map<FileKey, FileState> files) throws IOException {
		FileCache cache = storage.identity().files;
		for (FileEdit row : owed.rows()) {
			if (row.root() != Root.PROJECTION || row.after() == null) continue;
			files.put(new FileKey(Root.PROJECTION, LogicalPath.normalize(row.relativePath())), OwedFiles.state(row));
		}
		Path activeDirectory = storage.activeDirectory();
		if (!Files.isDirectory(activeDirectory, LinkOption.NOFOLLOW_LINKS)
				|| FileTrees.isRedirectingLink(activeDirectory)) {
			return;
		}
		Map<String, ModpackContentItem> published = publishedItems(installed);
		FileCache.walkRegularFiles(activeDirectory, (path, snapshot) -> {
			String relative = LogicalPath.normalize(activeDirectory.relativize(path).toString());
			var item = published.get(relative);
			// Finder, Explorer and NFS litter is no drift: a staged swap drops it, and it never makes an update.
			if (item == null && isJunk(relative) || owed.row(Root.PROJECTION, relative) != null) return;
			long size = snapshot.size();
			String hash;
			if (item != null && item.size == size && FileIntegrity
					.matchesObject(path, snapshot, storage.objectFile(item.sha1), item.size, item.sha1, cache)) {
				hash = HashUtils.normalizeSha1(item.sha1);
			} else {
				hash = cache.getOrComputeHash(path, snapshot);
			}
			files.put(new FileKey(Root.PROJECTION, relative), new FileState(hash, size, true));
		});
	}

	static Map<String, ModpackContentItem> publishedItems(ModpackContentFields manifest) {
		if (manifest == null || manifest.list == null) return Map.of();
		Map<String, ModpackContentItem> items = new TreeMap<>();
		for (var item : manifest.list) {
			if (item == null || item.file == null || item.sha1 == null) continue;
			items.put(LogicalPath.normalize(item.file), item);
		}
		return Collections.unmodifiableMap(items);
	}

	private static Set<String> gamePaths(
			Set<String> targetPaths,
			Set<String> installedPaths,
			ModpackContentFields installed,
			OwedFiles owed) {
		Set<String> paths = new HashSet<>(targetPaths);
		paths.addAll(installedPaths);
		if (installed != null && installed.ownershipLedger != null && installed.ownershipLedger.entries != null) {
			for (var entry : installed.ownershipLedger.entries) {
				if (entry != null) paths.add(LogicalPath.normalize(entry.logicalPath));
			}
		}
		for (FileEdit row : owed.rows()) {
			if (row.root() == Root.GAME_DIR) paths.add(LogicalPath.normalize(row.relativePath()));
		}
		return paths;
	}

	static void putFileState(
			ClientStorage storage,
			OwedFiles owed,
			Map<FileKey, FileState> files,
			String gamePath,
			Map<String, FileState> advertised) throws IOException {
		String relative = LogicalPath.normalize(gamePath);
		FileKey key = new FileKey(Root.GAME_DIR, relative);
		if (files.containsKey(key)) return;
		FileEdit row = owed.row(Root.GAME_DIR, relative);
		if (row != null) {
			if (row.after() != null) files.put(key, OwedFiles.state(row));
			return;
		}
		FileCache cache = storage.identity().files;
		Path path = storage.gamePath(relative);
		StatSnapshot snapshot;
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

	private static Set<FileKey> drift(Map<String, ModpackContentItem> installedItems, Map<FileKey, FileState> files) {
		Set<FileKey> drift = new TreeSet<>(FileKey.ORDER);
		installedItems.forEach((path, item) -> {
			FileKey key = new FileKey(Root.PROJECTION, path);
			if (!holds(item, files.get(key))) drift.add(key);
		});
		return drift;
	}

	/** Which question an observation answers, and so how much of the instance it looks at. */
	private enum Mode {
		VERDICT, PLAN, REMOVAL, OBJECTS
	}

	/** The quick sync verdict: it builds no object census and inspects no mod jar. */
	public static Result verdict(ClientStorage storage, SelectedModpackTarget target) throws IOException {
		return observe(storage, Objects.requireNonNull(target, "target"), Mode.VERDICT);
	}

	/** The full planning observation of moving to {@code target}. */
	public static Result plan(ClientStorage storage, SelectedModpackTarget target) throws IOException {
		return observe(storage, Objects.requireNonNull(target, "target"), Mode.PLAN);
	}

	/** The planning observation of leaving the installed pack. */
	public static Result removal(ClientStorage storage) throws IOException {
		return observe(storage, null, Mode.REMOVAL);
	}

	/** Only the object census of {@code target}. */
	public static Result objects(ClientStorage storage, SelectedModpackTarget target) throws IOException {
		return observe(storage, Objects.requireNonNull(target, "target"), Mode.OBJECTS);
	}

	/**
	 * Whether every object the target selects is in the CAS or verifiable on disk, so applying it needs no download.
	 * The pack history restore offer and the rollback plan both ask this, so they cannot disagree.
	 */
	public static boolean kept(ClientStorage storage, SelectedModpackTarget target) throws IOException {
		return objects(storage, target).objects().fetchItems().isEmpty();
	}

	private static Result observe(ClientStorage storage, SelectedModpackTarget selected, Mode mode) throws IOException {
		PlanInputs planInputs = PlanInputs.of(storage.clientConfig().current());
		ActivePointerView active = storage.activePointer();
		OwedFiles owed = OwedFiles.observe(storage);
		ModpackContentFields installed = committed(storage, active, mode == Mode.OBJECTS || mode == Mode.VERDICT);
		ModpackContentFields target = selected == null ? null : selected.flatTarget();
		Map<String, ModpackContentItem> targetItems = publishedItems(target);
		Map<String, ModpackContentItem> installedItems = publishedItems(installed);

		Map<FileKey, FileState> files = new LinkedHashMap<>();
		Map<String, FileState> advertised = new HashMap<>();
		installedItems.forEach((path, item) -> advertised.put(path, new FileState(item.sha1, item.size, true)));
		targetItems.forEach((path, item) -> advertised.put(path, new FileState(item.sha1, item.size, true)));

		Verdict verdict = Verdict.CURRENT;
		ClientOverlaySnapshot overlay = null;
		ClientOverlaySnapshot installedOverlay = null;
		ModCensus mods = ModCensus.EMPTY;
		List<NestedCopy> previousCopies = List.of();
		Set<String> deselected = Set.of();
		Baseline baseline = Baseline.EMPTY;

		if (mode == Mode.VERDICT) {
			boolean present = !owed.isEmpty()
					|| Files.isDirectory(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS);
			if (present && active != null
					&& (target.contentToken.isBlank() || target.contentToken.equals(active.contentToken()))) {
				readProjection(storage, installed, owed, files);
			}
			for (String gamePath : gamePaths(Set.of(), installedItems.keySet(), installed, owed)) {
				putFileState(storage, owed, files, gamePath, advertised);
			}
			if (!present || evaluate(active == null ? null : active.contentToken(), target, files) == Verdict.UPDATE
					|| ClientMergeResolver.resolve(storage, target).hasFileChanges()) {
				verdict = Verdict.UPDATE;
			}
		} else if (mode != Mode.OBJECTS) {
			readProjection(storage, installed, owed, files);
			overlay = target == null ? null : storage.overlaySnapshot(target.modpackId);
			boolean switches = target != null && installed != null && !installed.modpackId.equals(target.modpackId);
			installedOverlay = installed != null && (target == null || switches)
					? storage.overlaySnapshot(installed.modpackId)
					: overlay;
			mods = observeGameDirectory(
					storage, owed, files, installed, target, installedItems, targetItems, advertised);
			if (target != null && installed != null) {
				NestedCopy bundle = storage.activeBundle();
				previousCopies = bundle == null ? List.of() : List.of(bundle);
				// Before acquisition reads the pack's jars, keep the active bundle instead of planning to delete it.
				if (!previousCopies.isEmpty()) {
					mods = new ModCensus(
							mods.forceCopyServices(), mods.targetMods(), mods.standardRoots(), mods.standardMods(),
							previousCopies.stream().map(NestedCandidate::previous).toList());
				}
				deselected = deselectedPaths(installed, selected);
			}
			if (installed != null && (target == null || switches || !deselected.isEmpty())) {
				Set<String> leaving = deselected.stream().map(PathFold::key).collect(Collectors.toSet());
				boolean all = target == null || switches;
				baseline = new Baseline(
						StateHistory.priorGameDir(storage, path -> all || leaving.contains(PathFold.key(path))),
						Set.of());
			}
		}

		Set<FileKey> drift = mode == Mode.OBJECTS ? Set.of() : drift(installedItems, files);
		ObjectCensus objects = ObjectCensus.EMPTY;
		if (mode != Mode.VERDICT) {
			objects = census(storage, selected, targetItems, installedItems, baseline, drift);
			Set<String> available = baseline.priorGameDir()
					.values()
					.stream()
					.map(file -> normalize(file.sha1()))
					.filter(objects.present()::contains)
					.collect(Collectors.toSet());
			baseline = new Baseline(baseline.priorGameDir(), available);
		}
		return new Result(
				verdict, target, installed, active, planInputs, owed, files, Map.of(), targetItems, installedItems,
				drift, objects, mods, overlay, installedOverlay, previousCopies, deselected, baseline);
	}

	/** Records every game-directory file a plan could decide about, and the player's own jars in the mods folder. */
	private static ModCensus observeGameDirectory(
			ClientStorage storage,
			OwedFiles owed,
			Map<FileKey, FileState> files,
			ModpackContentFields installed,
			ModpackContentFields target,
			Map<String, ModpackContentItem> installedItems,
			Map<String, ModpackContentItem> targetItems,
			Map<String, FileState> advertised) throws IOException {
		Map<String, Path> modsFolder = owed.modsFolder();
		Set<String> listedMods = new HashSet<>();
		for (String path : modsFolder.keySet()) {
			putFileState(storage, owed, files, path, advertised);
			listedMods.add(PathFold.key(path));
		}
		for (String gamePath : gamePaths(targetItems.keySet(), installedItems.keySet(), installed, owed)) {
			if (OwedFiles.inModsFolder(gamePath) && !listedMods.contains(PathFold.key(gamePath))) continue;
			putFileState(storage, owed, files, gamePath, advertised);
		}
		if (target != null && target.ownershipLedger != null) {
			for (String logicalPath : OwnershipLedger.fromFields(target.ownershipLedger).entries().keySet()) {
				Optional<FileKey> cleanup = UpdatePlanner.managedCleanupKey(logicalPath);
				if (cleanup.isPresent()) {
					putFileState(storage, owed, files, cleanup.get().relativePath(), advertised);
				}
			}
		}
		// A file can hold settings of a pack that is neither active nor the target, such as one the timeline brought back
		for (var merged : storage.mergeReceipts().values()) {
			for (String path : MergeReceipt.mergedPaths(merged)) {
				putFileState(storage, owed, files, path, advertised);
			}
		}
		// A removal reads them too: a pinned jar and what it depends on stay when the pack leaves.
		if (target == null && installed == null) return ModCensus.EMPTY;
		List<StandardRoot> roots = standardRoots(storage, modsFolder);
		return new ModCensus(Set.of(), List.of(), roots, standardMods(roots), List.of());
	}

	private static ModpackContentFields committed(ClientStorage storage, ActivePointerView active, boolean tolerant)
			throws IOException {
		if (active == null) return null;
		try {
			return new ClientGenerationStore(storage).readActiveTargetState(active)
					.map(SelectedModpackTarget::flatTarget)
					.orElse(null);
		} catch (IOException | RuntimeException unavailable) {
			if (!tolerant) throw unavailable;
			LOGGER.info(
					"The installed generation cannot be reconstructed; treating the pack as an update", unavailable);
			return null;
		}
	}

	/** The player's own jars directly in the mods folder, with the ids pinning and conflicts are judged by. */
	public static List<StandardRoot> standardRoots(ClientStorage storage) throws IOException {
		return standardRoots(storage, OwedFiles.observe(storage).modsFolder());
	}

	/** The same roots over a listing the caller already took, so one planning pass lists the mods folder once. */
	private static List<StandardRoot> standardRoots(ClientStorage storage, Map<String, Path> modsFolder) {
		FileCache cache = storage.identity().files;
		ModFileCache modCache = storage.identity().mods;
		List<StandardRoot> roots = new ArrayList<>();
		for (Map.Entry<String, Path> child : modsFolder.entrySet()) {
			if (!Files.isRegularFile(child.getValue())) continue;
			JarFacts mod = modCache.getModOrNull(child.getValue(), cache);
			if (mod == null || ModpackPathPolicy.isGeneratedBundlePath(child.getKey())
					|| ModpackPathPolicy.isSelfMod(mod.ids())) {
				continue;
			}
			roots.add(new StandardRoot(child.getKey(), mod));
		}
		return roots;
	}

	private static ObjectCensus census(
			ClientStorage storage,
			SelectedModpackTarget selected,
			Map<String, ModpackContentItem> targetItems,
			Map<String, ModpackContentItem> installedItems,
			Baseline baseline,
			Set<FileKey> drift) throws IOException {
		FileCache cache = storage.identity().files;
		Sha512Cache sha512Cache = storage.identity().sha512;
		Map<String, ModpackContentItem> items = new LinkedHashMap<>();
		for (var item : targetItems.values()) {
			items.putIfAbsent(normalize(item.sha1), item);
			for (var source : mergeSources(item)) items.putIfAbsent(normalize(source.sha1), source);
		}
		Set<String> targetHashes = Set.copyOf(items.keySet());
		for (var item : installedItems.values()) items.putIfAbsent(normalize(item.sha1), item);
		Set<String> required = new TreeSet<>(targetHashes);
		for (FileKey key : drift) {
			var item = installedItems.get(key.relativePath());
			if (item != null) required.add(normalize(item.sha1));
		}
		Map<String, Long> baselineSizes = new HashMap<>();
		for (TrackedFile file : baseline.priorGameDir().values()) {
			baselineSizes.putIfAbsent(normalize(file.sha1()), file.size());
		}
		required.addAll(baselineSizes.keySet());

		Set<String> present = new TreeSet<>();
		Set<String> missing = new TreeSet<>();
		Map<String, List<Path>> sources = new LinkedHashMap<>();
		for (String hash : required) {
			var item = items.get(hash);
			long size = item == null ? baselineSizes.get(hash) : item.size;
			String expectedSha512 = selected != null && targetHashes.contains(hash)
					? selected.document().expectedSha512(hash)
					: null;
			Path object = storage.objectFile(hash);
			if (FileIntegrity.matchesNamed(object, size, hash, cache)) {
				if (expectedSha512 != null) {
					String actualSha512 = sha512Cache.getOrComputeSha512Immutable(object);
					if (!expectedSha512.equalsIgnoreCase(actualSha512)) {
						String label = item != null ? item.file : hash;
						throw SharedObjectOwnership.withOwners(
								storage.dataLocation(),
								new Sha1CollisionException(
										"Stored object for " + label + " matches SHA-1 " + hash
												+ " but has a different SHA-512",
										hash, expectedSha512, actualSha512, label, object));
					}
				}
				present.add(hash);
				continue;
			}
			// A baseline object that is not in CAS is already reported by the empty availability set; it is never fetched.
			if (item == null) continue;
			List<Path> verified = new ArrayList<>();
			for (Path candidate : candidatePaths(storage, item)) {
				if (!FileIntegrity.matchesObject(candidate, object, size, hash, cache)) continue;
				if (expectedSha512 != null
						&& !expectedSha512.equalsIgnoreCase(sha512Cache.getOrComputeSha512Immutable(candidate))) {
					continue;
				}
				verified.add(candidate);
			}
			if (!verified.isEmpty()) sources.put(hash, List.copyOf(verified));
			else missing.add(hash);
		}
		Map<String, ModpackContentItem> fetched = new LinkedHashMap<>();
		for (var item : targetItems.values()) {
			for (var source : item.merge ? mergeSources(item) : List.of(item)) {
				String hash = normalize(source.sha1);
				if (missing.contains(hash)) fetched.putIfAbsent(hash, source);
			}
		}
		return new ObjectCensus(targetHashes, present, missing, sources, items, List.copyOf(fetched.values()));
	}

	/** The settings files a merged item is made from, each as an item of its own. */
	private static List<ModpackContentItem> mergeSources(ModpackContentItem item) {
		if (!item.merge) return List.of();
		return item.effectiveMergeSources()
				.stream()
				.filter(source -> source.sha1 != null)
				.map(
						source -> new ModpackContentItem(
								item.file, source.size, source.editable, true, source.sha1, source.murmur, null))
				.toList();
	}

	/** Where the disk may hold an item's bytes besides its stored object. */
	public static List<Path> candidatePaths(ClientStorage storage, ModpackContentItem item) {
		if (item == null || item.file == null) return List.of();
		String relative = LogicalPath.normalize(item.file);
		return List.of(storage.gamePath(relative), storage.activePath(relative));
	}

	private static List<ModInfo> standardMods(List<StandardRoot> roots) throws IOException {
		List<ModInfo> mods = new ArrayList<>();
		for (StandardRoot root : roots) {
			mods.add(
					new ModInfo(
							root.logicalPath(), root.mod().hash(), Files.size(root.mod().path()), root.mod().version(),
							root.mod().ids(), root.mod().deps()));
		}
		return mods;
	}

	private static Set<String> deselectedPaths(ModpackContentFields installed, SelectedModpackTarget target) {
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
	static Verdict evaluate(String activeContentToken, ModpackContentFields target, Map<FileKey, FileState> files) {
		if (activeContentToken == null || target == null || target.list == null) return Verdict.UPDATE;
		if (!target.contentToken.isBlank() && !target.contentToken.equals(activeContentToken)) return Verdict.UPDATE;
		Set<String> targetPaths = new HashSet<>();
		for (var item : target.list) {
			if (item == null || item.file == null || item.sha1 == null) return Verdict.UPDATE;
			String path = LogicalPath.normalize(item.file);
			targetPaths.add(path);
			if (!holds(item, files.get(new FileKey(Root.PROJECTION, path)))) return Verdict.UPDATE;
		}
		for (FileKey key : files.keySet()) {
			if (key.root() == Root.PROJECTION && !targetPaths.contains(key.relativePath())) return Verdict.UPDATE;
		}
		return Verdict.CURRENT;
	}

	/** Whether a projection file is what the manifest item says; an editable one only has to be there. */
	private static boolean holds(ModpackContentItem item, FileState observed) {
		return observed != null && observed.regularFile()
				&& (item.editable || observed.size() == item.size && item.sha1.equalsIgnoreCase(observed.sha1()));
	}

	static String normalize(String hash) {
		return hash == null ? "" : hash.toLowerCase(Locale.ROOT);
	}
}
