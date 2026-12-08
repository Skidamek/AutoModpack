package pl.skidam.automodpack_core.json;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.FileTrees;

/** An append-only file of compact JSON lines: one decoder, one torn-tail rule, and a fate fixed by the document. */
public final class AppendLog {
	public enum Fate {
		UNIQUE, REBUILDABLE
	}

	/** A parser throws this for a line written by a newer schema; UNIQUE logs fail in place on it. */
	public static final class SchemaAheadException extends IllegalArgumentException {
		public SchemaAheadException(String message) {
			super(message);
		}
	}

	/** Unusable content, not a locked or missing file. Physical IO stays a plain IOException. */
	public static final class UnusableContentException extends IOException {
		private final long offset;

		public UnusableContentException(long offset, String message, Throwable cause) {
			super(message, cause);
			this.offset = offset;
		}

		public long offset() {
			return offset;
		}
	}

	@FunctionalInterface
	public interface LineConsumer<V> {
		void accept(V value) throws IOException;
	}

	private enum Kind {
		NONE, TORN, UNTERMINATED_ENTRY, CORRUPT, SCHEMA_AHEAD
	}

	private record Scan(long intactEnd, long failedAt, Kind kind, Throwable cause, boolean missing) {}

	private static final Logger LOGGER = LogManager.getLogger(AppendLog.class);
	private static final int CHUNK = 8192;

	private final Path file;
	private final String description;
	private final Fate fate;
	private final Path lockPath;

	public AppendLog(Path file, String description, Fate fate) {
		this.file = Objects.requireNonNull(file, "file");
		this.description = Objects.requireNonNull(description, "description");
		this.fate = Objects.requireNonNull(fate, "fate");
		this.lockPath = file.resolveSibling(file.getFileName().toString() + ".lock");
	}

	public Path file() {
		return file;
	}

	/** Locked. Repairs the tail and applies the fate; returns the usable entries in file order. Returns empty without locking when the file is absent. */
	public <V> List<V> read(Function<String, V> parser) throws IOException {
		Objects.requireNonNull(parser, "parser");
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return List.of();
		return FileLocks.withLock(lockPath, () -> {
			List<V> values = new ArrayList<>();
			Scan scan = scan(parser, values::add, false);
			if (scan.missing()) return List.of();
			repair(scan, values);
			return List.copyOf(values);
		});
	}

	/** Never writes and never locks. Ignores a torn tail. Corruption throws UnusableContentException. */
	public <V> List<V> observe(Function<String, V> parser) throws IOException {
		Objects.requireNonNull(parser, "parser");
		List<V> values = new ArrayList<>();
		Scan scan = scan(parser, values::add, false);
		if (scan.missing()) return List.of();
		reject(scan);
		return List.copyOf(values);
	}

	/** Same as observe, but streams each entry to the consumer instead of collecting them. */
	public <V> void observeEach(Function<String, V> parser, LineConsumer<V> consumer) throws IOException {
		Objects.requireNonNull(parser, "parser");
		Objects.requireNonNull(consumer, "consumer");
		Scan scan = scan(parser, consumer, false);
		if (scan.missing()) return;
		reject(scan);
	}

	/** Locked. Repairs only the tail, then appends one compact line and forces it. */
	public void append(Object entry) throws IOException {
		Objects.requireNonNull(entry, "entry");
		String line = ConfigTools.COMPACT.toJson(entry);
		FileLocks.withLock(lockPath, () -> {
			if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
				repairTailLocked();
			}
			appendLine(file, line);
			return null;
		});
	}

	/** Locked. Replaces the whole file with the given entries, one compact line each, via DurableFiles.writeAtomic. */
	public void rewrite(List<?> entries) throws IOException {
		Objects.requireNonNull(entries, "entries");
		StringBuilder text = new StringBuilder();
		for (Object entry : entries) text.append(ConfigTools.COMPACT.toJson(entry)).append('\n');
		FileLocks.withLock(lockPath, () -> {
			DurableFiles.writeAtomic(file, text.toString().getBytes(StandardCharsets.UTF_8));
			return null;
		});
	}

	/** Reads a file that must be complete, such as a fetched artifact: a torn tail counts as unusable. Never writes. */
	public static <V> List<V> parseComplete(Path file, String description, Function<String, V> parser)
			throws IOException {
		Objects.requireNonNull(file, "file");
		Objects.requireNonNull(description, "description");
		Objects.requireNonNull(parser, "parser");
		AppendLog log = new AppendLog(file, description, Fate.UNIQUE);
		List<V> values = new ArrayList<>();
		Scan scan = log.scan(parser, values::add, true);
		if (scan.missing()) return List.of();
		switch (scan.kind()) {
			case CORRUPT, SCHEMA_AHEAD -> throw log.unusable(scan);
			default -> {
			}
		}
		return List.copyOf(values);
	}

	private <V> void repair(Scan scan, List<V> values) throws IOException {
		switch (scan.kind()) {
			case NONE -> {
			}
			case TORN -> {
				LOGGER.warn(
						"{} {} ends in a torn line after {} intact entries; dropping the last bytes and keeping the intact prefix",
						description, file, values.size());
				truncate(file, scan.failedAt());
			}
			case UNTERMINATED_ENTRY -> appendNewline();
			case CORRUPT -> {
				if (fate == Fate.REBUILDABLE || scan.failedAt() == 0) {
					DurableFiles.setAside(file, description, unusable(scan));
					values.clear();
					return;
				}
				Path copy = file
						.resolveSibling(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER + UUID.randomUUID());
				DurableFiles.copy(file, copy);
				truncate(file, scan.failedAt());
				LOGGER.error(
						"{} {} has corrupt content at byte {}; kept the {} entries before it and copied the whole file to {}",
						description, file, scan.failedAt(), values.size(), copy);
			}
			case SCHEMA_AHEAD -> {
				if (fate == Fate.UNIQUE) throw newerSchema();
				DurableFiles.setAside(file, description, unusable(scan));
				values.clear();
			}
		}
	}

	private void reject(Scan scan) throws IOException {
		switch (scan.kind()) {
			case CORRUPT -> throw unusable(scan);
			case SCHEMA_AHEAD -> {
				if (fate == Fate.UNIQUE) throw newerSchema();
				throw unusable(scan);
			}
			default -> {
			}
		}
	}

	private UnusableContentException unusable(Scan scan) {
		if (scan.kind() == Kind.SCHEMA_AHEAD && scan.cause() != null && scan.cause().getMessage() != null) {
			return new UnusableContentException(scan.failedAt(), scan.cause().getMessage(), scan.cause());
		}
		String reason = scan.kind() == Kind.TORN
				? "Torn " + description + " line at byte " + scan.failedAt() + " in " + file
				: "Corrupt " + description + " at byte " + scan.failedAt() + " in " + file;
		return new UnusableContentException(scan.failedAt(), reason, scan.cause());
	}

	private IOException newerSchema() {
		return new IOException(
				description + " was written by a newer AutoModpack; it is left untouched and nothing is written to it: "
						+ file);
	}

	private <V> Scan scan(Function<String, V> parser, LineConsumer<V> sink, boolean completeOnly) throws IOException {
		BasicFileAttributes attributes;
		try {
			attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		} catch (NoSuchFileException missing) {
			return new Scan(0, -1, Kind.NONE, null, true);
		}
		if (!attributes.isRegularFile()) return new Scan(0, 0, Kind.CORRUPT, null, false);
		long size = attributes.size();
		ByteArrayOutputStream current = new ByteArrayOutputStream();
		long position = 0;
		long lineStart = 0;
		long intactEnd = 0;
		try (InputStream stream = new BufferedInputStream(boundedPrefix(Files.newInputStream(file), size), 1 << 16)) {
			byte[] buffer = new byte[CHUNK];
			int count;
			while ((count = stream.read(buffer)) >= 0) {
				int offset = 0;
				while (offset < count) {
					int newline = -1;
					for (int index = offset; index < count; index++) {
						if (buffer[index] == '\n') {
							newline = index;
							break;
						}
					}
					if (newline < 0) {
						// No line ends in this chunk: carry the bytes and keep the exact absolute offset for a torn tail.
						current.write(buffer, offset, count - offset);
						position += count - offset;
						break;
					}
					current.write(buffer, offset, newline - offset);
					String line = decode(current.toByteArray());
					if (line == null) return new Scan(intactEnd, lineStart, Kind.CORRUPT, null, false);
					if (!line.isBlank()) {
						try {
							sink.accept(parser.apply(line));
						} catch (SchemaAheadException ahead) {
							return new Scan(intactEnd, lineStart, Kind.SCHEMA_AHEAD, ahead, false);
						} catch (IllegalArgumentException | JsonParseException corrupt) {
							return new Scan(intactEnd, lineStart, Kind.CORRUPT, corrupt, false);
						}
					}
					current.reset();
					position += newline - offset + 1;
					offset = newline + 1;
					lineStart = position;
					intactEnd = position;
				}
			}
		} catch (NoSuchFileException missing) {
			return new Scan(intactEnd, -1, Kind.NONE, null, true);
		}
		byte[] tail = current.toByteArray();
		if (tail.length == 0) return new Scan(intactEnd, -1, Kind.NONE, null, false);
		String text = decode(tail);
		if (text == null) return torn(completeOnly, intactEnd, lineStart);
		if (text.isBlank()) return new Scan(intactEnd, -1, Kind.NONE, null, false);
		if (!isJsonObject(text)) return torn(completeOnly, intactEnd, lineStart);
		try {
			sink.accept(parser.apply(text));
		} catch (SchemaAheadException ahead) {
			return new Scan(intactEnd, lineStart, Kind.SCHEMA_AHEAD, ahead, false);
		} catch (IllegalArgumentException | JsonParseException corrupt) {
			return new Scan(intactEnd, lineStart, Kind.CORRUPT, corrupt, false);
		}
		return new Scan(position, -1, Kind.UNTERMINATED_ENTRY, null, false);
	}

	private Scan torn(boolean completeOnly, long intactEnd, long tailStart) throws UnusableContentException {
		if (completeOnly) {
			throw new UnusableContentException(
					tailStart, "Torn " + description + " line at byte " + tailStart + " in " + file, null);
		}
		return new Scan(intactEnd, tailStart, Kind.TORN, null, false);
	}

	/** One strict decoder: a line that is not valid UTF-8 is undecodable, never silently replaced. */
	private static String decode(byte[] bytes) {
		try {
			return StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes))
					.toString();
		} catch (CharacterCodingException invalidText) {
			return null;
		}
	}

	private static boolean isJsonObject(String line) {
		try {
			return JsonParser.parseString(line).isJsonObject();
		} catch (JsonParseException | IllegalStateException notComplete) {
			return false;
		}
	}

	private void repairTailLocked() throws IOException {
		BasicFileAttributes attributes;
		try {
			attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		} catch (NoSuchFileException missing) {
			return;
		}
		if (!attributes.isRegularFile()) {
			throw new UnusableContentException(0, description + " is not a regular file: " + file, null);
		}
		long tailStart = finalLineStart(file);
		long size = attributes.size();
		if (size <= tailStart) return;
		byte[] tail = readRange(file, tailStart, size);
		String text = decode(tail);
		if (text != null) {
			try {
				if (JsonParser.parseString(text).isJsonObject()) {
					appendNewline();
					return;
				}
			} catch (JsonParseException | IllegalStateException notComplete) {
				// fall through: the tail is not a complete entry
			}
		}
		LOGGER.warn("{} {} ends in a torn line; dropping the last bytes before the next append", description, file);
		truncate(file, tailStart);
	}

	/** Caps the stream to the byte prefix present when the read began, so a concurrent append cannot split one line across two reads. */
	private static InputStream boundedPrefix(InputStream delegate, long limit) {
		return new InputStream() {
			private long remaining = limit;

			@Override
			public int read() throws IOException {
				if (remaining <= 0) return -1;
				int value = delegate.read();
				if (value >= 0) remaining--;
				return value;
			}

			@Override
			public int read(byte[] buffer, int offset, int length) throws IOException {
				if (remaining <= 0) return -1;
				int allowed = (int) Math.min(length, remaining);
				int read = delegate.read(buffer, offset, allowed);
				if (read > 0) remaining -= read;
				return read;
			}

			@Override
			public void close() throws IOException {
				delegate.close();
			}
		};
	}

	/** Byte offset just past the last newline, which is where a torn final line begins. */
	private static long finalLineStart(Path file) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			long size = channel.size();
			ByteBuffer buffer = ByteBuffer.allocate(CHUNK);
			long position = size;
			while (position > 0) {
				int wanted = (int) Math.min(buffer.capacity(), position);
				position -= wanted;
				buffer.clear().limit(wanted);
				int read = 0;
				while (read < wanted) {
					int count = channel.read(buffer, position + read);
					if (count < 0) break;
					read += count;
				}
				for (int index = read - 1; index >= 0; index--) {
					if (buffer.get(index) == '\n') return position + index + 1;
				}
			}
			return 0;
		}
	}

	private static byte[] readRange(Path file, long start, long end) throws IOException {
		long length = end - start;
		// The tail of a log is bounded by one line, but a corrupt offset must fail loudly instead of allocating a huge array.
		if (length < 0 || length > Integer.MAX_VALUE) {
			throw new IOException("Unreasonable byte range " + start + ".." + end + " in " + file);
		}
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			ByteBuffer buffer = ByteBuffer.allocate((int) length);
			long position = start;
			while (buffer.hasRemaining()) {
				int read = channel.read(buffer, position);
				if (read < 0) break;
				position += read;
			}
			return Arrays.copyOf(buffer.array(), buffer.position());
		}
	}

	/** Repairs the torn tail away, so later appends and the served file start from the intact prefix. */
	private static void truncate(Path file, long intactBytes) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
			channel.truncate(intactBytes);
			channel.force(true);
		}
	}

	private void appendNewline() throws IOException {
		Files.writeString(file, "\n", StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
		force(file);
	}

	/** Appends one line durably: the bytes reach stable storage before the call returns, so a crash never corrupts the journal head. */
	private static void appendLine(Path file, String line) throws IOException {
		Files.createDirectories(file.getParent());
		boolean existedBefore = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
		ByteBuffer buffer = ByteBuffer.wrap((line + "\n").getBytes(StandardCharsets.UTF_8));
		// One open serves the whole append; a separate Files.writeString plus force() opened the file twice and could
		// interleave with another writer between the write and the force.
		try (FileChannel channel = FileChannel
				.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
			while (buffer.hasRemaining()) channel.write(buffer);
			channel.force(false);
		}
		// A newly created log's name lives in its directory entry, so that entry needs its own barrier.
		if (!existedBefore) FileTrees.forceDirectory(file.getParent());
	}

	private static void force(Path file) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
			channel.force(true);
		}
	}
}
