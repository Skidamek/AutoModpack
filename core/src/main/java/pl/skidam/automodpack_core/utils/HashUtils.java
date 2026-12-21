package pl.skidam.automodpack_core.utils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Low-level digest primitives; path-keyed callers add caching through {@code FileCache}. */
public final class HashUtils {
	private static final Logger LOGGER = LogManager.getLogger(HashUtils.class);

	public static final int SHA1_HEX_LENGTH = 40;
	private static final String SHA_1 = "SHA-1";
	private static final int STREAM_BUFFER = 32 * 1024;

	private HashUtils() {}

	/** One streaming read's SHA-1, byte size, and CurseForge whitespace-stripped length. */
	public record CopiedContent(String sha1, long size, long nonWhitespaceLength) {
		public CopiedContent {
			if (!isSha1(sha1)) throw new IllegalArgumentException("Invalid SHA-1 digest");
			sha1 = normalizeSha1(sha1);
			if (size < 0) throw new IllegalArgumentException("Negative content size");
			if (nonWhitespaceLength < 0) throw new IllegalArgumentException("Negative non-whitespace length");
		}
	}

	/** Returns a SHA-1 digest encoded as lowercase hexadecimal. */
	public static String sha1(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance(SHA_1).digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-1 is unavailable", e);
		}
	}

	/** Returns the SHA-1 digest of the UTF-8 representation of {@code value}. */
	public static String sha1(String value) {
		return sha1(value.getBytes(StandardCharsets.UTF_8));
	}

	/** Creates a SHA-1 digest for callers that need to update it incrementally. */
	public static MessageDigest newSha1Digest() {
		try {
			return MessageDigest.getInstance(SHA_1);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-1 is unavailable", e);
		}
	}

	/** Creates a SHA-512 digest for callers that need to update it incrementally. */
	public static MessageDigest newSha512Digest() {
		try {
			return MessageDigest.getInstance("SHA-512");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-512 is unavailable", e);
		}
	}

	/** Returns whether {@code value} is a 40-character hexadecimal SHA-1 digest. */
	public static boolean isSha1(String value) {
		if (value == null || value.length() != SHA1_HEX_LENGTH) return false;
		for (int index = 0; index < value.length(); index++) {
			char character = value.charAt(index);
			if (!(character >= '0' && character <= '9') && !(character >= 'a' && character <= 'f')
					&& !(character >= 'A' && character <= 'F')) {
				return false;
			}
		}
		return true;
	}

	/** Returns whether {@code value} is a lowercase 40-character hexadecimal SHA-1 digest. */
	public static boolean isCanonicalSha1(String value) {
		if (value == null || value.length() != SHA1_HEX_LENGTH) return false;
		for (int index = 0; index < value.length(); index++) {
			char character = value.charAt(index);
			if (!(character >= '0' && character <= '9') && !(character >= 'a' && character <= 'f')) return false;
		}
		return true;
	}

	/** Validates and returns the lowercase canonical representation of a SHA-1 digest. */
	public static String normalizeSha1(String value) {
		if (!isSha1(value)) throw new IllegalArgumentException("Invalid SHA-1 digest");
		return value.toLowerCase(Locale.ROOT);
	}

	/** Validates and returns the lowercase canonical representation of a required SHA-1 digest, described by {@code description} in the failure message. */
	public static String requireDigest(String value, String description) {
		if (!isSha1(value)) throw new IllegalArgumentException("Invalid " + description);
		return value.toLowerCase(Locale.ROOT);
	}

	/** Full SHA-1 of current bytes. A sharing violation or missing file is IO, not a null hash. */
	public static String hashFile(Path path) throws IOException {
		MessageDigest digest = newSha1Digest();
		try (InputStream is = Files.newInputStream(path)) {
			digestStream(digest, is);
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	/** Full SHA-1 of current bytes. Path-keyed identity goes through {@code FileIntegrity} / {@code FileCache}. Missing or unreadable files return null. */
	public static String getHash(Path path) {
		try {
			return hashFile(path);
		} catch (IOException ignored) {
			// Missing or unreadable files return null, as documented above.
		} catch (Exception e) {
			LOGGER.error("Failed to get hash for path: {}", path, e);
		}
		return null;
	}

	/** Reads {@code path} once for its SHA-1, size, and CurseForge non-whitespace length. */
	public static CopiedContent digestFile(Path path) throws IOException {
		return digest(path, null);
	}

	/** Copies {@code source} to {@code destination} and returns the SHA-1 of the bytes written. */
	public static String copyAndSha1(Path source, Path destination) throws IOException {
		return copyAndDigest(source, destination).sha1();
	}

	/** Copies {@code source} to {@code destination} while computing SHA-1, size, and CurseForge non-whitespace length in one pass. */
	public static CopiedContent copyAndDigest(Path source, Path destination) throws IOException {
		return digest(source, destination);
	}

	private static CopiedContent digest(Path source, Path destination) throws IOException {
		MessageDigest digest = newSha1Digest();
		long size = 0;
		long nonWhitespaceLength = 0;
		try (InputStream in = Files.newInputStream(source);
				OutputStream out = destination == null ? null : Files.newOutputStream(destination)) {
			byte[] buffer = new byte[STREAM_BUFFER];
			int bytesRead;
			while ((bytesRead = in.read(buffer)) != -1) {
				digest.update(buffer, 0, bytesRead);
				if (out != null) out.write(buffer, 0, bytesRead);
				size += bytesRead;
				nonWhitespaceLength += CurseForgeMurmur2.countNonWhitespace(buffer, bytesRead);
			}
		}
		return new CopiedContent(HexFormat.of().formatHex(digest.digest()), size, nonWhitespaceLength);
	}

	private static void digestStream(MessageDigest digest, InputStream is) throws IOException {
		byte[] buffer = new byte[STREAM_BUFFER];
		int bytesRead;
		while ((bytesRead = is.read(buffer)) != -1) digest.update(buffer, 0, bytesRead);
	}

	// Two passes over 32 KiB chunks when the whitespace-stripped length is unknown: bounded RAM, count first for the seed.
	/**
	 * Calculates the CurseForge specific MurmurHash2.
	 * Normalized by ignoring whitespace (0x9, 0xA, 0xD, 0x20).
	 */
	public static String getCurseforgeMurmurHash(Path file) throws IOException {
		if (!Files.exists(file)) return null;
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			byte[] array = new byte[STREAM_BUFFER];
			ByteBuffer buffer = ByteBuffer.wrap(array);
			long validLength = 0;
			int bytesRead;
			while ((bytesRead = channel.read(buffer)) != -1) {
				validLength += CurseForgeMurmur2.countNonWhitespace(array, bytesRead);
				buffer.clear();
			}
			channel.position(0);
			return CurseForgeMurmur2.hash(channel, validLength);
		}
	}

	/** Single-pass CurseForge MurmurHash2 for callers that already counted the non-whitespace bytes. */
	public static String getCurseforgeMurmurHash(Path file, long nonWhitespaceLength) throws IOException {
		if (!Files.exists(file)) return null;
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			return CurseForgeMurmur2.hash(channel, nonWhitespaceLength);
		}
	}
}
