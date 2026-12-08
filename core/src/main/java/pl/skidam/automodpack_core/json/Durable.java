package pl.skidam.automodpack_core.json;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import com.google.gson.Gson;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.fs.OsPaths;

/**
 * The two fates a persisted JSON document can have, declared once instead of repeated by every owner. A {@link Unique}
 * document is irreplaceable history: unusable bytes fail in place forever until a human moves, fixes, or deletes them,
 * so the evidence is never silently lost. A {@link Rebuildable} document is regenerable state: unusable bytes are set
 * aside as evidence with a loud log and read as missing, so the next boot can rebuild. Every locked operation takes
 * the cross-process {@link FileLocks} lock, and every write goes through {@link DurableFiles} with the exact Gson
 * instance that produced the historical bytes.
 */
public final class Durable {
	private Durable() {}

	/** The two serialized shapes this codebase writes: pretty user-facing documents and compact machine documents. */
	public enum Format {
		PRETTY(ConfigTools.GSON), COMPACT(ConfigTools.COMPACT);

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

	/** How unusable content is answered: fail in place, or set aside and read as missing. */
	private enum Fate {
		UNIQUE, REBUILDABLE
	}

	/** An irreplaceable document: missing is empty, and unusable content fails in place with its cause instead of moving anything. */
	public static final class Unique<T> extends Document<T> {
		Unique(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(Fate.UNIQUE, file, type, description, validator, options);
		}
	}

	/** Regenerable state: missing is empty, and unusable content is set aside with a loud log and read as empty. */
	public static final class Rebuildable<T> extends Document<T> {
		Rebuildable(Path file, Class<T> type, String description, UnaryOperator<T> validator, Options options) {
			super(Fate.REBUILDABLE, file, type, description, validator, options);
		}
	}

	/** The one locked read, write, and read-modify-write surface; {@link Fate} is the only difference between documents. */
	private static class Document<T> {
		private final Fate fate;
		private final Path file;
		private final Class<T> type;
		private final String description;
		private final UnaryOperator<T> validator;
		private final Format format;
		private final Path lockPath;

		private Document(Fate fate, Path file, Class<T> type, String description, UnaryOperator<T> validator,
				Options options) {
			this.fate = Objects.requireNonNull(fate, "fate");
			this.file = Objects.requireNonNull(file, "file");
			this.type = Objects.requireNonNull(type, "type");
			this.description = Objects.requireNonNull(description, "description");
			this.validator = validator == null ? UnaryOperator.identity() : validator;
			Options resolved = options == null ? Options.defaults() : options;
			this.format = resolved.format();
			this.lockPath = resolved.lockPath() == null ? file.resolveSibling(file.getFileName().toString() + ".lock")
					: resolved.lockPath();
		}

		public Path file() {
			return file;
		}

		public Path lockPath() {
			return lockPath;
		}

		/** Reads under the cross-process lock. */
		public Optional<T> read() throws IOException {
			return FileLocks.withLock(lockPath, this::readUnlocked);
		}

		/**
		 * Reads while the caller already holds {@link #lockPath()}, or when a single process is the only writer. Missing
		 * is empty; unusable content follows the document's fate: irreplaceable bytes fail in place, rebuildable bytes
		 * are set aside as evidence and read as missing.
		 */
		public Optional<T> readUnlocked() throws IOException {
			try {
				return readDocument();
			} catch (Unusable unusable) {
				if (fate == Fate.UNIQUE) {
					throw new IOException(
							description + " is unusable at " + file
									+ "; it fails in place until a human moves, fixes, or deletes it",
							unusable);
				}
				DurableFiles.setAside(file, description, unusable);
				return Optional.empty();
			}
		}

		/** Writes while the caller already holds {@link #lockPath()}, the symmetric partner of {@link #readUnlocked()}. */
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
			return update(() -> { throw new IllegalStateException(description + " is missing: " + file); }, transform);
		}

		private void writeBytes(T value) throws IOException {
			OsPaths.requirePublishableConfig(file);
			byte[] bytes = format.gson().toJson(value).getBytes(StandardCharsets.UTF_8);
			DurableFiles.writeAtomic(file, bytes);
		}

		private T validate(T value) {
			T validated = validator.apply(Objects.requireNonNull(value, "value"));
			if (validated == null) throw new IllegalArgumentException(description + " validated to null");
			return validated;
		}

		/** Missing is empty; unusable content and a non-regular path raise {@link Unusable} so the document's fate decides its response. */
		private Optional<T> readDocument() throws IOException, Unusable {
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

	/** Content the document's owner refuses to interpret: never physical IO, which stays a plain {@link IOException}. */
	private static final class Unusable extends Exception {
		Unusable(String message, Throwable cause) {
			super(message, cause);
		}
	}

	public static <T> Unique<T> unique(Path file, Class<T> type, String description) {
		return unique(file, type, description, null, Options.defaults());
	}

	public static <T> Unique<T> unique(Path file, Class<T> type, String description, UnaryOperator<T> validator) {
		return unique(file, type, description, validator, Options.defaults());
	}

	public static <T> Unique<T> unique(
			Path file,
			Class<T> type,
			String description,
			UnaryOperator<T> validator,
			Options options) {
		return new Unique<>(file, type, description, validator, options);
	}

	public static <T> Rebuildable<T> rebuildable(Path file, Class<T> type, String description) {
		return rebuildable(file, type, description, null, Options.defaults());
	}

	public static <T> Rebuildable<T> rebuildable(
			Path file,
			Class<T> type,
			String description,
			UnaryOperator<T> validator) {
		return rebuildable(file, type, description, validator, Options.defaults());
	}

	public static <T> Rebuildable<T> rebuildable(
			Path file,
			Class<T> type,
			String description,
			UnaryOperator<T> validator,
			Options options) {
		return new Rebuildable<>(file, type, description, validator, options);
	}
}
