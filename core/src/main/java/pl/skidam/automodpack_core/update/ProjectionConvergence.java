package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.ForceProfile;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Converges {@code active/} in place onto one complete projection from CAS; the target is a whole tree, never an
 * operation diff, so a run is idempotent from any crash point. Invariants, tested in {@code ProjectionConvergenceTest}:
 * <ul>
 * <li><b>V1.</b> The dirty marker with the observed fallback is durable before the first write.</li>
 * <li><b>V2.</b> Every unwanted path, and every unneeded directory, is removed or pruned before any install, so a
 * case-only rename on a case-insensitive filesystem never deletes the file it just installed.</li>
 * <li><b>V3.</b> Converged means the target object's inode; installs are hard links or verified copies, and the cache
 * record is seeded from that identity.</li>
 * <li><b>V4.</b> A held path is reported, the rest proceeds, and the state stays converging.</li>
 * <li><b>V5.</b> Every changed directory, and every created directory's parent, is forced once.</li>
 * <li><b>V6.</b> Fallback acquisitions are pinned in the ownership receipt before they exist, and by the converging
 * state after, so no instance sharing the store can collect them.</li>
 * <li><b>V7.</b> A restore falls back to the committed generation where it can; a detached pack never. Bytes the store
 * cannot give back are kept right before the write ({@link RecoveredFiles}).</li>
 * </ul>
 */
final class ProjectionConvergence {
	private static final Logger LOGGER = LogManager.getLogger(ProjectionConvergence.class);
	record Held(Path path, IOException cause) {}

	record Result(boolean changed, List<Held> held) {
		boolean converged() {
			return held.isEmpty();
		}
	}

	interface Writes {
		Writes NONE = new Writes() {
			@Override
			public boolean parallelSafe() {
				return true;
			}
		};
		default void beforeWrite(Path target) throws IOException {}

		default void marked() throws IOException {}

		default void acquiring(Set<String> hashes) throws IOException {}

		default void forced(Path directory) {}

		default boolean parallelSafe() {
			return false;
		}
	}
	private final ClientStorage storage;
	private final FileCache cache;
	private final Writes writes;
	private final ValidatedSources sources;
	private final Map<String, Object> objectKeys = new HashMap<>();
	private final Set<Path> ensuredDirectories = ConcurrentHashMap.newKeySet();
	/**
	 * One file link per task. Measured on this host's btrfs NVMe (2000 links spread over 40 directories, median of 7
	 * rounds): 2,577 ns per link on one worker, 1,987 ns on two, 3,827 ns on four and 6,600 ns on eight. Links serialize
	 * on the directory inode they land in, so two crews are the whole gain.
	 */
	private static final int MAX_INSTALL_WORKERS = 2;
	ProjectionConvergence(ClientStorage storage, FileCache cache, Writes writes) {
		this(storage, cache, writes, null);
	}

	ProjectionConvergence(ClientStorage storage, FileCache cache, Writes writes, ValidatedSources sources) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.cache = Objects.requireNonNull(cache, "cache");
		this.writes = Objects.requireNonNull(writes, "writes");
		this.sources = sources;
	}

	static List<ProjectionMarker.Row> targetRows(UpdatePlan plan) throws IOException {
		List<ProjectionMarker.Row> rows = new ArrayList<>();
		for (UpdatePlan.FileEdit projected : plan.files())
			if (projected != null && projected.root() == Root.PROJECTION && projected.after() != null)
				rows.add(new ProjectionMarker.Row(UpdateTransactionValidator.normalizeOperationPath(projected.relativePath()), projected.expectedHash(), projected.expectedSize()));
		return rows;
	}

	Result converge(String transactionId, List<ProjectionMarker.Row> target, Map<String, String> hints) throws IOException {
		ProjectionMarker state = repairing();
		Observation observed = observe();
		Work work = plan(observed, target);
		if (work.isEmpty()) return new Result(false, List.of());
		Set<String> acquired = new HashSet<>();
		List<ProjectionMarker.Row> fallback = state.dirty() ? List.of() : fallback(observed, hints, acquired);
		ProjectionMarker.converging(storage, transactionId, fallback, ProjectionMarker.digest(target));
		if (!acquired.isEmpty()) ClientObjectStore.publishOwnership(storage);
		writes.marked();
		return execute(work, state.fallbackSource() == ProjectionMarker.Fallback.COMMITTED);
	}

	private ProjectionMarker repairing() throws IOException {
		try {
			return ProjectionMarker.read(storage);
		} catch (ProjectionMarker.UnreadableException e) {
			ProjectionMarker.setAsideUnreadable(storage, e);
			if (!Files.exists(storage.transactionFile(), LinkOption.NOFOLLOW_LINKS)) {
				LOGGER.warn("The projection marker was unreadable and no update was in flight; keeping the projection as it stands");
				return ProjectionMarker.repairClean(storage);
			}
			LOGGER.warn("The projection marker was unreadable while an update was in flight; failing safe to a dirty projection and rebuilding it");
			return ProjectionMarker.repairDirty(storage);
		}
	}

	private boolean activeDetached() throws IOException {
		var active = storage.readActiveState();
		return active != null && active.detached;
	}

	boolean restoreFallback() throws IOException {
		ProjectionMarker state = repairing();
		if (!state.dirty()) return true;
		Observation observed = observe();
		if (activeDetached()) return restoreDetached(state, observed);
		boolean committed = state.fallbackSource() == ProjectionMarker.Fallback.COMMITTED;
		// A generation committed since the fallback was taken (an older version ran after a downgrade) is the complete one now.
		if (!committed && !Objects.equals(state.markedGeneration(), ProjectionMarker.activeGeneration(storage))) {
			LOGGER.warn("The committed generation changed while the projection converged; restoring that generation's projection");
			committed = true;
		}
		// F1: a fallback CAS can no longer give back in full is no complete tree; the committed generation is.
		if (!committed && !restorable(observed, state.fallback())) {
			LOGGER.warn("The projection fallback names objects the store no longer holds; restoring the committed generation's projection");
			committed = true;
		}
		List<ProjectionMarker.Row> rows = committed ? rowsOf(new ClientGenerationStore(storage).readActiveTarget().map(SelectedModpackTarget::flatTarget).orElse(null)) : state.fallback();
		if (!restorable(observed, rows)) {
			LOGGER.error("Neither the projection fallback nor the committed generation is complete in the store; the projection stays refused until an update converges it");
			return false;
		}
		Result result = execute(plan(observed, rows), true);
		if (restoreFailed(result, "fallback")) return false;
		if (!committed && state.fallback().isEmpty()) deleteEmptyActiveDirectory(storage);
		ProjectionMarker.restored(storage, rows);
		return true;
	}

	private static boolean restoreFailed(Result result, String description) {
		if (result.converged()) return false;
		LOGGER.error("The {} projection could not be restored: {} paths are held open, first {}", description, result.held().size(), result.held().get(0).path(), result.held().get(0).cause());
		return true;
	}

	private boolean restoreDetached(ProjectionMarker state, Observation observed) throws IOException {
		if (state.fallbackSource() == ProjectionMarker.Fallback.COMMITTED) {
			LOGGER.error("A detached pack's projection has no recorded tree to fall back to (the state was repaired before the pack detached); it stays refused until the pack is attached and updated");
			return false;
		}
		Work work = plan(observed, state.fallback());
		List<ProjectionMarker.Row> installs = new ArrayList<>();
		List<ProjectionMarker.Row> missing = new ArrayList<>();
		for (ProjectionMarker.Row row : work.installs())
			(FileIntegrity.matchesNamed(storage.objectFile(row.sha1()), row.size(), row.sha1(), cache) ? installs : missing).add(row);
		Result result = execute(new Work(work.removals(), work.junk(), work.prunes(), work.junkPrunes(), installs, work.absentInstalls()), true);
		if (restoreFailed(result, "detached")) return false;
		if (!missing.isEmpty()) {
			LOGGER.error("The detached pack's recorded projection cannot be completed: the store no longer holds {} of its files, first {}; it stays refused instead of loading a mixed tree."
					+ " Put those files back or attach the pack again", missing.size(), missing.get(0).path());
			return false;
		}
		if (state.fallback().isEmpty()) deleteEmptyActiveDirectory(storage);
		ProjectionMarker.restored(storage, state.fallback());
		return true;
	}

	private boolean restorable(Observation observed, List<ProjectionMarker.Row> rows) throws IOException {
		for (ProjectionMarker.Row row : rows) {
			Observed current = observed.files().get(row.path());
			if (current != null && isObject(current, row)) continue;
			if (!FileIntegrity.matchesNamed(storage.objectFile(row.sha1()), row.size(), row.sha1(), cache)) return false;
		}
		return true;
	}

	private void keep(Path path, List<Path> kept) throws IOException {
		if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return;
		long size = Files.size(path);
		String hash = HashUtils.normalizeSha1(cache.getOrComputeHash(path));
		if (FileIntegrity.matchesNamed(storage.objectFile(hash), size, hash, cache)) return;
		Path backup = RecoveredFiles.keepProjectionFile(storage, path, relative(storage.activeDirectory(), path), hash, size);
		if (backup != null) kept.add(backup);
	}

	static List<ProjectionMarker.Row> rowsOf(ModpackJsons.ModpackContentFields target) {
		if (target == null || target.list == null) return List.of();
		List<ProjectionMarker.Row> rows = new ArrayList<>();
		for (var item : target.list)
			if (item != null && item.file != null && HashUtils.isSha1(item.sha1) && item.size >= 0) rows.add(new ProjectionMarker.Row(item.file, item.sha1, item.size));
		return rows;
	}

	static void deleteEmptyActiveDirectory(ClientStorage storage) throws IOException {
		Path active = storage.activeDirectory();
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) return;
		try (var entries = Files.list(active)) {
			if (entries.findAny().isPresent()) return;
		}
		Files.delete(active);
		FileTrees.forceDirectory(active.getParent());
	}

	private record Observation(Map<String, Observed> files, Map<String, Path> others, Map<String, Path> directories) {}

	private record Observed(Path path, FileCache.StatSnapshot snapshot) {}

	private Observation observe() throws IOException {
		Path active = storage.activeDirectory();
		Map<String, Observed> files = new LinkedHashMap<>();
		Map<String, Path> others = new LinkedHashMap<>();
		Map<String, Path> directories = new LinkedHashMap<>();
		if (!Files.exists(active, LinkOption.NOFOLLOW_LINKS)) return new Observation(files, others, directories);
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Active client projection is not a directory: " + active);
		if (FileTrees.isRedirectingLink(active)) throw new IOException("Active client projection is a symbolic link: " + active);
		FileCache.walkTree(active, new FileCache.TreeVisitor() {
			@Override
			public void directory(Path directory) {
				directories.put(relative(active, directory), directory);
			}

			@Override
			public void regularFile(Path file, FileCache.StatSnapshot snapshot) {
				files.put(relative(active, file), new Observed(file, snapshot));
			}

			@Override
			public void other(Path path, FileCache.StatSnapshot snapshot) throws IOException {
				// A junction is a directory to Java and a walk would descend into its target; refuse before that,
				// so no external file can enter the observation and be planned as a removal.
				if (snapshot != null && snapshot.junction()) throw new IOException("Active client projection contains a symbolic link: " + path);
				others.put(relative(active, path), path);
			}
		});
		return new Observation(files, others, directories);
	}

	private static String relative(Path root, Path path) {
		StringBuilder relative = new StringBuilder();
		for (Path element : root.relativize(path)) {
			if (!relative.isEmpty()) relative.append('/');
			relative.append(element);
		}
		return relative.toString();
	}

	/** Removals and prunes are the walked paths themselves, never re-resolved names, so a link is removed as itself; junk goes best effort. */
	private record Work(List<Path> removals, List<Path> junk, List<Path> prunes, List<Path> junkPrunes, List<ProjectionMarker.Row> installs, Set<String> absentInstalls) {
		boolean isEmpty() {
			return removals.isEmpty() && prunes.isEmpty() && installs.isEmpty();
		}
	}

	private Work plan(Observation observed, List<ProjectionMarker.Row> target) throws IOException {
		Map<String, ProjectionMarker.Row> wanted = new LinkedHashMap<>();
		Set<String> neededDirectories = new HashSet<>();
		for (ProjectionMarker.Row row : target) {
			wanted.put(row.path(), row);
			markAncestors(row.path(), neededDirectories);
		}
		List<Path> removals = new ArrayList<>();
		List<Path> junk = new ArrayList<>();
		Set<String> substantive = new HashSet<>();
		for (var other : observed.others().entrySet()) {
			removals.add(other.getValue());
			markAncestors(other.getKey(), substantive);
		}
		for (var file : observed.files().entrySet()) {
			if (wanted.containsKey(file.getKey())) {
				markAncestors(file.getKey(), substantive);
				continue;
			}
			if (ProjectionJunk.isJunk(file.getKey())) {
				junk.add(file.getValue().path());
				continue;
			}
			removals.add(file.getValue().path());
			markAncestors(file.getKey(), substantive);
		}
		List<Path> prunes = new ArrayList<>();
		List<Path> junkPrunes = new ArrayList<>();
		observed.directories().entrySet().stream().filter(directory -> !neededDirectories.contains(directory.getKey()))
				.sorted(Comparator.comparing((Map.Entry<String, Path> directory) -> directory.getKey().length()).reversed())
				.forEach(directory -> (substantive.contains(directory.getKey()) ? prunes : junkPrunes).add(directory.getValue()));
		List<ProjectionMarker.Row> installs = new ArrayList<>();
		Set<String> absentInstalls = new HashSet<>();
		for (ProjectionMarker.Row row : wanted.values()) {
			Observed current = observed.files().get(row.path());
			if (current == null || !isObject(current, row)) {
				installs.add(row);
				if (current == null) absentInstalls.add(row.path());
			}
		}
		for (ProjectionMarker.Row row : installs)
			if (observed.directories().containsKey(row.path()) && !substantive.contains(row.path())) {
				Path directory = observed.directories().get(row.path());
				junkPrunes.remove(directory);
				if (!prunes.contains(directory)) prunes.add(directory);
			}
		return new Work(removals, junk, prunes, junkPrunes, installs, absentInstalls);
	}

	private static void markAncestors(String path, Set<String> directories) {
		for (String parent = parentOf(path); parent != null; parent = parentOf(parent)) directories.add(parent);
	}

	private static String parentOf(String path) {
		int slash = path.lastIndexOf('/');
		return slash < 0 ? null : path.substring(0, slash);
	}

	private boolean isObject(Observed current, ProjectionMarker.Row row) {
		FileCache.StatSnapshot snapshot = current.snapshot();
		if (snapshot.size() != row.size()) return false;
		if (cache.matchesImmutableCachedOnly(current.path(), row.size(), row.sha1(), snapshot)) return true;
		Object key = fileKeyOf(current);
		if (key != null && key.equals(objectKey(row.sha1()))) {
			cache.seedImmutable(current.path(), snapshot, row.sha1());
			return true;
		}
		return FileIntegrity.matchesObject(current.path(), snapshot, storage.objectFile(row.sha1()), row.size(), row.sha1(), cache);
	}

	private Object fileKeyOf(Observed current) {
		if (current.snapshot().fileKey() != null) return current.snapshot().fileKey();
		// Windows BasicFileAttributes.fileKey() is always null; FileCache.statSnapshot uses WindowsFileStat for the real NTFS volume:index key.
		try {
			return FileCache.statSnapshot(current.path()).fileKey();
		} catch (IOException e) {
			return null;
		}
	}

	private Object objectKey(String sha1) {
		return objectKeys.computeIfAbsent(sha1, hash -> {
			try {
				FileCache.StatSnapshot snapshot = FileCache.statSnapshot(storage.objectFile(hash));
				return snapshot.isTrackedRegularFile() ? snapshot.fileKey() : null;
			} catch (IOException e) {
				return null;
			}
		});
	}

	/**
	 * The complete tree active/ held before the first write (V1): hints answer by identity before any hash, a file whose
	 * bytes no object holds is acquired first so the restore can put it back, and a link or special file has no row.
	 */
	private List<ProjectionMarker.Row> fallback(Observation observed, Map<String, String> hints, Set<String> acquired) throws IOException {
		List<ProjectionMarker.Row> rows = new ArrayList<>();
		Map<Path, ProjectionMarker.Row> acquisitions = new LinkedHashMap<>();
		for (Map.Entry<String, Observed> entry : observed.files().entrySet()) {
			Observed current = entry.getValue();
			if (ProjectionJunk.isJunk(entry.getKey())) continue;
			if (!isLogicalName(entry.getKey())) {
				LOGGER.warn("Not keeping {} in the projection fallback: its name is no pack path", current.path());
				continue;
			}
			long size = current.snapshot().size();
			String hint = hints.get(entry.getKey());
			ProjectionMarker.Row row;
			if (HashUtils.isSha1(hint) && isObject(current, new ProjectionMarker.Row(entry.getKey(), hint, size))) {
				row = new ProjectionMarker.Row(entry.getKey(), hint, size);
				if (!isObjectInode(current, row) && !FileIntegrity.matchesNamed(storage.objectFile(row.sha1()), size, row.sha1(), cache)) acquisitions.put(current.path(), row);
			} else {
				String hash = HashUtils.normalizeSha1(cache.getOrComputeHash(current.path()));
				row = new ProjectionMarker.Row(entry.getKey(), hash, size);
				if (!FileIntegrity.matchesNamed(storage.objectFile(hash), size, hash, cache)) acquisitions.put(current.path(), row);
			}
			rows.add(row);
		}
		if (acquisitions.isEmpty()) return rows;
		for (ProjectionMarker.Row row : acquisitions.values()) acquired.add(row.sha1());
		ClientObjectStore.publishOwnership(storage, acquired);
		writes.acquiring(Set.copyOf(acquired));
		for (Map.Entry<Path, ProjectionMarker.Row> acquisition : acquisitions.entrySet()) {
			ProjectionMarker.Row row = acquisition.getValue();
			Path object = storage.objectFile(row.sha1());
			if (!FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache)) VerifiedFileTransfer.copyAtomicImmutable(acquisition.getKey(), object, row.size(), row.sha1(), cache);
		}
		return rows;
	}

	private boolean isObjectInode(Observed current, ProjectionMarker.Row row) {
		Object key = fileKeyOf(current);
		return key != null && key.equals(objectKey(row.sha1()));
	}

	private static boolean isLogicalName(String relative) {
		try {
			return LogicalPath.normalize(relative).equals(relative);
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	private Result execute(Work work, boolean keepUnknown) throws IOException {
		Path active = storage.activeDirectory();
		Set<Path> touched = new LinkedHashSet<>();
		List<Held> held = new ArrayList<>();
		List<Held> stuck = new ArrayList<>();
		Map<Path, String> installed = new LinkedHashMap<>();
		Map<Path, FileCache.FileFingerprint> fingerprints = new LinkedHashMap<>();
		Set<Path> absentTargets = new LinkedHashSet<>();
		List<Path> kept = new ArrayList<>();
		for (Path path : work.removals()) {
			try {
				writes.beforeWrite(path);
				if (keepUnknown) keep(path, kept);
				removeProjectionFile(path);
				touched.add(path.getParent());
			} catch (IOException e) {
				if (!StorageConditions.isLockFailure(e)) throw e;
				held.add(new Held(path, e));
			}
		}
		for (Path junk : work.junk()) {
			try {
				Files.deleteIfExists(junk);
				touched.add(junk.getParent());
			} catch (IOException e) {
				LOGGER.debug("Leaving {} in the projection: it is no pack content and cannot be removed now", junk, e);
			}
		}
		for (Path directory : work.junkPrunes()) {
			try {
				if (Files.deleteIfExists(directory)) touched.add(directory.getParent());
			} catch (IOException e) {
				LOGGER.debug("Leaving {} in the projection: only junk is left in it", directory, e);
			}
		}
		for (Path directory : work.prunes()) {
			if (heldBeneath(held, directory)) continue;
			writes.beforeWrite(directory);
			try {
				Files.deleteIfExists(directory);
				touched.add(directory.getParent());
			} catch (DirectoryNotEmptyException e) {
				stuck.add(new Held(directory, e));
			}
		}
		executeInstalls(work.installs(), active, touched, held, stuck, installed, fingerprints, absentTargets, kept, keepUnknown, work.absentInstalls());
		try {
			cache.overwriteCacheBatch(installed, fingerprints, absentTargets);
		} catch (IOException batchFailure) {
			for (Map.Entry<Path, String> entry : installed.entrySet()) cache.overwriteCache(entry.getKey(), entry.getValue());
		}
		for (Path directory : touched) {
			FileTrees.forceDirectory(directory);
			writes.forced(directory);
		}
		if (!kept.isEmpty()) {
			LOGGER.warn("{} files the store held no copy of were kept in {} before the projection replaced them", kept.size(), storage.recoveredDirectory());
		}
		return new Result(!touched.isEmpty(), List.copyOf(held));
	}

	/** Lands every install in plan order whatever the width, so the cache batch, first failure and held report match the sequential loop. */
	private void executeInstalls(List<ProjectionMarker.Row> installs, Path active, Set<Path> touched, List<Held> held, List<Held> stuck,
			Map<Path, String> installed, Map<Path, FileCache.FileFingerprint> fingerprints, Set<Path> absentTargets, List<Path> kept, boolean keepUnknown,
			Set<String> absentInstalls) throws IOException {
		if (!parallelInstalls(keepUnknown) || installs.size() < 2) {
			for (ProjectionMarker.Row row : installs) {
				InstallOutcome outcome = installOne(row, active, held, stuck, keepUnknown, kept, absentInstalls.contains(row.path()));
				touched.addAll(outcome.touched());
				if (outcome.failure() != null) throw outcome.failure();
				if (outcome.held() != null) held.add(outcome.held());
				else mergeInstall(outcome, touched, installed, fingerprints, absentTargets);
			}
			return;
		}
		installParallel(installs, active, touched, held, stuck, installed, fingerprints, absentTargets, absentInstalls);
	}

	private void installParallel(List<ProjectionMarker.Row> installs, Path active, Set<Path> touched, List<Held> held, List<Held> stuck,
			Map<Path, String> installed, Map<Path, FileCache.FileFingerprint> fingerprints, Set<Path> absentTargets, Set<String> absentInstalls)
			throws IOException {
		// V5: create every install's parent on this thread before a worker can race it. ensuredDirectories names a
		// directory before creating it, so a worker that lost that race would skip creation and let linkAtomicResult
		// build the chain, outside this run's forced set. A blocked target creates nothing: its held path may be a file
		// standing where a directory would go. Lock failures here stay held (V4), just like the sequential loop.
		for (ProjectionMarker.Row row : installs) {
			Path target = resolveUnchecked(active, row.path());
			if (target == null || blocker(held, stuck, target) != null) continue;
			Path parent = target.getParent();
			if (parent == null || !ensuredDirectories.add(parent)) continue;
			try {
				createDirectories(parent, touched);
			} catch (IOException e) {
				ensuredDirectories.remove(parent);
				if (!StorageConditions.isLockFailure(e, row.size())) throw StorageConditions.classified(e, row.size());
				held.add(new Held(parent, e));
			}
		}
		List<Held> fixedHeld = List.copyOf(held);
		List<Held> fixedStuck = List.copyOf(stuck);
		AtomicBoolean abort = new AtomicBoolean();
		List<InstallOutcome> outcomes = BoundedFanOut.map("AutoModpackProjectionInstall", Math.min(MAX_INSTALL_WORKERS, Runtime.getRuntime().availableProcessors()), installs, row -> {
			if (abort.get()) return null;
			InstallOutcome outcome = installOne(row, active, fixedHeld, fixedStuck, false, List.of(), absentInstalls.contains(row.path()));
			if (outcome.failure() != null) abort.set(true);
			return outcome;
		});
		for (InstallOutcome outcome : outcomes) if (outcome != null && outcome.failure() != null) throw outcome.failure();
		for (InstallOutcome outcome : outcomes) {
			if (outcome == null) continue;
			if (outcome.held() != null) {
				held.add(outcome.held());
				continue;
			}
			mergeInstall(outcome, touched, installed, fingerprints, absentTargets);
		}
	}

	private static void mergeInstall(InstallOutcome outcome, Set<Path> touched, Map<Path, String> installed, Map<Path, FileCache.FileFingerprint> fingerprints,
			Set<Path> absentTargets) {
		touched.addAll(outcome.touched());
		installed.put(outcome.target(), outcome.sha1());
		if (outcome.fingerprint() != null) fingerprints.put(outcome.target(), outcome.fingerprint());
		if (outcome.absent()) absentTargets.add(outcome.target());
	}

	private InstallOutcome installOne(ProjectionMarker.Row row, Path active, List<Held> held, List<Held> stuck, boolean keepUnknown, List<Path> kept, boolean absent) {
		Path target = resolveUnchecked(active, row.path());
		if (target == null)
			return new InstallOutcome(active, row.sha1(), null, new IOException("Projection path escapes the active directory: " + row.path()), List.of(), null, absent);
		Held blocker = blocker(held, stuck, target);
		if (blocker != null) return new InstallOutcome(target, row.sha1(), new Held(target, blocker.cause()), null, List.of(), null, absent);
		List<Path> taskTouched = new ArrayList<>(2);
		try {
			writes.beforeWrite(target);
			if (keepUnknown) keep(target, kept);
			FileCache.FileFingerprint fingerprint = install(target, row, taskTouched, absent);
			taskTouched.add(target.getParent());
			return new InstallOutcome(target, row.sha1(), null, null, taskTouched, fingerprint, absent);
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e, row.size()))
				return new InstallOutcome(target, row.sha1(), null, StorageConditions.classified(e, row.size()), taskTouched, null, absent);
			return new InstallOutcome(target, row.sha1(), new Held(target, e), null, taskTouched, null, absent);
		}
	}

	private static Path resolveUnchecked(Path active, String relative) {
		try {
			return resolve(active, relative);
		} catch (IOException e) {
			return null;
		}
	}

	private record InstallOutcome(Path target, String sha1, Held held, IOException failure, List<Path> touched, FileCache.FileFingerprint fingerprint, boolean absent) {}
	private boolean parallelInstalls(boolean keepUnknown) {
		if (keepUnknown || !writes.parallelSafe()) return false;
		if (Runtime.getRuntime().availableProcessors() < 2) return false;
		try {
			FileStore data = ForceProfile.storeOf(storage.stagingDirectory());
			FileStore projection = ForceProfile.storeOf(storage.gameDirectory());
			if (!data.equals(projection)) return false;
			return ForceProfile.isNotRotationalStore(storage.stagingDirectory());
		} catch (IOException | RuntimeException e) {
			return false;
		}
	}

	private static Held blocker(List<Held> held, List<Held> stuck, Path target) {
		for (Held entry : held)
			if (!entry.path().equals(target) && (entry.path().startsWith(target) || target.startsWith(entry.path()))) return entry;
		for (Held entry : stuck)
			if (entry.path().equals(target) || target.startsWith(entry.path())) return entry;
		return null;
	}

	private static boolean heldBeneath(List<Held> held, Path path) {
		for (Held entry : held) if (entry.path().startsWith(path) && !entry.path().equals(path)) return true;
		return false;
	}

	/** A target under active/; lexical confinement suffices because the walk followed no link and every link found was removed before the first install. */
	private static Path resolve(Path active, String relative) throws IOException {
		Path resolved = active.resolve(LogicalPath.normalize(relative)).normalize();
		if (!resolved.startsWith(active) || resolved.equals(active)) throw new IOException("Projection path escapes the active directory: " + relative);
		return resolved;
	}

	/** Installs the object as its hard link or verified copy; a read-only target is unprotected and retried once, and the object it shared an inode with is protected again. */
	private FileCache.FileFingerprint install(Path target, ProjectionMarker.Row row, Collection<Path> touched, boolean knownAbsent) throws IOException {
		Path object = storage.objectFile(row.sha1());
		Path parent = target.getParent();
		if (parent != null && ensuredDirectories.add(parent)) createDirectories(parent, touched);
		try {
			return VerifiedFileTransfer.linkAtomicResult(object, target, row.size(), row.sha1(), cache, sources, knownAbsent).fingerprint();
		} catch (AccessDeniedException denied) {
			if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) throw denied;
			Path shared = unprotect(target);
			try {
				return VerifiedFileTransfer.linkAtomicResult(object, target, row.size(), row.sha1(), cache, sources, false).fingerprint();
			} finally {
				reprotect(shared);
			}
		}
	}

	private static void createDirectories(Path directory, Collection<Path> touched) throws IOException {
		List<Path> missing = new ArrayList<>();
		for (Path current = directory; current != null && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS); current = current.getParent()) missing.add(current);
		Files.createDirectories(directory);
		for (Path created : missing) if (created.getParent() != null) touched.add(created.getParent());
	}

	private void removeProjectionFile(Path path) throws IOException {
		try {
			Files.deleteIfExists(path);
		} catch (AccessDeniedException denied) {
			if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw denied;
			Path shared = unprotect(path);
			try {
				Files.deleteIfExists(path);
			} finally {
				reprotect(shared);
			}
		}
	}

	/** Protection is per inode: clearing it on a hard link clears it on the object, so the shared object is named for reprotect. */
	private Path unprotect(Path path) throws IOException {
		String hash = cache.getHashOrNull(path);
		Path object = HashUtils.isSha1(hash) ? storage.objectFile(HashUtils.normalizeSha1(hash)) : null;
		Path shared = object != null && FileIntegrity.sameInode(path, object) ? object : null;
		ImmutableFiles.unprotect(path);
		return shared;
	}

	private static void reprotect(Path object) throws IOException {
		if (object != null && Files.isRegularFile(object, LinkOption.NOFOLLOW_LINKS)) ImmutableFiles.protect(object);
	}
}
