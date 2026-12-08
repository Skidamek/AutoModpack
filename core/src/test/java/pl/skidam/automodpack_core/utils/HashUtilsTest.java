package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;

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
