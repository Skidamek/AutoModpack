package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileSystemException;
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
import java.util.TreeMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileCache.StatSnapshot;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.fs.PathFold;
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

	/** One entry of the live tree; {@code snapshot} is null for anything but a regular file. */
	private record Observed(Path path, String relative, StatSnapshot snapshot) {}

	private record Installed(Row row, Path destination, FileCache.FileFingerprint fingerprint, IOException held) {}

	private final ClientStorage storage;
	private final FileCache cache;
	private final ValidatedSources sources;
	private final Path active;
	/** The paths this convergence could not mutate, with the first reason for each. */
	private final Map<Path, IOException> held = new LinkedHashMap<>();
	private final Set<Path> touchedDirectories = new LinkedHashSet<>();
	private final Map<String, FileCache.FileFingerprint> objectFingerprints = new HashMap<>();
	private boolean changed;

	ActiveProjection(ClientStorage storage, FileCache cache, ValidatedSources sources) {
		this.storage = Objects.requireNonNull(storage, "storage");
		this.cache = Objects.requireNonNull(cache, "cache");
		this.sources = sources;
		this.active = storage.activeDirectory();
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
			public void regularFile(Path file, StatSnapshot snapshot) {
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
			public void other(Path path, StatSnapshot snapshot) {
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
		return converge(target, null, hooks, HARD_LINK);
	}

	/** Converges only the files at {@code only} and leaves everything else in the tree alone; null converges all of it. */
	Result converge(List<Row> target, Collection<String> only, Hooks hooks) throws IOException {
		return converge(target, only, hooks, HARD_LINK);
	}

	Result converge(List<Row> target, Collection<String> only, Hooks hooks, Linker linker) throws IOException {
		held.clear();
		touchedDirectories.clear();
		objectFingerprints.clear();
		changed = false;
		Map<String, Row> expected = rowsByPath(target);
		for (Row row : expected.values()) {
			Path destination = destination(row);
			if (!destination.startsWith(active) || destination.equals(active)) {
				throw new IOException("Projection path escapes the active directory: " + row.path());
			}
			OsPaths.requirePublishableFile(destination);
		}
		if (prepareRoot(expected.values())) convergeTree(expected, only, hooks, linker);
		return new Result(changed, held.entrySet().stream().map(e -> new Held(e.getKey(), e.getValue())).toList());
	}

	private Path destination(Row row) {
		return active.resolve(row.path()).normalize();
	}

	/** Runs one mutation; a path another process holds is recorded and the rest of the tree still converges. */
	private boolean attempt(Path path, Mutation mutation) throws IOException {
		try {
			mutation.run();
			return true;
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e)) throw e;
			held.putIfAbsent(path, e);
			return false;
		}
	}

	@FunctionalInterface
	private interface Mutation {
		void run() throws IOException;
	}

	/** Makes {@code active/} a directory of its own when the target needs one; false when there is no tree to converge. */
	private boolean prepareRoot(Collection<Row> rows) throws IOException {
		Path client = active.getParent();
		Files.createDirectories(client);
		if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)
				&& (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active))) {
			attempt(active, () -> {
				ImmutableFiles.deleteIfExists(active);
				changed = true;
				touchedDirectories.add(client);
			});
		}
		if (Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) return true;
		IOException blocked = held.get(active);
		if (blocked != null) {
			for (Row row : rows) held.putIfAbsent(destination(row), blocked);
			return false;
		}
		if (rows.isEmpty()) return false;
		FileTrees.createManagedDirectory(active, "client active projection");
		changed = true;
		touchedDirectories.add(client);
		return true;
	}

	private void convergeTree(Map<String, Row> expected, Collection<String> only, Hooks hooks, Linker linker)
			throws IOException {
		List<Observed> entries = new ArrayList<>();
		Set<Path> directories = new LinkedHashSet<>();
		FileCache.walkTree(active, new FileCache.TreeVisitor() {
			@Override
			public void directory(Path directory) {
				directories.add(directory);
			}

			@Override
			public void regularFile(Path file, StatSnapshot snapshot) {
				entries.add(new Observed(file, relativePath(active, file), snapshot));
			}

			@Override
			public void other(Path path, StatSnapshot snapshot) {
				entries.add(new Observed(path, relativePath(active, path), null));
			}
		});
		if (only != null) keepOnly(only, entries, directories);
		entries.sort(Comparator.comparing(Observed::relative));

		Map<String, Row> missing = new LinkedHashMap<>(expected);
		List<Observed> removals = new ArrayList<>();
		for (Observed entry : entries) {
			Row row = expected.get(entry.relative());
			if (row != null && entry.snapshot() != null && row.size() == entry.snapshot().size()
					&& FileIntegrity.matchesObject(
							entry.path(), entry.snapshot(), storage.objectFile(row.sha1()), row.size(), row.sha1(),
							cache)) {
				missing.remove(entry.relative());
			} else {
				removals.add(entry);
			}
		}
		// Verify and promote any missing CAS objects before removals run, so a live copy in active/ can still be
		// recovered into CAS before the old path is deleted.
		for (Row row : missing.values()) {
			if (!objectFingerprints.containsKey(row.sha1())) objectFingerprints.put(row.sha1(), ensureObject(row));
		}

		for (Observed removal : removals) remove(removal, !expected.containsKey(removal.relative()), hooks);
		pruneDirectories(directories, expected.values());
		List<Row> installs = new ArrayList<>();
		for (Row row : missing.values()) {
			Path destination = destination(row);
			IOException blocked = held.entrySet()
					.stream()
					.filter(entry -> destination.startsWith(entry.getKey()))
					.map(Map.Entry::getValue)
					.findFirst()
					.orElse(null);
			if (blocked != null) held.putIfAbsent(destination, blocked);
			else if (attempt(destination, () -> createParents(destination))) installs.add(row);
		}
		installAll(installs, hooks, linker);
		for (Path directory : touchedDirectories) {
			if (Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) FileTrees.forceDirectory(directory);
		}
		if (expected.isEmpty()) deleteEmptyRoot();
	}

	private void keepOnly(Collection<String> only, List<Observed> entries, Set<Path> directories) throws IOException {
		Map<String, List<String>> spellings = new HashMap<>();
		Set<Path> parents = new HashSet<>();
		for (String path : only) {
			spellings.computeIfAbsent(PathFold.key(path), ignored -> new ArrayList<>()).add(path);
			for (Path at = active.resolve(path); at.startsWith(active); at = at.getParent()) parents.add(at);
		}
		List<Observed> kept = new ArrayList<>();
		for (Observed entry : entries) {
			if (entry.snapshot() == null) {
				if (parents.contains(entry.path())) kept.add(entry);
				continue;
			}
			for (String path : spellings.getOrDefault(PathFold.key(entry.relative()), List.of())) {
				if (!PathFold.sameFile(active, entry.relative(), path)) continue;
				kept.add(entry);
				break;
			}
		}
		entries.clear();
		entries.addAll(kept);
		directories.retainAll(parents);
	}

	private static Map<String, Row> rowsByPath(List<Row> target) {
		Map<String, Row> expected = new TreeMap<>();
		for (Row row : target) {
			Row previous = expected.put(row.path(), row);
			if (previous != null) throw new IllegalArgumentException("Duplicate projection row for " + row.path());
		}
		return expected;
	}

	private void remove(Observed entry, boolean unexpected, Hooks hooks) throws IOException {
		Path path = entry.path();
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
		if (unexpected && isJunk(path)) {
			try {
				FileTrees.delete(path);
			} catch (IOException ignored) {
				// Junk never blocks convergence and never creates work of its own.
			}
			return;
		}
		attempt(path, () -> {
			hooks.beforeWrite(path);
			if (entry.snapshot() != null && entry.snapshot().isTrackedRegularFile()) {
				deleteRegular(path, entry.snapshot());
			} else {
				FileTrees.delete(path);
			}
			changed = true;
			touchedDirectories.add(path.getParent());
		});
	}

	private void deleteRegular(Path file, StatSnapshot snapshot) throws IOException {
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
	private Path sharedObject(Path file, StatSnapshot snapshot) {
		String hash = cache.getImmutableHashCachedOnly(file, snapshot);
		if (hash == null) hash = HashUtils.getHash(file);
		if (!HashUtils.isSha1(hash)) return null;
		Path object = storage.objectFile(HashUtils.normalizeSha1(hash));
		return FileIntegrity.sameInode(file, snapshot, object) ? object : null;
	}

	private void pruneDirectories(Set<Path> directories, Collection<Row> target) throws IOException {
		Set<String> required = targetDirectories(active, target);
		List<Path> prunable = directories.stream()
				.filter(directory -> !required.contains(relativePath(active, directory)))
				.sorted(Comparator.comparingInt(Path::getNameCount).reversed().thenComparing(Path::toString))
				.toList();
		for (Path directory : prunable) {
			// A directory that still owns a held path stays, so the held bytes stay for the next pass.
			if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
					|| held.keySet().stream().anyMatch(path -> path.startsWith(directory))) {
				continue;
			}
			attempt(directory, () -> {
				try {
					Files.delete(directory);
				} catch (DirectoryNotEmptyException ignored) {
					// Best-effort junk or a concurrent entry kept the directory non-empty; never recursively delete it.
					return;
				}
				changed = true;
				touchedDirectories.add(directory.getParent());
			});
		}
	}

	/**
	 * Logical relative names, compared exactly: Windows {@link Path} equality ignores case, which would keep an old
	 * {@code mods/} alive as the target's {@code Mods/} and land a case-only rename inside the stale name.
	 */
	private static Set<String> targetDirectories(Path active, Collection<Row> rows) {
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
	private void createParents(Path destination) throws IOException {
		List<Path> missing = new ArrayList<>();
		for (Path directory = destination.getParent(); !directory.equals(active); directory = directory.getParent()) {
			if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) missing.add(directory);
		}
		if (missing.isEmpty()) return;
		Files.createDirectories(destination.getParent());
		for (Path directory : missing) touchedDirectories.add(directory.getParent());
		touchedDirectories.add(active);
	}

	private void installAll(List<Row> installs, Hooks hooks, Linker linker) throws IOException {
		int workers = parallelInstalls(installs.size(), hooks) ? INSTALL_WORKERS : 1;
		Map<Path, String> hashes = new LinkedHashMap<>();
		Map<Path, FileCache.FileFingerprint> fingerprints = new HashMap<>();
		for (Installed installed : BoundedFanOut
				.map("AutoModpackProjection", workers, installs, row -> install(row, hooks, linker))) {
			if (installed.held() != null) {
				held.putIfAbsent(installed.destination(), installed.held());
				continue;
			}
			touchedDirectories.add(installed.destination().getParent());
			hashes.put(installed.destination(), installed.row().sha1());
			if (installed.fingerprint() != null) fingerprints.put(installed.destination(), installed.fingerprint());
		}
		if (hashes.isEmpty()) return;
		changed = true;
		touchedDirectories.add(active.getParent());
		try {
			cache.overwriteCacheBatch(hashes, fingerprints, Set.of());
		} catch (IOException e) {
			LOGGER.warn("Could not seed the file cache for the client projection; the next read verifies it", e);
		}
	}

	private Installed install(Row row, Hooks hooks, Linker linker) throws IOException {
		Path destination = destination(row);
		try {
			hooks.beforeWrite(destination);
			Path object = storage.objectFile(row.sha1());
			if (linker.link(destination, object)) {
				ImmutableFiles.protect(destination);
				return new Installed(row, destination, objectFingerprints.get(row.sha1()), null);
			}
			VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									object, destination, row.size(), row.sha1(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache)
							.sources(sources)
							.callerSha1(row.sha1())
							.targetKnownAbsent(true)
							.deferred());
			return new Installed(row, destination, publication.fingerprint(), null);
		} catch (IOException e) {
			if (!StorageConditions.isLockFailure(e, row.size())) throw e;
			return new Installed(row, destination, null, e);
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
			StatSnapshot snapshot = FileCache.statSnapshot(object);
			if (FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache, snapshot)) {
				return snapshot.fingerprint();
			}
		} catch (IOException ignored) {
			// Missing or unreadable object; the caller promotes from the live tree or fails.
		}
		return null;
	}

	private void deleteEmptyRoot() throws IOException {
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active)) return;
		try (Stream<Path> entries = Files.list(active)) {
			if (entries.findAny().isPresent()) return;
		}
		attempt(active, () -> {
			Files.deleteIfExists(active);
			FileTrees.forceDirectory(active.getParent());
			changed = true;
		});
	}

	private static String relativePath(Path active, Path path) {
		return LogicalPath.normalize(active.relativize(path).toString());
	}

	private static boolean isJunk(Path path) {
		Path name = path.getFileName();
		return name != null && ClientGenerationDiff.isJunkFileName(name.toString());
	}
}
