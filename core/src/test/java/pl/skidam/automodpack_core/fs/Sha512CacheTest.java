package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.*;

import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.utils.HashUtils;

class Sha512CacheTest {

	@TempDir
	Path tempDir;

	@Test
	void realCollisionPairSharesSha1AndSizeWithDifferentSha512() {
		assertEquals(320, Sha1CollisionFixture.A.length);
		assertEquals(Sha1CollisionFixture.A.length, Sha1CollisionFixture.B.length);
		assertEquals(Sha1CollisionFixture.SHA1, HashUtils.sha1(Sha1CollisionFixture.B));
		assertNotEquals(Sha1CollisionFixture.SHA512_A, Sha1CollisionFixture.SHA512_B);

		byte[] suffix = "identical jar payload".getBytes(StandardCharsets.UTF_8);
		byte[] a = Sha1CollisionFixture.withSuffix(Sha1CollisionFixture.A, suffix);
		byte[] b = Sha1CollisionFixture.withSuffix(Sha1CollisionFixture.B, suffix);
		assertEquals(HashUtils.sha1(a), HashUtils.sha1(b));
		assertNotEquals(HashUtils.sha512(a), HashUtils.sha512(b));
	}

	@Test
	void copyAndDigestComputesBothHashesInOnePass() throws Exception {
		Path source = tempDir.resolve("source.bin");
		Path copy = tempDir.resolve("copy.bin");
		Files.write(source, Sha1CollisionFixture.A);

		HashUtils.CopiedContent copied = HashUtils.copyAndDigest(source, copy);
		assertEquals(Sha1CollisionFixture.SHA1, copied.sha1());
		assertEquals(Sha1CollisionFixture.SHA512_A, copied.sha512());
		assertEquals(Sha1CollisionFixture.A.length, copied.size());
		assertArrayEquals(Sha1CollisionFixture.A, Files.readAllBytes(copy));
	}

	@Test
	void sha512CacheReusesWarmEntriesAndDetectsReplacementWithSameSha1Twin() throws Exception {
		Path cacheFile = tempDir.resolve(CacheFileNames.SHA512_CACHE);
		Path target = tempDir.resolve("object.bin");
		Files.write(target, Sha1CollisionFixture.A);
		// Backdate past the clock tick so the entry is non-racy and persists across reopen.
		Files.setLastModifiedTime(target, FileTime.from(Instant.now().minusSeconds(10)));

		Sha512Cache.resetComputedHashCount();
		try (Sha512Cache cache = new Sha512Cache(cacheFile)) {
			assertEquals(Sha1CollisionFixture.SHA512_A, cache.getOrComputeSha512Immutable(target));
			assertEquals(1, Sha512Cache.computedHashCount());
			assertEquals(Sha1CollisionFixture.SHA512_A, cache.getOrComputeSha512Immutable(target));
			assertEquals(1, Sha512Cache.computedHashCount(), "warm lookup must not rehash");
		}
		try (Sha512Cache reopened = new Sha512Cache(cacheFile)) {
			assertEquals(Sha1CollisionFixture.SHA512_A, reopened.getOrComputeSha512Immutable(target));
			assertEquals(1, Sha512Cache.computedHashCount(), "persisted entry must survive reopen");

			// Replace with the SHA-1 twin of the same size and a newer mtime.
			Files.write(target, Sha1CollisionFixture.B);
			Files.setLastModifiedTime(target, FileTime.from(Instant.now().minusSeconds(5)));
			HashUtils.ContentDigests digests = reopened.getOrComputeDigestsImmutable(target);
			assertEquals(Sha1CollisionFixture.SHA1, digests.sha1());
			assertEquals(Sha1CollisionFixture.SHA512_B, digests.sha512());
			assertEquals(2, Sha512Cache.computedHashCount());
		}
	}

	@Test
	void identityPopulatesSha512InOneReadAndKeepsFileCacheAtFormat3() throws Exception {
		Path root = tempDir.resolve("data-root");
		Path file = tempDir.resolve("immutable.bin");
		Files.write(file, Sha1CollisionFixture.A);
		Files.setLastModifiedTime(file, FileTime.from(Instant.now().minusSeconds(10)));

		Identity identity = Identity.of(root);
		Sha512Cache.resetComputedHashCount();
		assertEquals(Sha1CollisionFixture.SHA1, identity.files.getOrComputeHashImmutable(file));
		assertEquals(Sha1CollisionFixture.SHA512_A, identity.sha512.getOrComputeSha512Immutable(file));
		assertEquals(0, Sha512Cache.computedHashCount(), "FileCache immutable read must populate Sha512Cache");
		identity.checkpoint();

		Path fileCache = root.resolve(CacheFileNames.FILE_CACHE);
		assertTrue(Files.isRegularFile(fileCache));
		assertTrue(Files.isRegularFile(root.resolve(CacheFileNames.SHA512_CACHE)));
		try (DataInputStream in = new DataInputStream(Files.newInputStream(fileCache))) {
			assertEquals(0x414D5043, in.readInt());
			assertEquals(3, in.readInt(), "file-cache.bin format version must stay at 3 for rc.12");
		}
	}
}
