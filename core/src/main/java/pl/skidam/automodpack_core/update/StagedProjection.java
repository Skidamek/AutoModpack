package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_NEXT_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_NEXT_MARKER_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_PREV_DIR;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.OsPaths;
import pl.skidam.automodpack_core.fs.ValidatedSources;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.utils.BoundedFanOut;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * Builds the whole next projection beside the live one and swaps it in with two same-directory renames. Nothing ever
 * writes into {@code client/active/} while a running game may hold its jars:
 * <ul>
 * <li><b>S1 (complete before visible).</b> {@code client/active.next/} is built from CAS hard links, reusing a still-correct
 * file in {@code active/} by hard link when the CAS sits on another volume, and only copying as the last resort; it gets a
 * completion marker only after every file and directory is forced, so no loader can observe a half tree.</li>
 * <li><b>S2 (two renames).</b> A swap renames {@code active/} to {@code active.prev/} and then {@code active.next/} to
 * {@code active/}. A filesystem without atomic rename falls back to plain sibling moves; a crash between them is
 * finished on the next boot.</li>
 * <li><b>S3 (a locked live tree is fine).</b> When the live directory cannot be renamed (a Windows sharing violation),
 * the complete staged tree stays in {@code active.next/} and the next boot's gate finishes the swap before any loader
 * opens a jar.</li>
 * <li><b>S4 (idempotent recovery).</b> An incomplete {@code active.next/} is discarded; a complete one is promoted; a
 * leftover {@code active.prev/} is deleted, or restored when the swap left no live tree at all.</li>
 * </ul>
 * One fixed {@code active/} directory beats per-digest {@code projections/<digest>/} trees: digest paths eat into the
 * Windows {@code MAX_PATH} budget, keep dead copies on volumes without hard links, and give players no stable folder to
 * inspect their installed mods.
 */
final class StagedProjection {
	private static final Logger LOGGER = LogManager.getLogger(StagedProjection.class);
	private static final int MANIFEST_SCHEMA_VERSION = 1;
	// Receipt, 482 ATM10 jars (1.4 GB) through the deferred publish path: Windows 11 NTFS 1 worker 6.6-11.9 s, 2 workers
	// 5.1-7.1 s, 4 workers 6.7-8.1 s; Linux btrfs NVMe (reflinks) 1 worker 220-246 ms, 2 workers 158-165 ms. Two workers is
	// the same verdict the live installs use, and this stage is exactly that deferred publish path.
	private static final int STAGING_WORKERS = 2;
	// A pool costs more than it saves on the routine one-mod change, where the cross-volume fast path leaves one row to place.
	private static final int PARALLEL_STAGING_MIN_ROWS = 8;

	/** One file of the target tree: the CAS object to link and the path it takes. */
	record Row(String path, String sha1, long size) {
		Row {
			path = LogicalPath.normalize(path);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid projection row hash for " + path);
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative projection row size for " + path);
		}
	}

	private record Placement(Row row, Path destination) {}

	/** The durable completion marker of one staged tree, which is also what collection pins after a crash. */
	record Manifest(String treeDigest, List<Row> files) {}

	record StageResult(boolean flipped) {}

	/**
	 * The hooks a commit's test probe needs: one before each staged file, one once the stage is complete, one before the
	 * swap. When several rows are placed at once {@link #beforeWrite} may run on more than one worker, so an observer that
	 * needs a strict per-row order must keep its own.
	 */
	interface Hooks {
		Hooks NONE = new Hooks() {
		};
		default void beforeWrite(Path target) throws IOException {}

		default void staged(Path nextDirectory) throws IOException {}

		default void beforeFlip(Path activeDirectory) throws IOException {}
	}

	/** The atomic rename attempt; a filesystem that refuses it is answered by one plain sibling move. */
	@FunctionalInterface
	interface Mover {
		void move(Path source, Path destination) throws IOException;
	}

	/** One hard-link attempt; a store on another volume or a filesystem without links answers false. */
	@FunctionalInterface
	interface Linker {
		boolean link(Path link, Path source) throws IOException;
	}

	private static final Mover ATOMIC_MOVE = (source, destination) -> Files
			.move(source, destination, StandardCopyOption.ATOMIC_MOVE);

	private static final Linker HARD_LINK = (link, source) -> {
		try {
			Files.createLink(link, source);
			return true;
		} catch (UnsupportedOperationException | FileSystemException refused) {
			return false;
		}
	};

	/**
	 * The shared store a game directory's projection hard links belong to. A boot gate that has no storage instance yet
	 * still has to finish a deferred swap, so the store is registered once per opened instance and derived from the
	 * resolved data root when a recovery runs before that registration.
	 */
	record StoreLinks(Path objectsDirectory, FileCache cache) {}
	private static final Map<Path, StoreLinks> STORE_LINKS = new ConcurrentHashMap<>();
	/**
	 * Test seam: whether deleting a projection tree restores the seal on the inodes it shares with CAS. Only NTFS shares
	 * the DOS read-only flag through a name, so a unit test forces this on POSIX to prove recovery wires the derived store.
	 */
	static volatile boolean resealSharedObjectsOnDelete = PlatformUtils
			.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS;

	static void registerStore(Path gameDirectory, Path objectsDirectory, FileCache cache) {
		if (gameDirectory == null || objectsDirectory == null || cache == null) return;
		STORE_LINKS.put(gameDirectory.toAbsolutePath().normalize(), new StoreLinks(objectsDirectory, cache));
	}

	/** Test seam: one unit test stands in for a boot gate that runs before {@link ClientStorage#open} registers the store. */
	static void forgetStore(Path gameDirectory) {
		STORE_LINKS.remove(gameDirectory.toAbsolutePath().normalize());
	}

	static StoreLinks storeLinks(Path gameDirectory) {
		Path key = gameDirectory.toAbsolutePath().normalize();
		StoreLinks registered = STORE_LINKS.get(key);
		if (registered != null) return registered;
		// A boot gate that finishes a deferred swap runs before ClientStorage.open registers the store here, but a
		// deletion it makes still clears the DOS read-only flag on every shared CAS inode on Windows. Resolve the data
		// root this instance will open and derive its cache identity so recovery reseals those objects instead of
		// leaving the store writable.
		DataRootResolver.Location location = DataRootResolver.resolve(key);
		return new StoreLinks(location.layout().objectsDirectory(), Identity.of(location.layout().root()).files);
	}

	private final ClientStorage storage;
	private final FileCache cache;
	private final ValidatedSources sources;

	StagedProjection(ClientStorage storage, FileCache cache, ValidatedSources sources) {
		this.storage = storage;
		this.cache = cache;
		this.sources = sources;
	}

	/** Whether a staged tree or its predecessor is still on disk: a boot must finish or clean it before loading. */
	static boolean hasPending(Path gameDirectory) {
		return Files.exists(gameDirectory.resolve(CLIENT_ACTIVE_NEXT_DIR), LinkOption.NOFOLLOW_LINKS)
				|| Files.exists(gameDirectory.resolve(CLIENT_ACTIVE_PREV_DIR), LinkOption.NOFOLLOW_LINKS);
	}

	/** The complete staged projection waiting for the next boot's swap, or null when {@code active/} is current. */
	static Manifest pendingComplete(ClientStorage storage) throws IOException {
		if (!Files.isDirectory(storage.activeNextDirectory(), LinkOption.NOFOLLOW_LINKS)) return null;
		return readManifest(storage.activeNextMarkerFile());
	}

	/**
	 * Whether {@code active/} already holds the exact target tree (no missing, changed, unlisted, or redirecting entries,
	 * and every target backed by its CAS object) with no pending swap. Lets live-only repairs skip staging and flipping
	 * {@code active/}. A stray symlink, junction, or other non-regular entry means the tree is not the projection it
	 * claims to be, even when every expected file also matches.
	 */
	static boolean matchesActive(ClientStorage storage, List<Row> target, FileCache cache) throws IOException {
		if (hasPending(storage.gameDirectory())) return false;
		Path active = storage.activeDirectory();
		if (target.isEmpty()) return !Files.exists(active, LinkOption.NOFOLLOW_LINKS);
		if (!Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS) || FileTrees.isRedirectingLink(active)) return false;
		Map<String, Row> expected = new HashMap<>(target.size());
		for (Row row : target) expected.put(row.path(), row);
		boolean[] matched = {true};
		int[] count = {0};
		Files.walkFileTree(active, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
				if (!directory.equals(active) && FileTrees.isRedirectingLink(directory)) {
					matched[0] = false;
					return FileVisitResult.TERMINATE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
				if (!matched[0]) return FileVisitResult.TERMINATE;
				if (!attributes.isRegularFile()) {
					matched[0] = false;
					return FileVisitResult.TERMINATE;
				}
				FileCache.StatSnapshot snapshot = FileCache.statSnapshot(file);
				if (!snapshot.isTrackedRegularFile() || snapshot.isRedirectingLink()) {
					matched[0] = false;
					return FileVisitResult.TERMINATE;
				}
				String relative = LogicalPath.normalize(active.relativize(file).toString());
				Row row = expected.get(relative);
				if (row == null || snapshot.size() != row.size() || !FileIntegrity
						.matchesObject(file, snapshot, storage.objectFile(row.sha1()), row.size(), row.sha1(), cache)) {
					matched[0] = false;
					return FileVisitResult.TERMINATE;
				}
				count[0]++;
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
				throw failure;
			}
		});
		return matched[0] && count[0] == expected.size();
	}

	static Path nextDirectory(Path gameDirectory) {
		return gameDirectory.resolve(CLIENT_ACTIVE_NEXT_DIR).normalize();
	}

	static Path previousDirectory(Path gameDirectory) {
		return gameDirectory.resolve(CLIENT_ACTIVE_PREV_DIR).normalize();
	}

	static Path markerFile(Path gameDirectory) {
		return gameDirectory.resolve(CLIENT_ACTIVE_NEXT_MARKER_FILE).normalize();
	}

	static Path activeDirectory(Path gameDirectory) {
		return gameDirectory.resolve(CLIENT_ACTIVE_DIR).normalize();
	}

	/**
	 * Brings the three sibling directories back to one complete live tree: discards an incomplete stage, promotes a
	 * complete one, deletes a stale predecessor, or restores it when no live tree exists. Returns whether anything moved.
	 * A live tree a process still holds leaves the complete stage in place and reports false.
	 */
	static boolean recover(Path gameDirectory) throws IOException {
		return recover(gameDirectory, Hooks.NONE, ATOMIC_MOVE, null);
	}

	static boolean recover(Path gameDirectory, Hooks hooks) throws IOException {
		return recover(gameDirectory, hooks, ATOMIC_MOVE, null);
	}

	static boolean recover(Path gameDirectory, Hooks hooks, Mover mover) throws IOException {
		return recover(gameDirectory, hooks, mover, null);
	}

	static boolean recover(Path gameDirectory, Hooks hooks, Mover mover, StoreLinks store) throws IOException {
		Path client = gameDirectory.resolve(CLIENT_ACTIVE_DIR).getParent();
		if (client == null || !Files.isDirectory(client, LinkOption.NOFOLLOW_LINKS)) return false;
		// A boot-gate recovery has no registered store; deriving it here keeps the Windows reseal pass alive.
		StoreLinks sharedStore = store != null ? store : storeLinks(gameDirectory);
		Path active = activeDirectory(gameDirectory);
		Path next = nextDirectory(gameDirectory);
		Path previous = previousDirectory(gameDirectory);
		Path marker = markerFile(gameDirectory);
		boolean nextExists = Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS);
		if (!nextExists && Files.exists(next, LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(next);
		if (nextExists && readManifest(marker) == null) {
			LOGGER.warn("Discarding an incomplete staged client projection: {}", next);
			discardTree(next, sharedStore);
			Files.deleteIfExists(marker);
			nextExists = false;
		}
		if (nextExists) return flip(active, next, previous, marker, hooks, mover, sharedStore);
		Files.deleteIfExists(marker);
		boolean activeExists = Files.exists(active, LinkOption.NOFOLLOW_LINKS);
		boolean previousExists = Files.isDirectory(previous, LinkOption.NOFOLLOW_LINKS);
		if (!previousExists && Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
			FileTrees.delete(previous);
			previousExists = false;
		}
		if (!activeExists && previousExists) {
			move(previous, active, mover);
			FileTrees.forceDirectory(client);
			return true;
		}
		if (activeExists && previousExists) {
			discardTree(previous, sharedStore);
			FileTrees.forceDirectory(client);
			return true;
		}
		return false;
	}

	/**
	 * Builds {@code active.next/} from the target rows and swaps it in when the live tree is free. The target is the whole
	 * plan, never a diff, so a retry from any crash point converges. A live tree another process holds leaves the
	 * complete stage for the next boot instead of failing the update.
	 */
	StageResult stage(List<Row> target, Hooks hooks) throws IOException {
		return stage(target, hooks, ATOMIC_MOVE);
	}

	StageResult stage(List<Row> target, Hooks hooks, Mover mover) throws IOException {
		return stage(target, hooks, mover, HARD_LINK);
	}

	StageResult stage(List<Row> target, Hooks hooks, Mover mover, Linker linker) throws IOException {
		Path client = storage.clientDirectory();
		Files.createDirectories(client);
		Path active = storage.activeDirectory();
		Path next = storage.activeNextDirectory();
		Path previous = storage.activePrevDirectory();
		Path marker = storage.activeNextMarkerFile();
		StoreLinks store = new StoreLinks(storage.objectsDirectory(), cache);
		// The marker is the only proof a tree is complete: drop it and make that durable before touching the tree, so a
		// crash mid-delete can never leave a half-deleted directory beside an intact marker.
		Files.deleteIfExists(marker);
		FileTrees.forceDirectory(client);
		if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) discardTree(next, store);
		if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)) discardTree(previous, store);
			else move(previous, active, mover);
		}
		FileTrees.createManagedDirectory(next, "staged client projection");
		List<Row> sorted = new ArrayList<>(target);
		sorted.sort(Comparator.comparing(Row::path));
		Set<Path> directories = new LinkedHashSet<>();
		Set<String> verified = new HashSet<>();
		Set<Path> destinations = new HashSet<>();
		boolean duplicateDestination = false;
		List<Placement> placements = new ArrayList<>(sorted.size());
		for (Row row : sorted) {
			Path destination = next.resolve(row.path()).normalize();
			if (!destination.startsWith(next) || destination.equals(next)) {
				throw new IOException("Projection path escapes the staged directory: " + row.path());
			}
			OsPaths.requirePublishableFile(destination);
			if (!destinations.add(destination)) duplicateDestination = true;
			Path parent = destination.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
				collectDirectories(parent, next, directories);
			}
			if (verified.add(row.sha1())) ensureObject(row);
			placements.add(new Placement(row, destination));
		}
		// Every parent exists before a worker links into it, and every CAS object is proven before one is trusted.
		if (parallelStaging(placements.size(), duplicateDestination)) {
			BoundedFanOut.map("AutoModpackStageProjection", STAGING_WORKERS, placements, placement -> {
				place(placement, active, hooks, linker);
				return null;
			});
		} else {
			for (Placement placement : placements) place(placement, active, hooks, linker);
		}
		directories.add(next);
		directories.add(client);
		for (Path directory : directories) FileTrees.forceDirectory(directory);
		writeManifest(marker, digest(sorted), sorted);
		FileTrees.forceDirectory(next);
		FileTrees.forceDirectory(client);
		hooks.staged(next);
		boolean flipped = flip(active, next, previous, marker, hooks, mover, store);
		if (!flipped) LOGGER.info("The staged client projection stays in {} until the live tree can be swapped", next);
		return new StageResult(flipped);
	}

	/**
	 * Places one row. A CAS hard link carries no bytes and is the primary path; when the CAS lives on another volume the
	 * link is refused, and the file the live projection already holds at the same path is the next best source because
	 * {@code active/} and {@code active.next/} are siblings on one volume. That live file is reused only after its bytes
	 * pass the named-object tripwire, never on its name alone; only when neither link is possible are bytes copied from
	 * CAS.
	 */
	private void place(Placement placement, Path active, Hooks hooks, Linker linker) throws IOException {
		Row row = placement.row();
		Path destination = placement.destination();
		hooks.beforeWrite(destination);
		Path object = storage.objectFile(row.sha1());
		if (linker.link(destination, object)) {
			// The link shares the source inode, so this is the same one-stat policy pass a publication applies.
			ImmutableFiles.protect(destination);
			return;
		}
		Path existing = active.resolve(row.path()).normalize();
		if (existing.startsWith(active) && !existing.equals(active)
				&& FileIntegrity.matchesNamed(existing, row.size(), row.sha1(), cache)
				&& linker.link(destination, existing)) {
			ImmutableFiles.protect(destination);
			return;
		}
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								object, destination, row.size(), row.sha1(), VerifiedFileTransfer.How.COPY,
								VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
						.cache(cache)
						.sources(sources)
						.callerSha1(row.sha1())
						.targetKnownAbsent(true)
						.deferred());
	}

	/** Two workers join placements when the tree is big enough to amortize a pool and the store does not serialize IO. */
	private boolean parallelStaging(int rows, boolean duplicateDestination) {
		if (rows < PARALLEL_STAGING_MIN_ROWS || duplicateDestination) return false;
		if (Runtime.getRuntime().availableProcessors() < 2) return false;
		// The probe's temporary must not land inside the tree being staged; active.next/ is a sibling on this same store.
		return ForceProfile.isNotRotationalStore(storage.clientDirectory());
	}

	/**
	 * A target object the store already holds is the normal case. When it is missing but the live projection still holds
	 * exactly those bytes (a metadata-only advance after a manual copy), they are published into CAS first so the stage
	 * links a real object instead of downloading what is already on disk.
	 */
	private void ensureObject(Row row) throws IOException {
		Path object = storage.objectFile(row.sha1());
		if (FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache)) return;
		Path source = storage.activePath(row.path());
		if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
				&& FileIntegrity.matches(source, row.size(), row.sha1(), cache)) {
			VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									source, object, row.size(), row.sha1(), VerifiedFileTransfer.How.COPY,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache));
			if (FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache)) return;
		}
		throw new IOException("Required CAS object is missing or corrupt: " + row.sha1());
	}

	/** Deletes an empty live tree so a removal does not leave an unowned directory behind. */
	static void deleteEmptyActive(ClientStorage storage) throws IOException {
		deleteIfEmpty(storage.activeDirectory());
	}

	private static void deleteIfEmpty(Path directory) throws IOException {
		if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
		try (Stream<Path> entries = Files.list(directory)) {
			if (entries.findAny().isPresent()) return;
		}
		FileTrees.delete(directory);
		FileTrees.forceDirectory(directory.getParent());
	}

	/** Pins every object a staged tree still needs, so collection cannot delete bytes a deferred swap will link. */
	static GcRoot root(ClientStorage storage) {
		return retained -> {
			Path active = storage.activeDirectory();
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)
					&& !Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Client active projection is not a directory");
			}
			if (!Files.isDirectory(storage.activeNextDirectory(), LinkOption.NOFOLLOW_LINKS)) return;
			Manifest manifest = readManifest(storage.activeNextMarkerFile());
			if (manifest == null) return;
			for (Row row : manifest.files()) retained.optional(row.sha1(), row.size(), "staged client projection");
		};
	}

	static String digest(List<Row> rows) {
		try {
			MessageDigest sha1 = HashUtils.newSha1Digest();
			for (Row row : rows.stream().sorted(Comparator.comparing(Row::path)).toList()) {
				sha1.update(
						(row.path() + "\0" + row.sha1() + "\0" + row.size() + "\n").getBytes(StandardCharsets.UTF_8));
			}
			return HexFormat.of().formatHex(sha1.digest());
		} catch (RuntimeException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void collectDirectories(Path directory, Path root, Set<Path> directories) {
		for (Path current = directory; current != null && current.startsWith(root); current = current.getParent()) {
			directories.add(current);
		}
	}

	private static boolean flip(
			Path active,
			Path next,
			Path previous,
			Path marker,
			Hooks hooks,
			Mover mover,
			StoreLinks store) throws IOException {
		Path client = active.getParent();
		try {
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)) {
				hooks.beforeFlip(active);
				discardTree(previous, store);
				move(active, previous, mover);
			}
			move(next, active, mover);
		} catch (IOException e) {
			if (!Files.exists(active, LinkOption.NOFOLLOW_LINKS) && Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
				try {
					move(previous, active, mover);
				} catch (IOException restoreFailure) {
					e.addSuppressed(restoreFailure);
				}
			}
			if (!StorageConditions.isLockFailure(e)) throw e;
			LOGGER.warn(
					"The live client projection is held open; leaving the completed stage for the next boot: {}", next);
			return false;
		}
		Files.deleteIfExists(marker);
		try {
			discardTree(previous, store);
		} catch (IOException e) {
			LOGGER.warn(
					"The swapped-out client projection {} could not be deleted yet; the next boot will clean it up",
					previous, e);
		}
		deleteIfEmpty(active);
		if (client != null) FileTrees.forceDirectory(client);
		return true;
	}

	private static void move(Path source, Path destination, Mover mover) throws IOException {
		try {
			mover.move(source, destination);
		} catch (AtomicMoveNotSupportedException | UnsupportedOperationException atomicMoveFailure) {
			try {
				Files.move(source, destination);
			} catch (IOException e) {
				e.addSuppressed(atomicMoveFailure);
				throw e;
			}
		}
	}

	/**
	 * Deletes a projection tree and restores the read-only seal on every store object its files shared an inode with.
	 * On NTFS a projection file is a hard link into CAS, and deleting a read-only name has to clear the DOS read-only
	 * flag on the shared inode first, which would leave the store object writable. Object paths are resolved before the
	 * names disappear; POSIX unlink ignores the read-only bit, so this pass is Windows-only.
	 */
	private static void discardTree(Path tree, StoreLinks store) throws IOException {
		if (!Files.exists(tree, LinkOption.NOFOLLOW_LINKS)) return;
		List<Path> sharedObjects = resealSharedObjectsOnDelete ? sharedStoreObjects(tree, store) : List.of();
		try {
			FileTrees.delete(tree);
		} finally {
			for (Path object : sharedObjects) {
				try {
					ImmutableFiles.protect(object);
				} catch (IOException e) {
					LOGGER.warn(
							"Could not restore the read-only seal on store object {} after deleting {}", object, tree,
							e);
				}
			}
		}
	}

	/**
	 * The store objects a projection tree shares an inode with, resolved from the path-keyed immutable hash record so the
	 * pass costs one stat per file instead of reading the bytes. A record cannot be missing for a file that was just
	 * read by planning unless the tree was written outside this client, so Windows falls back to one hashing read there.
	 */
	static List<Path> sharedStoreObjects(Path tree, StoreLinks store) throws IOException {
		if (store == null || store.cache() == null || !Files.isDirectory(tree, LinkOption.NOFOLLOW_LINKS)) {
			return List.of();
		}
		List<Path> objects = new ArrayList<>();
		Set<Path> seen = new HashSet<>();
		FileCache.walkRegularFiles(tree, (file, snapshot) -> {
			String hash = store.cache().getImmutableHashCachedOnly(file, snapshot);
			if (hash == null) hash = store.cache().getOrComputeHashImmutable(file);
			if (!HashUtils.isSha1(hash)) return;
			Path object = DataRootResolver.objectFile(store.objectsDirectory(), HashUtils.normalizeSha1(hash));
			if (seen.add(object) && FileIntegrity.sameInode(file, object)) objects.add(object);
		});
		return objects;
	}

	private static void writeManifest(Path marker, String treeDigest, List<Row> rows) throws IOException {
		ManifestFields fields = new ManifestFields();
		fields.treeDigest = treeDigest;
		for (Row row : rows) {
			ManifestFields.RowFields persisted = new ManifestFields.RowFields();
			persisted.path = row.path();
			persisted.sha1 = row.sha1();
			persisted.size = row.size();
			fields.files.add(persisted);
		}
		DurableFiles.writeAtomic(marker, ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * A marker that is missing, torn, or names an invalid row means the tree beside it is not trustworthy; null.
	 * Physical read errors propagate so a transient lock never causes recovery to discard a complete stage or GC to
	 * drop its pins.
	 */
	static Manifest readManifest(Path marker) throws IOException {
		if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return null;
		String text;
		try {
			text = Files.readString(marker, StandardCharsets.UTF_8);
		} catch (NoSuchFileException e) {
			return null;
		}
		try {
			ManifestFields fields = ConfigTools.COMPACT.fromJson(text, ManifestFields.class);
			if (fields == null || fields.schemaVersion != MANIFEST_SCHEMA_VERSION
					|| !HashUtils.isSha1(fields.treeDigest) || fields.files == null) {
				return null;
			}
			List<Row> rows = new ArrayList<>(fields.files.size());
			for (ManifestFields.RowFields row : fields.files) {
				if (row == null) return null;
				rows.add(new Row(row.path, row.sha1, row.size));
			}
			String treeDigest = HashUtils.normalizeSha1(fields.treeDigest);
			// The digest binds the marker to the exact rows it names; a marker whose rows were edited is not complete.
			if (!treeDigest.equals(digest(rows))) return null;
			return new Manifest(treeDigest, List.copyOf(rows));
		} catch (JsonParseException | IllegalArgumentException | IllegalStateException e) {
			return null;
		}
	}

	/** A class tree, not a record: the game's Gson cannot deserialize records. */
	static final class ManifestFields {
		public int schemaVersion = MANIFEST_SCHEMA_VERSION;
		public String treeDigest;
		public List<RowFields> files = new ArrayList<>();

		static final class RowFields {
			public String path;
			public String sha1;
			public long size;
		}
	}
}
