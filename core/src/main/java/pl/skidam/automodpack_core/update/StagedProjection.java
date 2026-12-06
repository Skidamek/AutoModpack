package pl.skidam.automodpack_core.update;

import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_NEXT_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_NEXT_MARKER_FILE;
import static pl.skidam.automodpack_core.storage.StoragePaths.CLIENT_ACTIVE_PREV_DIR;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ValidatedSources;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Builds the whole next projection beside the live one and swaps it in with two same-directory renames. Nothing ever
 * writes into {@code client/active/} while a running game may hold its jars:
 * <ul>
 * <li><b>S1 (complete before visible).</b> {@code client/active.next/} is built entirely from CAS hard links and gets a
 * completion marker only after every file and directory is forced; no loader can observe a half tree.</li>
 * <li><b>S2 (two renames).</b> A swap renames {@code active/} to {@code active.prev/} and then {@code active.next/} to
 * {@code active/}. A filesystem without atomic rename falls back to plain sibling moves; a crash between them is
 * finished on the next boot.</li>
 * <li><b>S3 (a locked live tree is fine).</b> When the live directory cannot be renamed (a Windows sharing violation),
 * the complete staged tree stays in {@code active.next/} and the next boot's gate finishes the swap before any loader
 * opens a jar.</li>
 * <li><b>S4 (idempotent recovery).</b> An incomplete {@code active.next/} is discarded; a complete one is promoted; a
 * leftover {@code active.prev/} is deleted, or restored when the swap left no live tree at all.</li>
 * </ul>
 */
final class StagedProjection {
	private static final Logger LOGGER = LogManager.getLogger(StagedProjection.class);
	private static final int MANIFEST_SCHEMA_VERSION = 1;

	/** One file of the target tree: the CAS object to link and the path it takes. */
	record Row(String path, String sha1, long size) {
		Row {
			path = LogicalPath.normalize(path);
			if (!HashUtils.isSha1(sha1)) throw new IllegalArgumentException("Invalid projection row hash for " + path);
			sha1 = HashUtils.normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative projection row size for " + path);
		}
	}

	/** The durable completion marker of one staged tree, which is also what collection pins after a crash. */
	record Manifest(String treeDigest, List<Row> files) {}

	record StageResult(boolean flipped) {}

	/** The hooks a commit's test probe needs: one before each staged file, one once the stage is complete, one before the swap. */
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

	private static final Mover ATOMIC_MOVE = (source, destination) -> Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);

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
	 * Whether {@code active/} already holds the exact target tree (no missing, changed, or unlisted files, and every
	 * target backed by its CAS object) with no pending swap. Lets live-only repairs skip staging and flipping {@code active/}.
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
		FileCache.walkRegularFiles(active, (path, snapshot) -> {
			if (!matched[0]) return;
			String relative = LogicalPath.normalize(active.relativize(path).toString());
			Row row = expected.get(relative);
			if (row == null || snapshot.size() != row.size()
					|| !FileIntegrity.matchesObject(path, snapshot, storage.objectFile(row.sha1()), row.size(), row.sha1(), cache)) {
				matched[0] = false;
				return;
			}
			count[0]++;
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
		return recover(gameDirectory, Hooks.NONE);
	}

	static boolean recover(Path gameDirectory, Hooks hooks) throws IOException {
		return recover(gameDirectory, hooks, ATOMIC_MOVE);
	}

	static boolean recover(Path gameDirectory, Hooks hooks, Mover mover) throws IOException {
		Path client = gameDirectory.resolve(CLIENT_ACTIVE_DIR).getParent();
		if (client == null || !Files.isDirectory(client, LinkOption.NOFOLLOW_LINKS)) return false;
		Path active = activeDirectory(gameDirectory);
		Path next = nextDirectory(gameDirectory);
		Path previous = previousDirectory(gameDirectory);
		Path marker = markerFile(gameDirectory);
		boolean nextExists = Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS);
		if (!nextExists && Files.exists(next, LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(next);
		if (nextExists && readManifest(marker) == null) {
			LOGGER.warn("Discarding an incomplete staged client projection: {}", next);
			FileTrees.delete(next);
			Files.deleteIfExists(marker);
			nextExists = false;
		}
		if (nextExists) return flip(active, next, previous, marker, hooks, mover);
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
			deleteQuietly(previous);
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
		Path client = storage.clientDirectory();
		Files.createDirectories(client);
		Path active = storage.activeDirectory();
		Path next = storage.activeNextDirectory();
		Path previous = storage.activePrevDirectory();
		Path marker = storage.activeNextMarkerFile();
		if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(next);
		Files.deleteIfExists(marker);
		if (Files.exists(previous, LinkOption.NOFOLLOW_LINKS)) {
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)) deleteQuietly(previous);
			else move(previous, active, mover);
		}
		FileTrees.createManagedDirectory(next, "staged client projection");
		List<Row> sorted = new ArrayList<>(target);
		sorted.sort(Comparator.comparing(Row::path));
		Set<Path> directories = new LinkedHashSet<>();
		Set<String> verified = new HashSet<>();
		for (Row row : sorted) {
			Path destination = next.resolve(row.path()).normalize();
			if (!destination.startsWith(next) || destination.equals(next)) throw new IOException("Projection path escapes the staged directory: " + row.path());
			Path parent = destination.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
				collectDirectories(parent, next, directories);
			}
			if (verified.add(row.sha1())) ensureObject(row);
			hooks.beforeWrite(destination);
			VerifiedFileTransfer.publish(VerifiedFileTransfer.Request
					.of(storage.objectFile(row.sha1()), destination, row.size(), row.sha1(), VerifiedFileTransfer.How.LINK, VerifiedFileTransfer.Collision.REPLACE,
							VerifiedFileTransfer.Protection.IMMUTABLE)
					.cache(cache).sources(sources).callerSha1(row.sha1()).targetKnownAbsent(true));
		}
		directories.add(next);
		directories.add(client);
		for (Path directory : directories) FileTrees.forceDirectory(directory);
		writeManifest(marker, digest(sorted), sorted);
		FileTrees.forceDirectory(next);
		FileTrees.forceDirectory(client);
		hooks.staged(next);
		boolean flipped = flip(active, next, previous, marker, hooks, mover);
		if (!flipped) LOGGER.info("The staged client projection stays in {} until the live tree can be swapped", next);
		return new StageResult(flipped);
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
		if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) && FileIntegrity.matches(source, row.size(), row.sha1(), cache)) {
			VerifiedFileTransfer.publish(VerifiedFileTransfer.Request.of(source, object, row.size(), row.sha1(), VerifiedFileTransfer.How.COPY,
					VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).cache(cache));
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
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(active, LinkOption.NOFOLLOW_LINKS))
				throw new IOException("Client active projection is not a directory");
			if (!Files.isDirectory(storage.activeNextDirectory(), LinkOption.NOFOLLOW_LINKS)) return;
			Manifest manifest = readManifest(storage.activeNextMarkerFile());
			if (manifest == null) return;
			for (Row row : manifest.files()) retained.optional(row.sha1(), row.size(), "staged client projection");
		};
	}

	static String digest(List<Row> rows) {
		try {
			MessageDigest sha1 = HashUtils.newSha1Digest();
			for (Row row : rows.stream().sorted(Comparator.comparing(Row::path)).toList())
				sha1.update((row.path() + "\0" + row.sha1() + "\0" + row.size() + "\n").getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(sha1.digest());
		} catch (RuntimeException e) {
			throw new IllegalStateException(e);
		}
	}

	private static void collectDirectories(Path directory, Path root, Set<Path> directories) {
		for (Path current = directory; current != null && current.startsWith(root); current = current.getParent()) directories.add(current);
	}

	private static boolean flip(Path active, Path next, Path previous, Path marker, Hooks hooks, Mover mover) throws IOException {
		Path client = active.getParent();
		try {
			if (Files.exists(active, LinkOption.NOFOLLOW_LINKS)) {
				hooks.beforeFlip(active);
				deleteQuietly(previous);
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
			LOGGER.warn("The live client projection is held open; leaving the completed stage for the next boot: {}", next);
			return false;
		}
		Files.deleteIfExists(marker);
		try {
			deleteQuietly(previous);
		} catch (IOException e) {
			LOGGER.warn("The swapped-out client projection {} could not be deleted yet; the next boot will clean it up", previous, e);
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

	private static void deleteQuietly(Path path) throws IOException {
		if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
		FileTrees.delete(path);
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
			if (fields == null || fields.schemaVersion != MANIFEST_SCHEMA_VERSION || !HashUtils.isSha1(fields.treeDigest) || fields.files == null) return null;
			List<Row> rows = new ArrayList<>(fields.files.size());
			for (ManifestFields.RowFields row : fields.files) {
				if (row == null) return null;
				rows.add(new Row(row.path, row.sha1, row.size));
			}
			return new Manifest(HashUtils.normalizeSha1(fields.treeDigest), List.copyOf(rows));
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
