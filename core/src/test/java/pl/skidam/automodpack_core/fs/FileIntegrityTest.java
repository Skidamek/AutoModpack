package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;

/** Identity and fingerprint checks that answer from the cache or the filesystem. */

class FileIntegrityTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void cacheBackedMatchReusesTheIdentityHashAndTreatsDirectoriesAsMismatches() throws Exception {
		Path file = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "expected-bytes", StandardCharsets.UTF_8);
		long size = Files.size(file);
		String hash = HashUtils.getHash(file);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			assertTrue(FileIntegrity.matches(file, size, hash, cache));
			assertEquals(hash, FileIntegrity.identityHash(file, cache));
			assertTrue(FileIntegrity.matches(file, size, hash, cache));
			assertFalse(FileIntegrity.matches(file, size + 1, hash, cache));
			assertFalse(FileIntegrity.matches(file, size, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", cache));
		}
		Path directory = Files.createDirectory(temporaryDirectory.resolve("nested.jar"));
		String fileHash = HashUtils.sha1("file-bytes".getBytes(StandardCharsets.UTF_8));
		assertFalse(FileIntegrity.observe(directory, 10, fileHash, null));
		assertFalse(FileIntegrity.observeNamed(directory, 10, fileHash, null));
		assertTrue(FileIntegrity.matches(file, Files.size(file), hash));
		Files.writeString(file, "other-bytes", StandardCharsets.UTF_8);
		assertFalse(FileIntegrity.matches(file, Files.size(file), hash));
	}

	@Test
	void aNamedObjectIsHashedWhenThereIsNoCacheToVouchForIt() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(file);
		long size = Files.size(file);
		assertTrue(FileIntegrity.observeNamed(file, size, hash, null));
		assertEquals(hash, FileIntegrity.observedHash(file, size, hash, null));
		Files.writeString(file, "other-bytes", StandardCharsets.UTF_8);
		assertFalse(FileIntegrity.observeNamed(file, size, hash, null));
		assertNotEquals(hash, FileIntegrity.observedHash(file, size, hash, null));
	}

	@Test
	void observedHashAndHardlinkObjectsTrustTheNamedTripwire() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("live.bin"), "pack-bytes", StandardCharsets.UTF_8);
		long size = Files.size(file);
		String hash = HashUtils.getHash(file);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			assertEquals(hash, FileIntegrity.observedHash(file, size, hash, cache));
			Files.writeString(file, "other-bytes", StandardCharsets.UTF_8);
			assertNotEquals(hash, FileIntegrity.observedHash(file, size, hash, cache));
			Path object = Files
					.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
			Path alias = temporaryDirectory.resolve("projection.bin");
			long objectSize = Files.size(object);
			String objectHash = HashUtils.getHash(object);
			assertTrue(cache.matchesImmutable(object, objectSize, objectHash));
			try {
				Files.createLink(alias, object);
			} catch (UnsupportedOperationException | FileSystemException e) {
				assumeTrue(false, "hardlinks unavailable");
				return;
			}
			assertTrue(FileIntegrity.sameInode(alias, object));
			assertTrue(FileIntegrity.matchesObject(alias, object, objectSize, objectHash, cache));
			assertTrue(FileIntegrity.matchesNamed(object, objectSize, objectHash, cache));
		}
	}

	@Test
	void observeNamedReadsASameSizeMismatchOnlyOnce() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("named.bin"), "actual-bytes", StandardCharsets.UTF_8);
		// A timestamp safely older than the cache clock keeps the named tripwire non-racy, so the second ask can reuse the
		// record the first read published.
		Files.setLastModifiedTime(file, FileTime.fromMillis(1_600_000_000_000L));
		long size = Files.size(file);
		String expected = HashUtils.sha1("expected-xxx".getBytes(StandardCharsets.UTF_8));
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			FileCache.resetComputedHashCount();
			assertFalse(FileIntegrity.observeNamed(file, size, expected, cache));
			assertEquals(
					1, FileCache.computedHashCount(),
					"the named tripwire's one read already proves the same-size mismatch");
		}
	}

	@Test
	void identityAnswersHoldAcrossTheFixtureMatrix() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		long size = Files.size(object);
		String hash = HashUtils.getHash(object);
		Path copied = Files
				.writeString(temporaryDirectory.resolve("copied.bin"), "named-bytes", StandardCharsets.UTF_8);
		Path edited = Files
				.writeString(temporaryDirectory.resolve("edited.bin"), "tampered-x!", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			assertTrue(FileIntegrity.matchesNamed(object, size, hash, cache));
			assertTrue(FileIntegrity.matches(object, size, hash, cache));
			assertTrue(FileIntegrity.matchesObject(object, object, size, hash, cache));
			assertFalse(FileIntegrity.sameInode(copied, object));
			assertTrue(FileIntegrity.matchesNamed(copied, size, hash, cache));
			assertTrue(FileIntegrity.matchesObject(copied, object, size, hash, cache));
			assertFalse(FileIntegrity.sameInode(edited, object));
			assertFalse(FileIntegrity.matchesNamed(edited, size, hash, cache));
			assertFalse(FileIntegrity.matchesObject(edited, object, size, hash, cache));
			assertFalse(FileIntegrity.matches(edited, size, hash, cache));
			assertTrue(FileIntegrity.matches(edited, Files.size(edited), HashUtils.getHash(edited), cache));
			Path alias = temporaryDirectory.resolve("alias.bin");
			try {
				Files.createLink(alias, object);
			} catch (UnsupportedOperationException | FileSystemException e) {
				assumeTrue(false, "hardlinks unavailable");
				return;
			}
			assertTrue(FileIntegrity.sameInode(alias, object));
			assertTrue(FileIntegrity.matchesNamed(alias, size, hash, cache));
			assertTrue(FileIntegrity.matchesObject(alias, object, size, hash, cache));
		}
		Path gone = Files.writeString(temporaryDirectory.resolve("gone-object"), "named-bytes", StandardCharsets.UTF_8);
		Path copy = Files
				.writeString(temporaryDirectory.resolve("gone-projection"), "named-bytes", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("gone-cache"))) {
			assertTrue(FileIntegrity.matchesNamed(copy, size, hash, cache));
			Files.delete(gone);
			assertTrue(
					FileIntegrity.matchesObject(copy, gone, size, hash, cache),
					"a published copy still matches when the canonical object is gone");
		}
	}
}
