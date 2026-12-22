package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.DeletionReceipt;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Incomplete objects live as one data file, {@code staging/<sha1>/0}: every tile sits at its absolute offset inside it,
 * so a socket reader writes its own disjoint range and the bytes are never copied a second time. A whole tile is
 * committed by a zero-byte {@code <offset>.done} marker created once its bytes are written, so coverage is the
 * directory listing and contention on a tile is settled by that marker: the first writer to commit takes the tile and
 * the other never rewrites it. A tile still filling records its frontier in {@code <offset>.progress}. The data file is
 * the only staging layout: a directory carrying the old per-tile slice files or temps is set aside as evidence and the
 * object restarts, so no read ever mutates a directory somebody else is still writing. A one-tile object is published
 * by moving the data file, a multi-tile assembly by hashing that one file and moving the same inode.
 */
public final class PartialResume {

	private static final Logger LOGGER = LogManager.getLogger();

	private static final String HELD_PREFIX = ".held.";
	private static final String HELD_SUFFIX = ".obj";

	private static final String DONE_SUFFIX = ".done";
	private static final String PROGRESS_SUFFIX = ".progress";
	private static final ConcurrentHashMap<Path, AtomicInteger> ACTIVE_SLICES = new ConcurrentHashMap<>();

	private PartialResume() {}

	/** A temporary pin on one slice directory while an acquisition writes or assembles it. */
	public static final class SliceGuard implements AutoCloseable {
		private final Path directory;
		private final AtomicBoolean closed = new AtomicBoolean();

		private SliceGuard(Path directory) {
			this.directory = directory;
		}

		public Path directory() {
			return directory;
		}

		@Override
		public void close() {
			if (!closed.compareAndSet(false, true)) return;
			ACTIVE_SLICES.computeIfPresent(directory, (ignored, count) -> count.decrementAndGet() <= 0 ? null : count);
		}
	}

	/** Registers an active acquisition on a slice directory so collection never wipes it mid-download. */
	public static SliceGuard acquireSlice(Path directory) {
		Path normalized = Objects.requireNonNull(directory, "slice directory").toAbsolutePath().normalize();
		ACTIVE_SLICES.compute(normalized, (ignored, count) -> {
			if (count == null) return new AtomicInteger(1);
			count.incrementAndGet();
			return count;
		});
		return new SliceGuard(normalized);
	}

	public static SliceGuard acquireSlice(Path stagingRoot, String sha1) {
		return acquireSlice(directory(stagingRoot, sha1));
	}

	public static boolean isSliceGuarded(Path directory) {
		return ACTIVE_SLICES.containsKey(directory.toAbsolutePath().normalize());
	}

	public static Set<String> activeSliceHashes(Path stagingRoot) {
		Path root = stagingRoot.toAbsolutePath().normalize();
		Set<String> hashes = new TreeSet<>();
		for (Path directory : ACTIVE_SLICES.keySet()) {
			if (directory.getParent() != null && directory.getParent().equals(root)) {
				hashes.add(directory.getFileName().toString());
			}
		}
		return Set.copyOf(hashes);
	}

	/**
	 * The Content-Range start of a 2xx answer, which must equal the requested offset; a missing header or a start past it
	 * means the stored partial is stale and the retry starts from zero, while an unparseable header is a broken peer.
	 */
	public static long requireResumeStart(int status, String contentRange, long offset) throws IOException {
		return requireResumeRange(status, contentRange, offset).first();
	}

	/** Parses and validates the Content-Range start of a 2xx answer in one pass so callers never re-parse the header. */
	public static ContentRange requireResumeRange(int status, String contentRange, long offset) throws IOException {
		if (contentRange == null) throw HttpStatusException.staleResume(status);
		ContentRange range = ContentRange.parse(contentRange);
		if (range.first() != offset) throw HttpStatusException.staleResume(status);
		return range;
	}

	public static Path directory(Path stagingRoot, String sha1) {
		return stagingRoot.resolve(HashUtils.normalizeSha1(sha1));
	}

	public static Path sliceFile(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart));
	}

	/** The object's one data file: every tile's bytes live at its absolute offset inside it, starting with tile 0. */
	public static Path dataFile(Path directory) {
		return sliceFile(directory, 0);
	}

	/** The zero-byte marker a writer creates only once the tile's bytes are on disk, so a marker means a whole tile. */
	public static Path doneFile(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart) + DONE_SUFFIX);
	}

	/** How many bytes of a filling tile the data file already holds, so a resume does not re-fetch its prefix. */
	public static Path progressFile(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart) + PROGRESS_SUFFIX);
	}

	public static long sliceStart(long offset) {
		return offset / NetUtils.WIRE_CHUNK_BYTES * (long) NetUtils.WIRE_CHUNK_BYTES;
	}

	public static long sliceLength(long sliceStart, long fileSize) {
		return Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - sliceStart);
	}

	/**
	 * One listing of an object's slice directory. A tile is whole at its {@code .done} marker while the data file covers
	 * its range; a tile frontier counts up to one byte short of whole, so only a commit makes a tile whole. Held objects
	 * never count. Legacy per-tile artifacts are not read at all: the directory is set aside and reads as empty.
	 */
	public static final class Tiles {
		private final long fileSize;
		private final long[] present; // by tile index: the bytes on disk under the rule above

		private Tiles(long fileSize, long[] present) {
			this.fileSize = fileSize;
			this.present = present;
		}

		public long present(long tileStart) {
			return present[index(tileStart)];
		}

		public boolean whole(long tileStart) {
			return present(tileStart) == sliceLength(tileStart, fileSize);
		}

		public long nextByte() {
			for (int i = 0; i < present.length; i++) {
				long start = i * (long) NetUtils.WIRE_CHUNK_BYTES;
				if (present[i] < sliceLength(start, fileSize)) return start + present[i];
			}
			return fileSize;
		}

		public boolean complete() {
			return nextByte() == fileSize;
		}

		public List<long[]> remaining() {
			List<long[]> work = new ArrayList<>();
			for (int i = 0; i < present.length; i++) {
				long start = i * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expected = sliceLength(start, fileSize);
				if (present[i] < expected) work.add(new long[]{start + present[i], start + expected - 1});
			}
			return work;
		}

		public long presentBytes() {
			long bytes = 0;
			for (long tile : present) bytes += tile;
			return bytes;
		}

		public long stopBefore(long offset) {
			for (long start = sliceStart(offset)
					+ NetUtils.WIRE_CHUNK_BYTES; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) {
				if (whole(start)) return start;
			}
			return fileSize;
		}
	}

	private static int index(long tileStart) {
		return (int) (tileStart / NetUtils.WIRE_CHUNK_BYTES);
	}

	/**
	 * Reads the slice directory once; a missing directory is an empty object. Never creates the directory and never
	 * deletes, truncates, or rewrites anything inside it. A directory that still carries the old per-tile layout is
	 * moved aside as evidence and reads as an empty object, because one staging layout is the only layout.
	 */
	public static Tiles scan(Path directory, long fileSize) throws IOException {
		int count = fileSize <= 0 ? 0 : Math.toIntExact((fileSize - 1) / NetUtils.WIRE_CHUNK_BYTES + 1);
		long[] present = new long[count];
		if (count == 0 || !Files.isDirectory(directory)) return new Tiles(fileSize, present);
		long[] dataLength = {-1}; // -1 is an absent data file
		boolean[] committed = new boolean[count];
		long[] frontier = new long[count];
		boolean[] legacy = {false};
		try {
			Files.walkFileTree(directory, Set.of(), 1, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
					if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
					String name = file.getFileName().toString();
					long size = attributes.size();
					long done = markerStart(name, DONE_SUFFIX, fileSize);
					if (done >= 0) {
						committed[index(done)] = true;
						return FileVisitResult.CONTINUE;
					}
					long filling = markerStart(name, PROGRESS_SUFFIX, fileSize);
					if (filling >= 0) {
						frontier[index(filling)] = readFrontier(file);
						return FileVisitResult.CONTINUE;
					}
					if (name.endsWith(DurableFiles.TEMPORARY_SUFFIX)) {
						// The positional writer never creates a temp: this is a leftover of the old per-tile layout.
						legacy[0] = true;
						return FileVisitResult.CONTINUE;
					}
					long start = tileStartOf(name, fileSize);
					if (start < 0) return FileVisitResult.CONTINUE;
					if (start == 0) {
						// The data file holds every tile at its absolute offset, so its length is an object fact, not a tile's.
						dataLength[0] = size;
						return FileVisitResult.CONTINUE;
					}
					// A per-tile slice name is the old layout's artifact; this layout has only the data file.
					legacy[0] = true;
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
					// A file renamed or deleted between the listing and its attributes: an undercount, which is safe.
					if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
					throw failure;
				}
			});
		} catch (NoSuchFileException gone) {
			return new Tiles(fileSize, new long[count]);
		}
		if (legacy[0]) {
			LOGGER.warn(
					"Staging directory {} still holds per-tile slice or temp artifacts; setting it aside and fetching the object again",
					directory.getFileName());
			DurableFiles.setAside(
					directory, "Legacy object staging", new IOException("per-tile slice artifacts are no longer read"));
			return new Tiles(fileSize, new long[count]);
		}
		long data = dataLength[0];
		if (data > fileSize) {
			// Nothing a writer emits lands past the object; the excess is stale and assembly trims it before hashing.
			LOGGER.warn(
					"Stored data file of {} is {} bytes, past its {} byte object; the excess is trimmed at assembly",
					directory.getFileName(), data, fileSize);
			data = fileSize;
		}
		for (int tile = 0; tile < count; tile++) {
			long start = tile * (long) NetUtils.WIRE_CHUNK_BYTES;
			long expected = sliceLength(start, fileSize);
			long available = data < 0 ? 0 : Math.max(0, data - start);
			if (committed[tile]) {
				if (data >= start + expected) present[tile] = expected;
				else {
					LOGGER.warn(
							"Tile marker {} has no bytes behind it in the data file; the tile is fetched again",
							doneFile(directory, start).getFileName());
				}
			}
			if (present[tile] < expected && frontier[tile] > 0) {
				present[tile] = Math.max(present[tile], Math.min(frontier[tile], Math.min(available, expected - 1)));
			}
			// Below one tile the data file is tile 0's own slice file, and its length is exactly how many bytes it holds.
			if (tile == 0 && data >= 0 && data <= expected) present[0] = Math.max(present[0], data);
		}
		return new Tiles(fileSize, present);
	}

	/** The frontier a {@code .progress} marker records; 0 when it is empty or unreadable, which only costs one tile. */
	private static long readFrontier(Path marker) {
		try {
			return Long.parseLong(Files.readString(marker, StandardCharsets.UTF_8).trim());
		} catch (IOException | NumberFormatException unreadable) {
			return 0;
		}
	}

	/** The tile start a marker name stands for, or -1 for any other name. */
	private static long markerStart(String name, String suffix, long fileSize) {
		if (!name.endsWith(suffix)) return -1;
		return tileStartOf(name.substring(0, name.length() - suffix.length()), fileSize);
	}

	/** The tile start a slice name stands for, or -1 for any other name (a held object, a stray file). */
	private static long tileStartOf(String name, long fileSize) {
		if (name.isEmpty() || name.length() > 18) return -1;
		for (int i = 0; i < name.length(); i++) {
			if (name.charAt(i) < '0' || name.charAt(i) > '9') return -1;
		}
		long start = Long.parseLong(name);
		if (!Long.toString(start).equals(name) || start % NetUtils.WIRE_CHUNK_BYTES != 0 || start >= fileSize) {
			return -1;
		}
		return start;
	}

	/** Records how far a filling tile has come, so the next run resumes inside it instead of fetching it again. */
	public static void noteProgress(Path directory, long sliceStart, long fileSize, long present) throws IOException {
		if (!Files.isRegularFile(dataFile(directory)) || Files.isRegularFile(doneFile(directory, sliceStart))) return;
		long value = Math.min(present, sliceLength(sliceStart, fileSize) - 1);
		if (value <= 0) return;
		Files.writeString(progressFile(directory, sliceStart), Long.toString(value), StandardCharsets.UTF_8);
	}

	/** How many bytes of one tile the data file already holds, read from the same listing rules as {@link #scan}. */
	public static long present(Path directory, long sliceStart, long fileSize) throws IOException {
		return scan(directory, fileSize).present(sliceStart);
	}

	/**
	 * Claims a finished tile by creating its zero-byte marker; false while the data file does not cover the tile yet.
	 * The marker follows the bytes a positional writer already landed, and the end-to-end SHA-1 plus the held object's
	 * force are the integrity and durability gates, so committing a tile never costs a staging fsync.
	 */
	public static boolean commit(Path directory, long sliceStart, long fileSize) throws IOException {
		long expected = sliceLength(sliceStart, fileSize);
		Path data = dataFile(directory);
		if (!Files.isRegularFile(data) || Files.size(data) < sliceStart + expected) return false;
		Files.write(doneFile(directory, sliceStart), new byte[0]);
		Files.deleteIfExists(progressFile(directory, sliceStart));
		return true;
	}

	/** Remaining wire ranges as {@code [absStart, absEnd]} inclusive, lowest tile first, skipping tiles somebody else filled. */
	public static List<long[]> remaining(Path directory, long fileSize) throws IOException {
		return scan(directory, fileSize).remaining();
	}

	public static long presentBytes(Path directory, long fileSize) throws IOException {
		return scan(directory, fileSize).presentBytes();
	}

	public static long remainingBytes(Path stagingRoot, String sha1, long fileSize) throws IOException {
		return fileSize <= 0 ? 0 : Math.max(0, fileSize - presentBytes(directory(stagingRoot, sha1), fileSize));
	}

	public static boolean complete(Path directory, long fileSize) throws IOException {
		return scan(directory, fileSize).complete();
	}

	/** The first missing object byte, or {@code fileSize} when every tile is present; walks in place instead of building the range list. */
	public static long nextByte(Path directory, long fileSize) throws IOException {
		return scan(directory, fileSize).nextByte();
	}

	/**
	 * Hashes the data file in one pass and moves exactly those bytes to {@code destination}: the verified name is the
	 * only name the staging directory has for that inode, so it never shares a writable inode with a straggler writer.
	 */
	public static String assembleHashing(Path directory, Path destination, long fileSize) throws IOException {
		if (fileSize < 0) throw new IOException("Negative object size");
		if (!complete(directory, fileSize)) throw new IOException("Incomplete slices for " + directory.getFileName());
		Path parent = destination.getParent();
		if (parent != null) Files.createDirectories(parent);
		if (fileSize == 0) {
			Files.write(destination, new byte[0]);
			return HashUtils.sha1(new byte[0]);
		}
		Path data = dataFile(directory);
		if (!Files.isRegularFile(data)) throw new IOException("No data file for " + directory.getFileName());
		long stored = Files.size(data);
		if (stored > fileSize) {
			LOGGER.warn(
					"Stored data file of {} is {} bytes, past its {} byte object; trimming it before assembly",
					directory.getFileName(), stored, fileSize);
			LocalFileWriter.trim(data, fileSize);
		} else if (stored < fileSize) {
			throw new IOException("Assembled object size does not match " + fileSize);
		}
		String hashed = HashUtils.hashFile(data);
		Files.move(data, destination, StandardCopyOption.REPLACE_EXISTING);
		return hashed;
	}

	/**
	 * Moves an already-hashed complete data file into {@code destination} without re-reading it from disk. Callers must
	 * only invoke this when every byte {@code [0, fileSize)} was hashed in order with no concurrent writer.
	 */
	public static void assembleVerified(Path directory, Path destination, long fileSize) throws IOException {
		if (fileSize < 0) throw new IOException("Negative object size");
		if (!complete(directory, fileSize)) throw new IOException("Incomplete slices for " + directory.getFileName());
		Path parent = destination.getParent();
		if (parent != null) Files.createDirectories(parent);
		if (fileSize == 0) {
			Files.write(destination, new byte[0]);
			return;
		}
		Path data = dataFile(directory);
		if (!Files.isRegularFile(data)) throw new IOException("No data file for " + directory.getFileName());
		long stored = Files.size(data);
		if (stored > fileSize) {
			LocalFileWriter.trim(data, fileSize);
		} else if (stored < fileSize) {
			throw new IOException("Assembled object size does not match " + fileSize);
		}
		Files.move(data, destination, StandardCopyOption.REPLACE_EXISTING);
	}

	/** Moves the data file of a one-tile object into place so the caller verifies without a copy; false leaves it for assembly. */
	public static boolean adoptSoleTile(Path directory, Path destination, long fileSize) throws IOException {
		if (fileSize <= 0 || fileSize > NetUtils.WIRE_CHUNK_BYTES) return false;
		Path data = dataFile(directory);
		if (!Files.isRegularFile(data) || Files.size(data) != fileSize) return false;
		try {
			Files.move(data, destination);
			return true;
		} catch (IOException couldNotMove) {
			// A scanner holding the file open on Windows, or a filesystem without plain renames: assembly still works.
			LOGGER.debug("Could not move the one-tile object {} into place, assembling it instead", data, couldNotMove);
			return false;
		}
	}

	/** A fresh held name inside the slice directory; held objects are never tiles, so no reader counts them as progress. */
	public static Path newHeldFile(Path directory) {
		return directory.resolve(HELD_PREFIX + UUID.randomUUID() + HELD_SUFFIX);
	}

	public static List<Path> heldFiles(Path directory) throws IOException {
		List<Path> held = new ArrayList<>();
		if (!Files.isDirectory(directory)) return held;
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, HELD_PREFIX + "*" + HELD_SUFFIX)) {
			for (Path file : files) {
				if (Files.isRegularFile(file)) held.add(file);
			}
		}
		return held;
	}

	/** Drops every tile artifact of a promoted object: slice names and commit markers, leaving temps to the directory sweep. */
	public static void deleteTiles(Path directory, long fileSize) throws IOException {
		for (long start = 0; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) {
			Files.deleteIfExists(sliceFile(directory, start));
			Files.deleteIfExists(doneFile(directory, start));
			Files.deleteIfExists(progressFile(directory, start));
		}
	}

	public static OutputStream writer(Path directory, long fileSize, long absStart) throws IOException {
		Files.createDirectories(directory);
		SliceGuard guard = acquireSlice(directory);
		try {
			return new DataWriter(directory, fileSize, absStart, guard);
		} catch (IOException | RuntimeException failure) {
			guard.close();
			throw failure;
		}
	}

	public static void delete(Path directory) {
		try {
			if (directory != null) FileTrees.delete(directory);
		} catch (IOException ignored) {
			// Best-effort cleanup of resume state.
		}
	}

	public static DeletionReceipt wipeSliceDirectories(Path stagingRoot) throws IOException {
		return wipeSliceDirectories(stagingRoot, Set.of());
	}

	/** Wipes stale slice directories while keeping every guarded acquisition and any hash in the caller's protected set. */
	public static DeletionReceipt wipeSliceDirectories(Path stagingRoot, Set<String> protectedHashes)
			throws IOException {
		long count = 0;
		long bytes = 0;
		for (Path slice : staleSlices(stagingRoot, protectedHashes)) {
			long size = directoryBytes(slice);
			FileTrees.delete(slice);
			count++;
			bytes += size;
		}
		return new DeletionReceipt(count, bytes);
	}

	/** The bytes {@link #wipeSliceDirectories(Path, Set)} would free. */
	public static long staleSliceBytes(Path stagingRoot, Set<String> protectedHashes) throws IOException {
		long bytes = 0;
		for (Path slice : staleSlices(stagingRoot, protectedHashes)) bytes += directoryBytes(slice);
		return bytes;
	}

	private static List<Path> staleSlices(Path stagingRoot, Set<String> protectedHashes) throws IOException {
		if (!Files.isDirectory(stagingRoot)) return List.of();
		List<Path> stale = new ArrayList<>();
		try (DirectoryStream<Path> children = Files.newDirectoryStream(stagingRoot)) {
			for (Path child : children) {
				if (!isSliceDirectory(child) || isSliceGuarded(child)) continue;
				if (!protectedHashes.contains(child.getFileName().toString())) stale.add(child);
			}
		}
		return stale;
	}

	public static void keepOnly(Path stagingRoot, Set<String> needed) throws IOException {
		for (Path slice : staleSlices(stagingRoot, needed)) FileTrees.delete(slice);
	}

	private static boolean isSliceDirectory(Path path) {
		return Files.isDirectory(path) && HashUtils.isCanonicalSha1(path.getFileName().toString());
	}

	private static long directoryBytes(Path directory) throws IOException {
		long bytes = 0;
		try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
			for (Path file : files) {
				if (Files.isRegularFile(file)) bytes += Files.size(file);
			}
		}
		return bytes;
	}

	/** Writes a sequential body straight at its absolute offsets in the data file, committing each tile it completes. */
	private static final class DataWriter extends OutputStream {
		private final Path directory;
		private final Path data;
		private final long fileSize;
		private final Tiles known;
		private final SliceGuard guard;
		private long pos;
		private FileChannel channel;

		DataWriter(Path directory, long fileSize, long absStart, SliceGuard guard) throws IOException {
			this.directory = directory;
			this.data = dataFile(directory);
			this.fileSize = fileSize;
			this.guard = guard;
			this.pos = absStart;
			// One listing decides which tiles somebody else already filled; a tile filled mid-stream is simply rewritten
			// with the same object bytes.
			this.known = scan(directory, fileSize);
		}

		@Override
		public void write(int value) throws IOException {
			write(new byte[]{(byte) value}, 0, 1);
		}

		@Override
		public void write(byte[] bytes, int offset, int length) throws IOException {
			while (length > 0) {
				if (pos >= fileSize) return;
				long start = sliceStart(pos);
				long end = start + sliceLength(start, fileSize);
				if (known.whole(start)) {
					// A whole tile is never rewritten: its bytes already sit at their offsets, so the stream consumes
					// the part of its input that falls inside the tile and moves on to the next one.
					int skip = (int) Math.min(length, end - pos);
					pos += skip;
					offset += skip;
					length -= skip;
					continue;
				}
				if (channel == null) channel = LocalFileWriter.channelAt(data, pos);
				int chunk = (int) Math.min(length, end - pos);
				ByteBuffer buffer = ByteBuffer.wrap(bytes, offset, chunk);
				while (buffer.hasRemaining()) channel.write(buffer);
				pos += chunk;
				offset += chunk;
				length -= chunk;
				if (pos == end) {
					closeChannel();
					commit(directory, start, fileSize);
				}
			}
		}

		@Override
		public void close() throws IOException {
			try {
				closeChannel();
				recordFrontier();
			} finally {
				guard.close();
			}
		}

		private void closeChannel() throws IOException {
			if (channel == null) return;
			FileChannel open = channel;
			channel = null;
			open.close();
		}

		private void recordFrontier() throws IOException {
			if (pos <= 0 || pos >= fileSize) return;
			long start = sliceStart(pos);
			if (pos == start) return;
			noteProgress(directory, start, fileSize, pos - start);
		}
	}
}
