package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** File and byte SHA-1 encoding, CurseForge fingerprints, and canonical digest validation. */

class HashUtilsTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void fileAndByteSha1ShareCanonicalEncodingAndValidation() throws IOException {
		Path file = Files
				.writeString(temporaryDirectory.resolve("test-hash.txt"), "test content 2137!", StandardCharsets.UTF_8);
		assertEquals("16883d77e42fcb574c70e31cda49b3f955a48be8", HashUtils.getHash(file));
		byte[] bytes = "test content 2137!".getBytes(StandardCharsets.UTF_8);
		assertEquals("16883d77e42fcb574c70e31cda49b3f955a48be8", HashUtils.sha1(bytes));
		assertEquals(HashUtils.sha1(bytes), HashUtils.sha1("test content 2137!"));
		assertTrue(HashUtils.isSha1("16883d77e42fcb574c70e31cda49b3f955a48be8"));
		assertTrue(HashUtils.isSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
		assertTrue(HashUtils.isCanonicalSha1("16883d77e42fcb574c70e31cda49b3f955a48be8"));
		assertFalse(HashUtils.isCanonicalSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
		assertEquals(
				"16883d77e42fcb574c70e31cda49b3f955a48be8",
				HashUtils.normalizeSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
		assertThrows(IllegalArgumentException.class, () -> HashUtils.normalizeSha1("not-a-sha1"));
		assertFalse(HashUtils.isSha1("not-a-sha1"));
		assertNull(HashUtils.getHash(temporaryDirectory.resolve("does-not-exist.txt")));
	}

	@Test
	void incrementalSha1MurmurAndCopyHelpersMatchKnownValues() throws IOException {
		var digest = HashUtils.newSha1Digest();
		digest.update("test ".getBytes(StandardCharsets.UTF_8));
		digest.update("content 2137!".getBytes(StandardCharsets.UTF_8));
		assertEquals(HashUtils.sha1("test content 2137!"), HexFormat.of().formatHex(digest.digest()));
		Path file = Files.writeString(
				temporaryDirectory.resolve("murmur-test.txt"), "test content 2137!", StandardCharsets.UTF_8);
		assertEquals("3151456706", HashUtils.getCurseforgeMurmurHash(file));
		Path cleanFile = Files.writeString(temporaryDirectory.resolve("clean.txt"), "test", StandardCharsets.UTF_8);
		Path messyFile = Files
				.writeString(temporaryDirectory.resolve("messy.txt"), " t\te\ns\rt ", StandardCharsets.UTF_8);
		assertEquals(HashUtils.getCurseforgeMurmurHash(cleanFile), HashUtils.getCurseforgeMurmurHash(messyFile));
		assertEquals("2667173943", HashUtils.getCurseforgeMurmurHash(messyFile));
		Path copy = temporaryDirectory.resolve("copy.bin");
		assertEquals(HashUtils.getHash(file), HashUtils.copyAndSha1(file, copy));
		assertEquals(Files.readString(file, StandardCharsets.UTF_8), Files.readString(copy, StandardCharsets.UTF_8));
	}

	@Test
	void singlePassMurmurMatchesNaiveReferenceAcrossBufferBoundaries() throws IOException {
		Random random = new Random(0x5EED);
		int[] sizes = {0, 1, 2, 3, 4, 7, 8, 9, 16, 31, 32, 33, 32_767, 32_768, 32_769, 65_535, 65_536, 65_537, 98_304,
				98_305, 98_311};
		for (int size : sizes) {
			byte[] bytes = new byte[size];
			random.nextBytes(bytes);
			byte[] whitespace = {0x09, 0x0A, 0x0D, 0x20};
			for (int position = 0; position < size; position++) {
				if (position % 29 == 0 || Math.abs(position - 32_768) <= 2) {
					bytes[position] = whitespace[random.nextInt(whitespace.length)];
				}
			}
			long nonWhitespaceLength = 0;
			for (byte value : bytes) {
				if (!isCurseForgeWhitespace(value)) nonWhitespaceLength++;
			}
			String expected = naiveCurseForgeMurmur(bytes);
			Path file = temporaryDirectory.resolve("murmur-" + size + ".bin");
			Files.write(file, bytes);
			try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
				assertEquals(expected, CurseForgeMurmur2.hash(channel, nonWhitespaceLength), "size " + size);
			}
			assertEquals(expected, HashUtils.getCurseforgeMurmurHash(file, nonWhitespaceLength), "size " + size);
			assertEquals(expected, HashUtils.getCurseforgeMurmurHash(file), "size " + size);
			assertEquals(
					new HashUtils.CopiedContent(HashUtils.sha1(bytes), size, nonWhitespaceLength),
					HashUtils.digestFile(file), "size " + size);
		}
	}

	@Test
	void singlePassMurmurMatchesNaiveReferenceOnWhitespaceVectorsAndWordRemainders() throws IOException {
		Path file = temporaryDirectory.resolve("murmur-vector.bin");
		assertMurmurVector(file, new byte[0]);
		for (int size = 1; size <= 16; size++) {
			byte[] bytes = new byte[size];
			for (int index = 0; index < bytes.length; index++) bytes[index] = (byte) ('A' + index % 26);
			assertMurmurVector(file, bytes);
		}
		for (byte whitespace : new byte[]{0x09, 0x0A, 0x0D, 0x20}) {
			assertMurmurVector(file, new byte[]{whitespace});
			for (int offset = 0; offset < 16; offset++) {
				byte[] bytes = new byte[17];
				for (int index = 0; index < bytes.length; index++) bytes[index] = (byte) ('A' + index % 26);
				bytes[offset] = whitespace;
				assertMurmurVector(file, bytes);
			}
		}
	}

	private static void assertMurmurVector(Path file, byte[] bytes) throws IOException {
		long nonWhitespaceLength = 0;
		for (byte value : bytes) {
			if (!isCurseForgeWhitespace(value)) nonWhitespaceLength++;
		}
		String expected = naiveCurseForgeMurmur(bytes);
		Files.write(file, bytes);
		try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
			assertEquals(expected, CurseForgeMurmur2.hash(channel, nonWhitespaceLength), "single-pass " + bytes.length);
		}
		assertEquals(expected, HashUtils.getCurseforgeMurmurHash(file, nonWhitespaceLength), "known length");
		assertEquals(expected, HashUtils.getCurseforgeMurmurHash(file), "counted length");
		assertEquals(
				new HashUtils.CopiedContent(HashUtils.sha1(bytes), bytes.length, nonWhitespaceLength),
				HashUtils.digestFile(file));
	}

	private static boolean isCurseForgeWhitespace(byte value) {
		return value == 0x09 || value == 0x0A || value == 0x0D || value == 0x20;
	}

	private static String naiveCurseForgeMurmur(byte[] bytes) {
		long nonWhitespaceLength = 0;
		for (byte value : bytes) {
			if (!isCurseForgeWhitespace(value)) nonWhitespaceLength++;
		}
		long h = 1L ^ nonWhitespaceLength;
		long k = 0;
		int shift = 0;
		for (byte value : bytes) {
			if (isCurseForgeWhitespace(value)) continue;
			k |= (long) (value & 0xFF) << shift;
			shift += 8;
			if (shift == 32) {
				h = naiveMix(h, k);
				k = 0;
				shift = 0;
			}
		}
		if (shift > 0) {
			h ^= k;
			h = (h * 0x5bd1e995L) & 0xFFFFFFFFL;
		}
		h ^= h >>> 13;
		h = (h * 0x5bd1e995L) & 0xFFFFFFFFL;
		h ^= h >>> 15;
		return String.valueOf(h);
	}

	private static long naiveMix(long h, long k) {
		k = (k * 0x5bd1e995L) & 0xFFFFFFFFL;
		k ^= k >>> 24;
		k = (k * 0x5bd1e995L) & 0xFFFFFFFFL;
		h = (h * 0x5bd1e995L) & 0xFFFFFFFFL;
		return h ^ k;
	}

	@Test
	void singlePassCanonicalValidationMatchesEveryBmpCharacterAtCriticalOffsets() {
		char[] candidate = "a".repeat(40).toCharArray();
		for (int position : new int[]{0, 20, 39}) {
			for (int character = Character.MIN_VALUE; character <= Character.MAX_VALUE; character++) {
				candidate[position] = (char) character;
				String value = new String(candidate);
				boolean expected = HashUtils.isSha1(value) && value.equals(value.toLowerCase(Locale.ROOT));
				assertEquals(expected, HashUtils.isCanonicalSha1(value));
			}
			candidate[position] = 'a';
		}
		assertFalse(HashUtils.isCanonicalSha1(null));
		assertFalse(HashUtils.isCanonicalSha1("a".repeat(39)));
		assertFalse(HashUtils.isCanonicalSha1("a".repeat(41)));
		assertEquals("abcdef0123".repeat(4), HashUtils.requireDigest("ABCDEF0123".repeat(4), "test"));
		IllegalArgumentException failure = assertThrows(
				IllegalArgumentException.class, () -> HashUtils.requireDigest("invalid", "test"));
		assertEquals("Invalid test", failure.getMessage());
	}
}
