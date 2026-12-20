package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * Converges {@code client/active/} onto the plan's target tree in place. A commit does not build a second tree and swap
 * directories: it removes what the target no longer names, prunes directories it no longer needs, and links the missing
 * rows from CAS, so a one-mod update touches one file instead of 482. The walk and the diff are one pass, unchanged
 * rows are never opened, written, or rehashed, and every mutation is idempotent so a replay from any crash point finishes
 * the same target.
 *
 * <p>
 * Removals run before prunes, and prunes before installs, so a case-only rename or a file-to-directory transition never
 * collides and an old and a new jar never coexist at one path. A path another process holds is reported as
 * {@link Held} and the remaining paths still converge. {@code update-transaction.json} is the only durable gate: it is
 * written before this class runs and retired only after the whole target landed, so a loader never scans a tree a
 * pending recovery still owns.
 */
final class ActiveProjection {
	private static final Logger LOGGER = LogManager.getLogger(ActiveProjection.class);
	// Receipt: the same two workers the live installs and the old deferred publication path use. Windows copies real
	// bytes and gets slower past two; the reflink gain past two is under 100 ms.
	private static final int INSTALL_WORKERS = 2;
	// A pool costs more than it saves on the routine one-mod change.
	private static final int PARALLEL_INSTALL_MIN_ROWS = 8;

	/** One file of the target tree: the CAS object to link and the path it takes. */
	record Row(String path, String sha1, long size) {
		Row {
			path = LogicalPath.normalize(path);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid projection row hash for " + path);
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative projection row size for " + path);
		}
	}

	/** One path this convergence could not mutate, with the lock the operating system reported. */
	record Held(Path path, IOException cause) {}

	record Result(boolean changed, List<Held> held) {
		Result {
			held = List.copyOf(held);
		}

		boolean converged() {
			return held.isEmpty();
		}
	}

	/** One targeted repair edit on {@code active/}: a delete ({@code row == null}) or an install ({@code row != null}). */
	record TargetedEdit(String path, Path destination, Row row) {}

	/** Callbacks for {@link #applyTargeted} so repair records proofs, probes, and scanned-mod changes. */
	interface TargetedHooks {
		default void beforeEdit(TargetedEdit edit) {}

		default void beforeWrite(Path target) throws IOException {}

		default void afterRemoval(TargetedEdit edit) throws IOException {}

		default void afterInstall(TargetedEdit edit) {}
	}

	/**
	 * Applies targeted deletes and installs to {@code active/} without walking the whole projection, sharing
	 * {@link #converge}'s shared-inode reseal, hard-link/copy install, batched directory fsync, and cache update.
	 */
	Result applyTargeted(List<TargetedEdit> edits, TargetedHooks hooks) throws IOException {
		Objects.requireNonNull(edits, "edits");
		Objects.requireNonNull(hooks, "hooks");
		Path active = storage.activeDirectory();
		boolean changed = false;
		List<Held> held = new ArrayList<>();
		Map<Path, IOException> heldPaths = new LinkedHashMap<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		Map<Path, String> hashes = new LinkedHashMap<>();
		Map<Path, FileCache.FileFingerprint> fingerprints = new HashMap<>();
		try {
			for (TargetedEdit edit : edits) {
				hooks.beforeEdit(edit);
				Path target = edit.destination();
				Row row = edit.row();
				try {
					if (row == null) {
						hooks.beforeWrite(target);
						FileCache.StatSnapshot snapshot = statIfExists(target);
						if (snapshot == null) continue;
						if (snapshot.isTrackedRegularFile()) deleteRegular(target, snapshot);
						else FileTrees.delete(target);
						FileTrees.pruneEmptyAncestors(target, active);
						if (target.getParent() != null) touchedDirectories.add(target.getParent());
						hooks.afterRemoval(edit);
						changed = true;
						continue;
					}
					Path object = storage.objectFile(row.sha1());
					FileCache.FileFingerprint objectFp = verifiedObjectFingerprint(object, row);
					if (objectFp == null) {
						throw new IOException("Required CAS object is missing or corrupt: " + row.sha1());
					}
					hooks.beforeWrite(target);
					FileCache.StatSnapshot existing = statIfExists(target);
					if (existing != null) {
						if (existing.isTrackedRegularFile()) deleteRegular(target, existing);
						else FileTrees.delete(target);
					}
					if (!createParents(target, active, touchedDirectories, held, heldPaths)) continue;
					InstallOutcome outcome = installOne(
							new Install(row, target), Hooks.NONE, HARD_LINK, Map.of(row.sha1(), objectFp));
					if (outcome.held() != null) {
						recordHeld(held, heldPaths, outcome.destination(), outcome.held());
						continue;
					}
					if (outcome.parent() != null) touchedDirectories.add(outcome.parent());
					hashes.put(outcome.destination(), row.sha1());
					if (outcome.fingerprint() != null) fingerprints.put(outcome.destination(), outcome.fingerprint());
					hooks.afterInstall(edit);
					changed = true;
				} catch (IOException e) {
					long required = row == null ? 0 : Math.max(0, row.size());
					if (!StorageConditions.isLockFailure(e, required)) throw StorageConditions.classified(e, required);
					recordHeld(held, heldPaths, target, e);
				}
			}
		} finally {
			if (!hashes.isEmpty()) {
				try {
					cache.overwriteCacheBatch(hashes, fingerprints, Set.of());
				} catch (IOException e) {
					LOGGER.warn(
							"Could not seed the file cache for the repaired client projection; the next read verifies it",
							e);
				}
			}
			for (Path directory : touchedDirectories) {
				if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
			}
		}
		return new Result(changed, held);
	}

	private static FileCache.StatSnapshot statIfExists(Path path) throws IOException {
		try {
			return FileCache.statSnapshot(path);
		} catch (NoSuchFileException ignored) {
			return null;
		}
	}

	/** The commit's test probe; one before each live projection mutation, and whether workers may call it concurrently. */
	interface Hooks {
		Hooks NONE = new Hooks() {
		};
		default void beforeWrite(Path target) throws IOException {}

		default boolean parallelSafe() {
			return false;
		}
	}

	/** One hard-link attempt; a store on another volume or a filesystem without links answers false. */
	@FunctionalInterface
	interface Linker {
		boolean link(Path link, Path source) throws IOException;
	}

	@FunctionalInterface
	interface LinkAction {
		void createLink(Path link, Path source) throws IOException;
	}

	static Linker hardLinker(LinkAction createLink) {
		return (link, source) -> {
			try {
				createLink.createLink(link, source);
				return true;
			} catch (UnsupportedOperationException | FileSystemException refused) {
				// Fall back to copy on any link refusal; the copy path surfaces genuine locks and storage errors itself
				// instead of misclassifying localized exFAT or cross-device refusals as held files.
				return false;
			}
		};
	}

	private static final Linker HARD_LINK = (
			link,
			source) -> DurableFiles.tryHardLink(link, source) == DurableFiles.LinkOutcome.LINKED;

	/**
	 * Test seam: whether deleting a projection file restores the seal on the CAS inode it shares. Only NTFS shares the
	 * DOS read-only flag through a name, so a unit test forces this on POSIX to prove the per-file reseal.
	 */
	static volatile boolean resealSharedObjectsOnDelete = PlatformUtils
			.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS;

	private record Observed(Path path, String relative, FileCache.StatSnapshot snapshot) {}
	private record Removal(Path path, String relative, FileCache.StatSnapshot snapshot, boolean junk) {}
	private record Install(Row row, Path destination) {}
	private record InstallOutcome(
			Row row,
			Path destination,
			Path parent,
			FileCache.FileFingerprint fingerprint,
			IOException held) {}

	private final ClientStorage storage;
	private final FileCache cache;
	private final ValidatedSources sources;

	ActiveProjection(ClientStorage storage, FileCache cache, ValidatedSources sources) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.cache = Objects.requireNonNull(cache, "cache");
		this.sources = sources;
	}

	/** Whether {@code active/} already holds the exact target tree, so a plan with no projection work needs no walk. */
	static boolean matchesActive(ClientStorage storage, List<Row> target, FileCache cache) throws IOException {
		Path active = storage.activeDirectory();
		if (target.isEmpty()) return !Files.exists(active, LinkOption.NOFOLLOW_LINKS);
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active)) return false;
		Map<String, Row> expected = rowsByPath(target);
		Set<String> expectedDirectories = targetDirectories(active, expected.values());
		boolean[] matched = {true};
		int[] count = {0};
		FileCache.walkTree(active, new FileCache.TreeVisitor() {
			@Override
			public void directory(Path directory) {
				if (!matched[0]) return;
				if (!expectedDirectories.contains(relativePath(active, directory))) matched[0] = false;
			}

			@Override
			public void regularFile(Path file, FileCache.StatSnapshot snapshot) {
				if (!matched[0]) return;
				if (snapshot == null || !snapshot.isTrackedRegularFile() || snapshot.isRedirectingLink()) {
					matched[0] = false;
					return;
				}
				String relative = LogicalPath.normalize(active.relativize(file).toString());
				Row row = expected.get(relative);
				if (row == null || snapshot.size() != row.size() || !FileIntegrity
						.matchesObject(file, snapshot, storage.objectFile(row.sha1()), row.size(), row.sha1(), cache)) {
					matched[0] = false;
					return;
				}
				count[0]++;
			}

			@Override
			public void other(Path path, FileCache.StatSnapshot snapshot) {
				matched[0] = false;
			}
		});
		return matched[0] && count[0] == expected.size();
	}

	/**
	 * Converges the live tree onto {@code target} with removals first, then prunes, then installs. Every lock failure is
	 * reported and the remaining paths still run; an install at or beneath a held path is reported without attempting it.
	 */
	Result converge(List<Row> target, Hooks hooks) throws IOException {
		return converge(target, hooks, HARD_LINK);
	}

	Result converge(List<Row> target, Hooks hooks, Linker linker) throws IOException {
		Objects.requireNonNull(target, "target");
		Objects.requireNonNull(hooks, "hooks");
		Objects.requireNonNull(linker, "linker");
		Path active = storage.activeDirectory();
		Map<String, Row> expected = rowsByPath(target);
		List<Row> rows = List.copyOf(expected.values());
		for (Row row : rows) {
			Path destination = active.resolve(row.path()).normalize();
			if (!destination.startsWith(active) || destination.equals(active)) {
				throw new IOException("Projection path escapes the active directory: " + row.path());
			}
			OsPaths.requirePublishableFile(destination);
		}
		Path client = active.getParent();
		boolean changed = false;
		List<Held> held = new ArrayList<>();
		Map<Path, IOException> heldPaths = new LinkedHashMap<>();
		Set<Path> touchedDirectories = new LinkedHashSet<>();
		if (client != null) Files.createDirectories(client);
		if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)
				&& (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active))) {
			try {
				ImmutableFiles.deleteIfExists(active);
				changed = true;
				if (client != null) touchedDirectories.add(client);
			} catch (IOException e) {
				if (!StorageConditions.isLockFailure(e)) throw e;
				recordHeld(held, heldPaths, active, e);
			}
		}
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) {
			if (heldPaths.containsKey(active)) {
				for (Row row : rows) {
					recordHeld(held, heldPaths, active.resolve(row.path()).normalize(), heldPaths.get(active));
				}
				return new Result(changed, held);
			}
			if (rows.isEmpty()) return new Result(changed, held);
			FileTrees.createManagedDirectory(active, "client active projection");
			changed = true;
			if (client != null) touchedDirectories.add(client);
		}
		List<Observed> files = new ArrayList<>();
		List<Path> otherEntries = new ArrayList<>();
		Set<Path> directories = new LinkedHashSet<>();
		FileCache.walkTree(active, new FileCache.TreeVisitor() {
			@Override
			public void directory(Path directory) {
				directories.add(directory);
			}

			@Override
			public void regularFile(Path file, FileCache.StatSnapshot snapshot) {
				files.add(new Observed(file, LogicalPath.normalize(active.relativize(file).toString()), snapshot));
			}

			@Override
			public void other(Path path, FileCache.StatSnapshot snapshot) {
				otherEntries.add(path);
			}
		});
		files.sort(Comparator.comparing(Observed::relative));
		Set<String> converged = new HashSet<>();
		List<Removal> removals = new ArrayList<>();
		for (Observed observed : files) {
			Row row = expected.get(observed.relative());
			if (row != null && row.size() == observed.snapshot().size()
					&& FileIntegrity.matchesObject(
							observed.path(), observed.snapshot(), storage.objectFile(row.sha1()), row.size(),
							row.sha1(), cache)) {
				converged.add(observed.relative());
			} else {
				boolean junk = row == null && isJunk(observed.path());
				removals.add(new Removal(observed.path(), observed.relative(), observed.snapshot(), junk));
			}
		}
		for (Path other : otherEntries) {
			String relative = relativePath(active, other);
			removals.add(new Removal(other, relative, null, !expected.containsKey(relative) && isJunk(other)));
		}
		removals.sort(Comparator.comparing(Removal::relative));
		// Verify and promote any missing CAS objects before removals run, so a live copy in active/ can still be
		// recovered into CAS before the old path is deleted.
		Map<String, FileCache.FileFingerprint> objectFingerprints = new HashMap<>();
		for (Row row : rows) {
			if (converged.contains(row.path())) continue;
			if (!objectFingerprints.containsKey(row.sha1())) {
				objectFingerprints.put(row.sha1(), ensureObject(row));
			}
		}
		changed |= removeAll(removals, hooks, held, heldPaths, touchedDirectories);
		changed |= pruneDirectories(active, directories, expected.values(), held, heldPaths, touchedDirectories);
		List<Install> installs = new ArrayList<>();
		for (Row row : rows) {
			if (converged.contains(row.path())) continue;
			Path destination = active.resolve(row.path()).normalize();
			IOException heldCause = heldCause(destination, heldPaths);
			if (heldCause != null) {
				recordHeld(held, heldPaths, destination, heldCause);
				continue;
			}
			installs.add(new Install(row, destination));
		}
		if (!installs.isEmpty()) {
			List<Install> runnable = new ArrayList<>(installs.size());
			for (Install install : installs) {
				if (createParents(install.destination(), active, touchedDirectories, held, heldPaths)) {
					runnable.add(install);
				}
			}
			changed |= installAll(
					runnable, hooks, linker, objectFingerprints, held, heldPaths, touchedDirectories, client);
		}
		for (Path directory : touchedDirectories) {
			if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
		}
		if (rows.isEmpty()) changed |= deleteEmpty(active, held, heldPaths, touchedDirectories);
		return new Result(changed, held);
	}

	private static Map<String, Row> rowsByPath(List<Row> target) {
		Map<String, Row> expected = new TreeMap<>();
		for (Row row : target) {
			Row previous = expected.put(row.path(), row);
			if (previous != null) throw new IllegalArgumentException("Duplicate projection row for " + row.path());
		}
		return expected;
	}

	private boolean removeAll(
			List<Removal> removals,
			Hooks hooks,
			List<Held> held,
			Map<Path, IOException> heldPaths,
			Set<Path> touchedDirectories) throws IOException {
		boolean changed = false;
		for (Removal removal : removals) {
			Path path = removal.path();
			if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
			if (removal.junk()) {
				removeJunk(path);
				continue;
			}
			try {
				hooks.beforeWrite(path);
				if (removal.snapshot() != null && removal.snapshot().isTrackedRegularFile()) {
					deleteRegular(path, removal.snapshot());
				} else {
					FileTrees.delete(path);
				}
				changed = true;
				if (path.getParent() != null) touchedDirectories.add(path.getParent());
			} catch (IOException e) {
				if (!StorageConditions.isLockFailure(e)) throw e;
				recordHeld(held, heldPaths, path, e);
			}
		}
		return changed;
	}

	private static void removeJunk(Path path) {
		try {
			FileTrees.delete(path);
		} catch (IOException ignored) {
			// Junk never blocks convergence and never creates work of its own.
		}
	}

	private void deleteRegular(Path file, FileCache.StatSnapshot snapshot) throws IOException {
		if (!resealSharedObjectsOnDelete) {
			ImmutableFiles.deleteIfExists(file);
			return;
		}
		Path object = sharedObject(file, snapshot);
		ImmutableFiles.deleteIfExists(file);
		if (object == null) return;
		try {
			ImmutableFiles.protect(object);
		} catch (IOException e) {
			LOGGER.warn("Could not restore the read-only seal on store object {} after deleting {}", object, file, e);
		}
	}

	/** The CAS object and projection file share an inode; resolved from the immutable cache, never from new work. */
	private Path sharedObject(Path file, FileCache.StatSnapshot snapshot) {
		String hash = cache.getImmutableHashCachedOnly(file, snapshot);
		if (hash == null) hash = HashUtils.getHash(file);
		if (!HashUtils.isSha1(hash)) return null;
		Path object = storage.objectFile(HashUtils.normalizeSha1(hash));
		return FileIntegrity.sameInode(file, snapshot, object) ? object : null;
	}

	private static boolean pruneDirectories(
			Path active,
			Set<Path> directories,
			Iterable<Row> target,
			List<Held> held,
			Map<Path, IOException> heldPaths,
			Set<Path> touchedDirectories) throws IOException {
		Set<String> required = targetDirectories(active, target);
		List<Path> prunable = directories.stream()
				.filter(directory -> !required.contains(relativePath(active, directory)))
				.sorted(Comparator.comparingInt(Path::getNameCount).reversed().thenComparing(Path::toString))
				.toList();
		boolean changed = false;
		for (Path directory : prunable) {
			if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
			if (containsHeldPath(directory, heldPaths)) continue;
			try {
				Files.delete(directory);
				changed = true;
				if (directory.getParent() != null) touchedDirectories.add(directory.getParent());
			} catch (DirectoryNotEmptyException ignored) {
				// Best-effort junk or a concurrent entry kept the directory non-empty; never recursively delete it.
			} catch (IOException e) {
				if (!StorageConditions.isLockFailure(e)) throw e;
				recordHeld(held, heldPaths, directory, e);
			}
		}
		return changed;
	}

	/** A directory that still owns a held path is never deleted recursively, so the held bytes stay for the next pass. */
	private static boolean containsHeldPath(Path directory, Map<Path, IOException> heldPaths) {
		for (Path held : heldPaths.keySet()) {
			if (held.equals(directory) || held.startsWith(directory)) return true;
		}
		return false;
	}

	/**
	 * Logical relative names, compared exactly: Windows {@link Path} equality ignores case, which would keep an old
	 * {@code mods/} alive as the target's {@code Mods/} and land a case-only rename inside the stale name.
	 */
	private static Set<String> targetDirectories(Path active, Iterable<Row> rows) {
		Set<String> required = new HashSet<>();
		for (Row row : rows) {
			Path destination = active.resolve(row.path()).normalize();
			for (Path parent = destination.getParent(); parent != null && !parent.equals(active)
					&& parent.startsWith(active); parent = parent.getParent()) {
				required.add(relativePath(active, parent));
			}
		}
		return required;
	}

	/** Creates every missing parent of one install, recording the directories whose entries it changed. */
	private static boolean createParents(
			Path destination,
			Path active,
			Set<Path> touchedDirectories,
			List<Held> held,
			Map<Path, IOException> heldPaths) throws IOException {
		Path parent = destination.getParent();
		if (parent == null) throw new IOException("Projection target has no parent: " + destination);
		try {
			List<Path> missing = new ArrayList<>();
			for (Path directory = parent; directory != null && !directory.equals(active)
					&& directory.startsWith(active); directory = directory.getParent()) {
				if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) missing.add(directory);
			}
			if (missing.isEmpty()) return true;
			Files.createDirectories(parent);
			for (Path directory : missing) {
				if (directory.getParent() != null) touchedDirectories.add(directory.getParent());
			}
			touchedDirectories.add(active);
			return true;
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e)) throw e;
			recordHeld(held, heldPaths, destination, e);
			return false;
		}
	}

	private boolean installAll(
			List<Install> installs,
			Hooks hooks,
			Linker linker,
			Map<String, FileCache.FileFingerprint> objectFingerprints,
			List<Held> held,
			Map<Path, IOException> heldPaths,
			Set<Path> touchedDirectories,
			Path client) throws IOException {
		if (installs.isEmpty()) return false;
		List<InstallOutcome> outcomes;
		if (parallelInstalls(installs.size(), hooks)) {
			outcomes = BoundedFanOut.map(
					"AutoModpackProjection", Math.min(INSTALL_WORKERS, Runtime.getRuntime().availableProcessors()),
					installs, install -> installOne(install, hooks, linker, objectFingerprints));
		} else {
			outcomes = new ArrayList<>(installs.size());
			for (Install install : installs) outcomes.add(installOne(install, hooks, linker, objectFingerprints));
		}
		Map<Path, String> hashes = new LinkedHashMap<>(outcomes.size());
		Map<Path, FileCache.FileFingerprint> fingerprints = new HashMap<>();
		for (InstallOutcome outcome : outcomes) {
			if (outcome.held() != null) {
				recordHeld(held, heldPaths, outcome.destination(), outcome.held());
				continue;
			}
			if (outcome.parent() != null) touchedDirectories.add(outcome.parent());
			hashes.put(outcome.destination(), outcome.row().sha1());
			if (outcome.fingerprint() != null) fingerprints.put(outcome.destination(), outcome.fingerprint());
		}
		if (hashes.isEmpty()) return false;
		if (client != null) touchedDirectories.add(client);
		try {
			cache.overwriteCacheBatch(hashes, fingerprints, Set.of());
		} catch (IOException e) {
			LOGGER.warn("Could not seed the file cache for the client projection; the next read verifies it", e);
		}
		return true;
	}

	private InstallOutcome installOne(
			Install install,
			Hooks hooks,
			Linker linker,
			Map<String, FileCache.FileFingerprint> objectFingerprints) throws IOException {
		Row row = install.row();
		Path destination = install.destination();
		try {
			hooks.beforeWrite(destination);
			Path object = storage.objectFile(row.sha1());
			FileCache.FileFingerprint fingerprint;
			if (linker.link(destination, object)) {
				ImmutableFiles.protect(destination);
				fingerprint = objectFingerprints.get(row.sha1());
			} else {
				VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.publish(
						VerifiedFileTransfer.Request
								.of(
										object, destination, row.size(), row.sha1(), VerifiedFileTransfer.How.COPY,
										VerifiedFileTransfer.Collision.REPLACE,
										VerifiedFileTransfer.Protection.IMMUTABLE)
								.cache(cache)
								.sources(sources)
								.callerSha1(row.sha1())
								.targetKnownAbsent(true)
								.deferred());
				fingerprint = publication.fingerprint();
			}
			return new InstallOutcome(row, destination, destination.getParent(), fingerprint, null);
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e, row.size())) throw e;
			return new InstallOutcome(row, destination, destination.getParent(), null, e);
		}
	}

	private boolean parallelInstalls(int installs, Hooks hooks) {
		if (installs < PARALLEL_INSTALL_MIN_ROWS || !hooks.parallelSafe()) return false;
		if (Runtime.getRuntime().availableProcessors() < 2) return false;
		try {
			return ForceProfile.isNotRotationalStore(storage.clientDirectory());
		} catch (RuntimeException e) {
			return false;
		}
	}

	/**
	 * A target object the store already holds is the normal case. When it is missing but the live projection still holds
	 * exactly those bytes (a metadata-only advance after a manual copy), they are published into CAS first so the install
	 * links a real object instead of downloading what is already on disk.
	 */
	private FileCache.FileFingerprint ensureObject(Row row) throws IOException {
		Path object = storage.objectFile(row.sha1());
		FileCache.FileFingerprint verified = verifiedObjectFingerprint(object, row);
		if (verified != null) return verified;
		if (!ClientObjectStore
				.acquireVerified(
						object, row.sha1(), row.size(), List.of(storage.activePath(row.path())), cache,
						ClientObjectStore.CorruptObjectPolicy.KEEP)
				.missing()) {
			verified = verifiedObjectFingerprint(object, row);
			if (verified != null) return verified;
		}
		throw new IOException("Required CAS object is missing or corrupt: " + row.sha1());
	}

	private FileCache.FileFingerprint verifiedObjectFingerprint(Path object, Row row) {
		try {
			FileCache.StatSnapshot snapshot = FileCache.statSnapshot(object);
			if (FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache, snapshot)) {
				return snapshot.fingerprint();
			}
		} catch (IOException ignored) {
			// Missing or unreadable object; the caller promotes from the live tree or fails.
		}
		return null;
	}

	private static IOException heldCause(Path destination, Map<Path, IOException> heldPaths) {
		for (Map.Entry<Path, IOException> entry : heldPaths.entrySet()) {
			if (destination.equals(entry.getKey()) || destination.startsWith(entry.getKey())) return entry.getValue();
		}
		return null;
	}

	private static void recordHeld(List<Held> held, Map<Path, IOException> heldPaths, Path path, IOException cause) {
		if (heldPaths.putIfAbsent(path, cause) == null) held.add(new Held(path, cause));
	}

	private static boolean deleteEmpty(
			Path active,
			List<Held> held,
			Map<Path, IOException> heldPaths,
			Set<Path> touchedDirectories) throws IOException {
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active)) return false;
		try (Stream<Path> entries = Files.list(active)) {
			if (entries.findAny().isPresent()) return false;
		}
		try {
			Files.deleteIfExists(active);
			if (active.getParent() != null) {
				touchedDirectories.add(active.getParent());
				FileTrees.forceDirectory(active.getParent());
			}
			return true;
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e)) throw e;
			recordHeld(held, heldPaths, active, e);
			return false;
		}
	}

	private static String relativePath(Path active, Path path) {
		return LogicalPath.normalize(active.relativize(path).toString());
	}

	private static boolean isJunk(Path path) {
		Path name = path.getFileName();
		return name != null && ClientGenerationDiff.isJunkFileName(name.toString());
	}
}
