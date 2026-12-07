package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.DeletionReceipt;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Incomplete objects live as a directory of slices: {@code staging/<sha1>/<offset>} is one whole 4 MiB tile. A tile
 * being written is {@code <offset>.tmp} and only takes its final name once every byte is on disk, so a slice at its
 * final name is whole and nothing else: coverage is the directory listing, and contention on a tile is settled by the
 * rename because the first writer to finish takes the name.
 */
public final class PartialResume {

	private static final Logger LOGGER = LogManager.getLogger();

	private static final int ASSEMBLY_BUFFER = 256 * 1024;

	private static final String HELD_PREFIX = ".held.";
	private static final String HELD_SUFFIX = ".obj";

	private static final String HOST_SUFFIX = ".host" + DurableFiles.TEMPORARY_SUFFIX;

	private PartialResume() {}

	/**
	 * The Content-Range start of a 2xx answer, which must equal the requested offset; a missing header or a start past it
	 * means the stored partial is stale and the retry starts from zero, while an unparseable header is a broken peer.
	 */
	public static long requireResumeStart(int status, String contentRange, long offset) throws IOException {
		if (contentRange == null) throw HttpStatusException.staleResume(status);
		String spec = contentRange.trim();
		int dash = spec.indexOf('-');
		long start;
		try {
			if (!spec.startsWith("bytes ") || dash < 0) throw new NumberFormatException();
			start = Long.parseLong(spec.substring("bytes ".length(), dash).trim());
		} catch (NumberFormatException e) {
			throw new IOException("Unparseable Content-Range: " + contentRange);
		}
		if (start != offset) throw HttpStatusException.staleResume(status);
		return start;
	}

	public static Path directory(Path stagingRoot, String sha1) {
		return stagingRoot.resolve(HashUtils.normalizeSha1(sha1));
	}

	public static Path sliceFile(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart));
	}

	public static Path sliceTemp(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart) + DurableFiles.TEMPORARY_SUFFIX);
	}

	/** A host take's own temp for the same tile: both sides write the same bytes, and the rename decides which copy is kept. */
	public static Path sliceHostTemp(Path directory, long sliceStart) {
		return directory.resolve(Long.toString(sliceStart) + HOST_SUFFIX);
	}

	public static long sliceStart(long offset) {
		return offset / NetUtils.WIRE_CHUNK_BYTES * (long) NetUtils.WIRE_CHUNK_BYTES;
	}

	public static long sliceLength(long sliceStart, long fileSize) {
		return Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - sliceStart);
	}

	/**
	 * One listing of an object's slice directory. A tile is whole only at its final name and exact size; its own temp counts
	 * up to one byte short of whole, so only the rename makes a tile whole. Host temps and held objects never count.
	 */
	public static final class Tiles {
		private final long fileSize;
		private final long[] present; // by tile index: the bytes on disk under the rule above

		private Tiles(long fileSize, long[] present) {
			this.fileSize = fileSize;
			this.present = present;
		}

		public long present(long tileStart) {
			return present[(int) (tileStart / NetUtils.WIRE_CHUNK_BYTES)];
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
			for (long start = sliceStart(offset) + NetUtils.WIRE_CHUNK_BYTES; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) {
				if (whole(start)) return start;
			}
			return fileSize;
		}
	}

	/** Reads the slice directory once; a missing directory is an empty object. Never creates the directory. */
	public static Tiles scan(Path directory, long fileSize) throws IOException {
		int count = fileSize <= 0 ? 0 : Math.toIntExact((fileSize - 1) / NetUtils.WIRE_CHUNK_BYTES + 1);
		long[] present = new long[count];
		if (count == 0 || !Files.isDirectory(directory)) return new Tiles(fileSize, present);
		try {
			Files.walkFileTree(directory, Set.of(), 1, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
					if (!attributes.isRegularFile()) return FileVisitResult.CONTINUE;
					String name = file.getFileName().toString();
					boolean temp = name.endsWith(DurableFiles.TEMPORARY_SUFFIX);
					long start = tileStartOf(temp ? name.substring(0, name.length() - DurableFiles.TEMPORARY_SUFFIX.length()) : name, fileSize);
					if (start < 0) return FileVisitResult.CONTINUE;
					int index = (int) (start / NetUtils.WIRE_CHUNK_BYTES);
					long expected = sliceLength(start, fileSize);
					if (temp) present[index] = Math.max(present[index], Math.min(attributes.size(), expected - 1));
					else if (attributes.size() == expected) present[index] = expected;
					else discardWrongTile(file, expected);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
					// A temp renamed or a tile deleted between the listing and its attributes: an undercount, which is safe.
					if (failure instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
					throw failure;
				}
			});
		} catch (NoSuchFileException gone) {
			return new Tiles(fileSize, new long[count]);
		}
		return new Tiles(fileSize, present);
	}

	/** The tile start a slice name stands for, or -1 for any other name (a host temp, a held object, a stray file). */
	private static long tileStartOf(String name, long fileSize) {
		if (name.isEmpty() || name.length() > 18) return -1;
		for (int i = 0; i < name.length(); i++) if (name.charAt(i) < '0' || name.charAt(i) > '9') return -1;
		long start = Long.parseLong(name);
		if (!Long.toString(start).equals(name) || start % NetUtils.WIRE_CHUNK_BYTES != 0 || start >= fileSize) return -1;
		return start;
	}

	/** A final name of the wrong size is never progress: it is removed so the tile is fetched again. */
	private static void discardWrongTile(Path tile, long expected) throws IOException {
		LOGGER.warn("Stored slice {} is not a whole {} byte tile; discarding it", tile.getFileName(), expected);
		Files.deleteIfExists(tile);
	}

	/** The whole length when the tile is whole and nothing when it is not; a wrong-sized final name is discarded, never read as progress. */
	public static long presentLength(Path slice, long expected) throws IOException {
		if (!Files.isRegularFile(slice)) return 0;
		if (Files.size(slice) == expected) return expected;
		discardWrongTile(slice, expected);
		return 0;
	}

	/** Moves a finished temp onto its tile name; losing the rename means the tile already holds the same bytes. */
	public static boolean promoteSlice(Path directory, long sliceStart, long fileSize) throws IOException {
		Path tile = sliceFile(directory, sliceStart);
		if (Files.isRegularFile(tile)) return false;
		long expected = sliceLength(sliceStart, fileSize);
		for (Path temp : List.of(sliceTemp(directory, sliceStart), sliceHostTemp(directory, sliceStart))) {
			if (!Files.isRegularFile(temp) || Files.size(temp) != expected) continue;
			try {
				Files.move(temp, tile);
				return true;
			} catch (FileAlreadyExistsException lost) {
				try {
					Files.deleteIfExists(temp);
				} catch (IOException ignored) {
				}
				return false;
			}
		}
		return false;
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

	/** Stitches the tiles and returns the SHA-1 of exactly the bytes written. */
	public static String assembleHashing(Path directory, Path destination, long fileSize) throws IOException {
		if (fileSize < 0) throw new IOException("Negative object size");
		if (!complete(directory, fileSize)) throw new IOException("Incomplete slices for " + directory.getFileName());
		Path parent = destination.getParent();
		if (parent != null) Files.createDirectories(parent);
		MessageDigest digest = HashUtils.newSha1Digest();
		byte[] buffer = new byte[ASSEMBLY_BUFFER];
		try (OutputStream out = Files.newOutputStream(destination)) {
			for (long start = 0; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) {
				try (InputStream in = Files.newInputStream(sliceFile(directory, start))) {
					int read;
					while ((read = in.read(buffer)) != -1) {
						digest.update(buffer, 0, read);
						out.write(buffer, 0, read);
					}
				}
			}
		}
		if (Files.size(destination) != fileSize) throw new IOException("Assembled object size does not match " + fileSize);
		return HexFormat.of().formatHex(digest.digest());
	}

	/** Moves the only tile of a one-tile object into place so the caller verifies without a copy; false leaves it for stitching. */
	public static boolean adoptSoleTile(Path directory, Path destination, long fileSize) throws IOException {
		if (fileSize <= 0 || fileSize > NetUtils.WIRE_CHUNK_BYTES) return false;
		Path tile = sliceFile(directory, 0);
		if (presentLength(tile, fileSize) != fileSize) return false;
		try {
			Files.move(tile, destination);
			return true;
		} catch (IOException couldNotMove) {
			// A scanner holding the tile open on Windows, or a filesystem without plain renames: stitching still works.
			LOGGER.debug("Could not move sole tile {} into place, stitching it instead", tile, couldNotMove);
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
			for (Path file : files) if (Files.isRegularFile(file)) held.add(file);
		}
		return held;
	}

	public static void deleteTiles(Path directory, long fileSize) throws IOException {
		for (long start = 0; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES) Files.deleteIfExists(sliceFile(directory, start));
	}

	public static OutputStream writer(Path directory, long fileSize, long absStart) throws IOException {
		Files.createDirectories(directory);
		return new SliceWriter(directory, fileSize, absStart);
	}

	public static void delete(Path directory) {
		try {
			if (directory != null) FileTrees.delete(directory);
		} catch (IOException ignored) {
		}
	}

	public static DeletionReceipt wipeSliceDirectories(Path stagingRoot) throws IOException {
		long count = 0;
		long bytes = 0;
		if (!Files.isDirectory(stagingRoot)) return new DeletionReceipt(0, 0);
		try (DirectoryStream<Path> children = Files.newDirectoryStream(stagingRoot)) {
			for (Path child : children) {
				if (!isSliceDirectory(child)) continue;
				long size = directoryBytes(child);
				FileTrees.delete(child);
				count++;
				bytes += size;
			}
		}
		return new DeletionReceipt(count, bytes);
	}

	public static void keepOnly(Path stagingRoot, Set<String> needed) throws IOException {
		if (!Files.isDirectory(stagingRoot)) return;
		try (DirectoryStream<Path> children = Files.newDirectoryStream(stagingRoot)) {
			for (Path child : children) {
				if (!isSliceDirectory(child)) continue;
				if (needed.contains(child.getFileName().toString())) continue;
				FileTrees.delete(child);
			}
		}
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

	private static final class SliceWriter extends OutputStream {
		private final Path directory;
		private final long fileSize;
		private long pos;
		private OutputStream current;
		private long currentStart;
		private long currentEnd;

		SliceWriter(Path directory, long fileSize, long absStart) {
			this.directory = directory;
			this.fileSize = fileSize;
			this.pos = absStart;
		}

		@Override
		public void write(int value) throws IOException {
			write(new byte[]{(byte) value}, 0, 1);
		}

		@Override
		public void write(byte[] bytes, int offset, int length) throws IOException {
			while (length > 0) {
				if (pos >= fileSize) return;
				if (current == null) {
					// Opens the tile this position falls in; a tile somebody else already finished whole is discarded from the stream.
					long start = sliceStart(pos);
					long expected = sliceLength(start, fileSize);
					currentStart = start;
					currentEnd = start + expected;
					if (presentLength(sliceFile(directory, start), expected) >= expected) {
						current = OutputStream.nullOutputStream();
					} else {
						long offsetInTile = pos - start;
						current = offsetInTile == 0 ? LocalFileWriter.open(sliceTemp(directory, start)) : LocalFileWriter.openAt(sliceTemp(directory, start), offsetInTile);
					}
				}
				int n = (int) Math.min(length, currentEnd - pos);
				current.write(bytes, offset, n);
				pos += n;
				offset += n;
				length -= n;
				if (pos == currentEnd) {
					// A full tile is named; one cut short stays a temp for the next open.
					current.close();
					current = null;
					promoteSlice(directory, currentStart, fileSize);
				}
			}
		}

		@Override
		public void close() throws IOException {
			if (current != null) current.close();
		}
	}
}
