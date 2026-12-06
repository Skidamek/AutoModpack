package pl.skidam.automodpack_core.json;

import java.io.IOException;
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
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import com.google.gson.Gson;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.JsonLines;
import pl.skidam.automodpack_core.fs.OsPaths;

/**
 * The three fates a persisted JSON document can have, declared once instead of repeated by every owner. A {@link Unique}
 * document is irreplaceable history: unusable bytes fail in place forever until a human moves, fixes, or deletes them,
 * so the evidence is never silently lost. A {@link Rebuildable} document is regenerable state: unusable bytes are set
 * aside as evidence with a loud log and read as missing, so the next boot can rebuild. A {@link Journal} is an
 * append-only sequence of such documents: a torn final line is a crash artifact and is ignored, while anything else
 * unusable is set aside. Every locked operation takes the cross-process {@link FileLocks} lock, and every write goes
 * through {@link DurableFiles} with the exact Gson instance that produced the historical bytes.
 */
public final class Durable {
	private Durable() {}

	/** The two serialized shapes this codebase writes: pretty user-facing documents and compact machine documents. */
	public enum Format {
		PRETTY(ConfigTools.GSON),
		COMPACT(ConfigTools.COMPACT);

		private final Gson gson;

		Format(Gson gson) {
			this.gson = gson;
		}

		public Gson gson() {
			return gson;
		}
	}

	/**
	 * Declaration options shared by every document: {@code format} picks the byte-identical historical serializer and
	 * {@code lockPath} shares one lock with sibling files instead of taking the default sibling {@code <name>.lock}.
	 */
	public record Options(Format format, Path lockPath) {
		public Options {
			format = format == null ? Format.PRETTY : format;
		}

		public static Options defaults() {
			return new Options(Format.PRETTY, null);
		}

		public static Options compact() {
			return new Options(Format.COMPACT, null);
		}

		public Options withLockPath(Path lockPath) {
			return new Options(format, lockPath);
		}
	}

	/** An irreplaceable document: missing is empty, and unusable content fails in place with its cause instead of moving anything. */
	public static final class Unique<T> extends Settable<T> {
		Unique(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(file, type, description, validator, options);
		}

		@Override
		public Optional<T> readUnlocked() throws IOException {
			try {
				return readDocument();
			} catch (Unusable unusable) {
				throw new IOException(description + " is unusable at " + file + "; it fails in place until a human moves, fixes, or deletes it", unusable);
			}
		}
	}

	/** Regenerable state: missing is empty, and unusable content is set aside with a loud log and read as empty. */
	public static final class Rebuildable<T> extends Settable<T> {
		Rebuildable(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(file, type, description, validator, options);
		}

		@Override
		public Optional<T> readUnlocked() throws IOException {
			try {
				return readDocument();
			} catch (Unusable unusable) {
				DurableFiles.setAside(file, description, unusable);
				return Optional.empty();
			}
		}
	}

	/**
	 * An append-only sequence of compact JSON lines. {@link #snapshot()} reads only the bytes present when it started,
	 * so a concurrent append can neither tear a line into the result nor make the read fail; a torn final line is
	 * ignored as a crash artifact. Unusable content before that tail is set aside as evidence.
	 */
	public static final class Journal<T> extends Document<T> {
		Journal(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(file, type, description, validator, options);
		}

		/** Appends one line durably, repairing a torn tail first so the new entry can never fuse onto a crashed one. */
		public void append(T value) throws IOException {
			T validated = validate(value);
			FileLocks.withLock(lockPath, () -> {
				repairTailLocked();
				JsonLines.appendLine(file, ConfigTools.COMPACT.toJson(validated));
				return null;
			});
		}

		/** Reads the intact lines as they were when the snapshot started, ignoring a torn final line instead of repairing it. */
		public List<T> snapshot() throws IOException {
			BasicFileAttributes attributes;
			try {
				attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			} catch (NoSuchFileException missing) {
				return List.of();
			}
			try {
				if (!attributes.isRegularFile()) throw new Unusable(description + " is not a regular file: " + file, null);
				return List.copyOf(parseCompleteLines(readPrefix(file, attributes.size())));
			} catch (NoSuchFileException missing) {
				return List.of();
			} catch (Unusable unusable) {
				DurableFiles.setAside(file, description, unusable);
				return List.of();
			}
		}

		/**
		 * The canonical read through a caller parser, for journals whose lines do not bind to one type: a torn final
		 * line is repaired away, unusable content is set aside as evidence, and only the intact prefix is returned.
		 */
		public <V> List<V> read(Function<String, V> parser) throws IOException {
			return read(parser, true, true);
		}

		/** Reads through a caller parser while ignoring, never repairing, a torn final line for a reader that may race an append. */
		public <V> List<V> observe(Function<String, V> parser) throws IOException {
			return read(parser, false, true);
		}

		/** Reads through a caller parser and repairs a torn tail, without setting anything aside, for a sweep that must refuse instead. */
		public <V> List<V> readWithoutAside(Function<String, V> parser) throws IOException {
			return read(parser, true, false);
		}

		/** Reads through a caller parser, ignoring a torn final line and without setting anything aside. */
		public <V> List<V> observeWithoutAside(Function<String, V> parser) throws IOException {
			return read(parser, false, false);
		}

		private <V> List<V> read(Function<String, V> parser, boolean repair, boolean aside) throws IOException {
			Objects.requireNonNull(parser, "parser");
			try {
				return repair ? JsonLines.read(file, description, parser, true) : JsonLines.readIgnoringTornTail(file, description, parser);
			} catch (JsonLines.UnusableContentException unusable) {
				if (!aside) throw unusable;
				DurableFiles.setAside(file, description, unusable);
				return List.of();
			}
		}

		/** Repairs a torn final line away under the lock, restoring a missing newline after a complete entry. */
		public void repairTail() throws IOException {
			FileLocks.withLock(lockPath, () -> {
				repairTailLocked();
				return null;
			});
		}

		private void repairTailLocked() throws IOException {
			if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return;
			try {
				BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				if (!attributes.isRegularFile()) throw new Unusable(description + " is not a regular file: " + file, null);
				byte[] bytes = Files.readAllBytes(file);
				int lineStart = 0;
				int lineNumber = 0;
				for (int index = 0; index < bytes.length; index++) {
					if (bytes[index] != '\n') continue;
					lineNumber++;
					String line = decode(bytes, lineStart, index - lineStart, lineNumber);
					lineStart = index + 1;
					if (line.isBlank()) continue;
					parseLine(line, lineNumber);
				}
				if (lineStart < bytes.length) {
					String tail = decodeOrNull(bytes, lineStart, bytes.length - lineStart);
					if (tail != null && (tail.isBlank() || parses(tail, lineNumber + 1))) {
						Files.writeString(file, "\n", StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
					} else {
						truncate(file, lineStart);
					}
				}
			} catch (Unusable unusable) {
				DurableFiles.setAside(file, description, unusable);
			}
		}

		private List<T> parseCompleteLines(byte[] bytes) throws Unusable {
			List<T> values = new ArrayList<>();
			int lineStart = 0;
			int lineNumber = 0;
			for (int index = 0; index < bytes.length; index++) {
				if (bytes[index] != '\n') continue;
				lineNumber++;
				String line = decode(bytes, lineStart, index - lineStart, lineNumber);
				lineStart = index + 1;
				if (line.isBlank()) continue;
				values.add(parseLine(line, lineNumber));
			}
			return values;
		}

		private T parseLine(String line, int lineNumber) throws Unusable {
			try {
				return validate(ConfigTools.parse(line, type));
			} catch (RuntimeException unusable) {
				throw new Unusable(description + " line " + lineNumber + " is unusable: " + file, unusable);
			}
		}

		private boolean parses(String line, int lineNumber) {
			try {
				parseLine(line, lineNumber);
				return true;
			} catch (Unusable unusable) {
				return false;
			}
		}

		private String decode(byte[] bytes, int offset, int length, int lineNumber) throws Unusable {
			String line = decodeOrNull(bytes, offset, length);
			if (line == null) throw new Unusable(description + " line " + lineNumber + " is not valid UTF-8: " + file, null);
			return line;
		}

		private static String decodeOrNull(byte[] bytes, int offset, int length) {
			try {
				return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
						.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
			} catch (CharacterCodingException invalidText) {
				return null;
			}
		}
	}

	/** The shared declaration and locked-operation surface of every fate. */
	private abstract static class Document<T> {
		protected final Path file;
		protected final Class<T> type;
		protected final String description;
		protected final UnaryOperator<T> validator;
		protected final Format format;
		protected final Path lockPath;

		Document(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			this.file = Objects.requireNonNull(file, "file");
			this.type = Objects.requireNonNull(type, "type");
			this.description = Objects.requireNonNull(description, "description");
			this.validator = validator == null ? UnaryOperator.identity() : validator;
			Options resolved = options == null ? Options.defaults() : options;
			this.format = resolved.format();
			this.lockPath = resolved.lockPath() == null ? file.resolveSibling(file.getFileName().toString() + ".lock") : resolved.lockPath();
		}

		public Path file() {
			return file;
		}

		public Path lockPath() {
			return lockPath;
		}

		/** Writes while the caller already holds {@link #lockPath()}, the symmetric partner of {@link Settable#readUnlocked()}. */
		public void writeUnlocked(T value) throws IOException {
			writeBytes(validate(value));
		}

		/**
		 * Writes while the caller already holds {@link #lockPath()} without applying the read validator, for a producer
		 * that guarantees its own shape and must persist an entry the reader only tolerates: the validating fate boundary
		 * is the read.
		 */
		public void writeUnlockedUnvalidated(T value) throws IOException {
			writeBytes(Objects.requireNonNull(value, "value"));
		}

		private void writeBytes(T value) throws IOException {
			OsPaths.requirePublishableConfig(file);
			byte[] bytes = format.gson().toJson(value).getBytes(StandardCharsets.UTF_8);
			DurableFiles.writeAtomic(file, bytes);
		}

		protected T validate(T value) {
			T validated = validator.apply(Objects.requireNonNull(value, "value"));
			if (validated == null) throw new IllegalArgumentException(description + " validated to null");
			return validated;
		}

		/** Missing is empty; unusable content and a non-regular path raise {@link Unusable} so each fate decides its response. */
		protected Optional<T> readDocument() throws IOException, Unusable {
			BasicFileAttributes attributes;
			try {
				attributes = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
			} catch (NoSuchFileException missing) {
				return Optional.empty();
			}
			if (!attributes.isRegularFile()) throw new Unusable(description + " is not a regular file: " + file, null);
			String json;
			try {
				json = Files.readString(file, StandardCharsets.UTF_8);
			} catch (CharacterCodingException invalidText) {
				throw new Unusable(description + " is not valid UTF-8: " + file, invalidText);
			} catch (NoSuchFileException missing) {
				return Optional.empty();
			}
			try {
				if (json.isBlank()) throw new IllegalArgumentException(description + " is empty: " + file);
				return Optional.of(validate(ConfigTools.parse(json, type)));
			} catch (RuntimeException unusable) {
				throw new Unusable(description + " is unusable: " + file, unusable);
			}
		}
	}

	/** A document that can be replaced whole: the locked read, write, and read-modify-write surface. */
	private abstract static class Settable<T> extends Document<T> {
		Settable(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(file, type, description, validator, options);
		}

		/** Reads under the cross-process lock. */
		public Optional<T> read() throws IOException {
			return FileLocks.withLock(lockPath, this::readUnlocked);
		}

		/** Reads while the caller already holds {@link #lockPath()}, or when a single process is the only writer. */
		public abstract Optional<T> readUnlocked() throws IOException;

		/** Writes under the cross-process lock, replacing the document atomically and durably. */
		public void write(T value) throws IOException {
			FileLocks.withLock(lockPath, () -> {
				writeUnlocked(value);
				return null;
			});
		}

		/** Reads, folds the current or supplied default value, and writes it back in one locked operation. */
		public T update(Supplier<T> defaultSupplier, UnaryOperator<T> transform) throws IOException {
			Objects.requireNonNull(defaultSupplier, "defaultSupplier");
			Objects.requireNonNull(transform, "transform");
			return FileLocks.withLock(lockPath, () -> {
				T current = readUnlocked().orElseGet(defaultSupplier);
				T updated = transform.apply(current);
				writeUnlocked(updated);
				return updated;
			});
		}

		/** Updates a document that must already exist; a missing document is a contract break, never a silent default. */
		public T update(UnaryOperator<T> transform) throws IOException {
			return update(() -> {
				throw new IllegalStateException(description + " is missing: " + file);
			}, transform);
		}
	}

	/** Content the document's owner refuses to interpret: never physical IO, which stays a plain {@link IOException}. */
	private static final class Unusable extends Exception {
		Unusable(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private static byte[] readPrefix(Path file, long length) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			long size = Math.min(channel.size(), length);
			if (size > Integer.MAX_VALUE - 8) throw new IOException("Journal is too large to snapshot: " + file);
			ByteBuffer buffer = ByteBuffer.allocate((int) size);
			long position = 0;
			while (position < size) {
				int read = channel.read(buffer, position);
				if (read < 0) break;
				position += read;
			}
			return Arrays.copyOf(buffer.array(), buffer.position());
		}
	}

	private static void truncate(Path file, long intactBytes) throws IOException {
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
			channel.truncate(intactBytes);
			channel.force(true);
		}
	}

	public static <T> Unique<T> unique(Path file, Class<T> type, String description) {
		return unique(file, type, description, null, Options.defaults());
	}

	public static <T> Unique<T> unique(Path file, Class<T> type, String description, UnaryOperator<T> validator) {
		return unique(file, type, description, validator, Options.defaults());
	}

	public static <T> Unique<T> unique(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
		return new Unique<>(file, type, description, validator, options);
	}

	public static <T> Rebuildable<T> rebuildable(Path file, Class<T> type, String description) {
		return rebuildable(file, type, description, null, Options.defaults());
	}

	public static <T> Rebuildable<T> rebuildable(Path file, Class<T> type, String description, UnaryOperator<T> validator) {
		return rebuildable(file, type, description, validator, Options.defaults());
	}

	public static <T> Rebuildable<T> rebuildable(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
		return new Rebuildable<>(file, type, description, validator, options);
	}

	public static <T> Journal<T> journal(Path file, Class<T> type, String description) {
		return journal(file, type, description, null);
	}

	public static <T> Journal<T> journal(Path file, Class<T> type, String description, UnaryOperator<T> validator) {
		return new Journal<>(file, type, description, validator, Options.compact());
	}
}
