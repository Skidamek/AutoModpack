package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Objects;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Resolves the optional notes input for a generation operation and proves file reads were stable. */
public final class GenerationPatchNotes {
	private GenerationPatchNotes() {}

	public enum Source {
		INLINE, FILE, EMPTY
	}

	public static final class Resolution {
		private final String text;
		private final Source source;
		private final String rawDigest;
		private final Path sourcePath;

		private Resolution(String text, Source source, String rawDigest, Path sourcePath) {
			this.text = Objects.requireNonNull(text);
			this.source = Objects.requireNonNull(source);
			this.rawDigest = Objects.requireNonNull(rawDigest);
			this.sourcePath = sourcePath;
		}

		public String text() {
			return text;
		}

		public Source source() {
			return source;
		}

		public String consumeIfUnchanged() {
			if (source != Source.FILE) return "";
			try {
				RawFile current = readStable(sourcePath);
				if (!rawDigest.equals(current.digest())) {
					return "Patch notes file changed during publication and was preserved";
				}
				clear(sourcePath);
				return "";
			} catch (NoSuchFileException e) {
				try {
					ensurePresent(sourcePath);
					return "";
				} catch (Exception create) {
					return "Patch notes file could not be consumed and was preserved";
				}
			} catch (Exception e) {
				return "Patch notes file could not be consumed and was preserved";
			}
		}
	}

	public static void ensurePresent(Path notesFile) throws IOException {
		Objects.requireNonNull(notesFile, "notesFile");
		Path normalized = notesFile.toAbsolutePath().normalize();
		if (Files.isSymbolicLink(normalized)) throw new IOException("Patch notes must be a regular non-symlink file");
		if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Patch notes must be a regular non-symlink file");
			}
			return;
		}
		Path parent = normalized.getParent();
		if (parent != null) Files.createDirectories(parent);
		try {
			Files.createFile(normalized);
		} catch (FileAlreadyExistsException e) {
			if (Files.isSymbolicLink(normalized) || !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("Patch notes must be a regular non-symlink file");
			}
		}
	}

	public static Resolution resolve(String inlineNotes, Path notesFile) throws IOException {
		Objects.requireNonNull(notesFile, "notesFile");
		Path normalized = notesFile.toAbsolutePath().normalize();
		if (inlineNotes != null) {
			return new Resolution(inlineNotes.replace("\r\n", "\n").replace('\r', '\n'), Source.INLINE, "", null);
		}
		if (Files.isSymbolicLink(normalized)) throw new IOException("Patch notes must be a regular non-symlink file");
		if (!Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) return new Resolution("", Source.EMPTY, "", null);
		RawFile raw = readStable(normalized);
		String text = decode(raw.bytes()).replace("\r\n", "\n").replace('\r', '\n');
		if (text.isEmpty()) return new Resolution("", Source.EMPTY, "", null);
		return new Resolution(text, Source.FILE, raw.digest(), normalized);
	}

	private static void clear(Path path) throws IOException {
		try (FileChannel channel = FileChannel.open(
				path, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
			channel.truncate(0);
		}
	}

	private static RawFile readStable(Path path) throws IOException {
		FileCache.StatSnapshot before = FileCache.statSnapshot(path);
		if (before.symbolicLink() || !before.regularFile()) {
			throw new IOException("Patch notes must be a regular non-symlink file");
		}
		byte[] bytes;
		try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
				InputStream input = Channels.newInputStream(channel)) {
			bytes = input.readAllBytes();
		}
		if (!before.fingerprint().equals(FileCache.fingerprint(path)) || bytes.length != before.size()) {
			throw new IOException("Patch notes file changed while being read");
		}
		return new RawFile(bytes, HashUtils.sha1(bytes));
	}

	private static String decode(byte[] bytes) throws IOException {
		try {
			return StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT)
					.decode(ByteBuffer.wrap(bytes))
					.toString();
		} catch (CharacterCodingException e) {
			throw new IOException("Patch notes are not valid UTF-8", e);
		}
	}

	private record RawFile(byte[] bytes, String digest) {}
}
