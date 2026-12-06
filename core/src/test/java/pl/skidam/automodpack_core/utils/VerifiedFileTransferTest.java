package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.cache.FileCache;

/** Atomic and verified publication of files and projections, including their filesystem fallbacks. */

class VerifiedFileTransferTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void atomicAndCreateOnlyCopiesSkipCorrectTargetsAndNeverReplaceDifferentBytes() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("store-object"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("mods/example.jar");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertTrue(VerifiedFileTransfer.copyAtomic(source, target, size, hash));
		assertFalse(Files.isSameFile(source, target));
		assertFalse(VerifiedFileTransfer.copyAtomic(source, target, size, hash));
		Files.writeString(target, "corrupt", StandardCharsets.UTF_8);
		assertTrue(VerifiedFileTransfer.copyAtomic(source, target, size, hash));
		assertTrue(FileIntegrity.matches(target, size, hash));
		Path createSource = Files.writeString(temporaryDirectory.resolve("create-only-source"), "verified content", StandardCharsets.UTF_8);
		Path createTarget = temporaryDirectory.resolve("mods/create-only.jar");
		String createHash = HashUtils.getHash(createSource);
		long createSize = Files.size(createSource);
		assertTrue(VerifiedFileTransfer.copyCreateOnly(createSource, createTarget, createSize, createHash, null));
		assertFalse(VerifiedFileTransfer.copyCreateOnly(createSource, createTarget, createSize, createHash, null));
		Files.writeString(createTarget, "different", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> VerifiedFileTransfer.copyCreateOnly(createSource, createTarget, createSize, createHash, null));
		assertEquals("different", Files.readString(createTarget, StandardCharsets.UTF_8));
	}

	@Test
	void immutableCopyProtectsNewAndReplacedTargets() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("immutable-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/example");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertTrue(VerifiedFileTransfer.copyAtomicImmutable(source, target, size, hash, null));
		assertTrue(ImmutableFiles.isProtected(target));
		ImmutableFiles.protect(target);
		assertTrue(ImmutableFiles.isProtected(target));
		ImmutableFiles.allowOwnerWrite(target);
		Files.writeString(target, "corrupt", StandardCharsets.UTF_8);
		assertTrue(VerifiedFileTransfer.copyAtomicImmutable(source, target, size, hash, null));
		assertTrue(FileIntegrity.matches(target, size, hash));
		assertTrue(ImmutableFiles.isProtected(target));
	}

	@Test
	void crossFilesystemPromotionsConsumeTheSourceAfterAPublish() throws IOException {
		Path sourceDirectory = differentFileStoreDirectory(temporaryDirectory);
		assumeTrue(sourceDirectory != null, "requires a writable second filesystem");
		try {
			Path source = sourceDirectory.resolve("download");
			Files.writeString(source, "verified content", StandardCharsets.UTF_8);
			Path target = temporaryDirectory.resolve("objects/cross-filesystem");
			String hash = HashUtils.getHash(source);
			long size = Files.size(source);
			VerifiedFileTransfer.promoteAtomic(source, target, size, hash, null);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			Path hashed = sourceDirectory.resolve("hashed-download");
			Files.writeString(hashed, "verified content", StandardCharsets.UTF_8);
			Path hashedTarget = temporaryDirectory.resolve("objects/hashed-cross-filesystem");
			String hashedHash = HashUtils.getHash(hashed);
			long hashedSize = Files.size(hashed);
			VerifiedFileTransfer.promoteHashed(hashed, hashedTarget, hashedSize, hashedHash, hashedHash, null);
			assertFalse(Files.exists(hashed));
			assertTrue(FileIntegrity.matches(hashedTarget, hashedSize, hashedHash));
		} finally {
			ImmutableFiles.deleteIfExists(sourceDirectory.resolve("download"));
			ImmutableFiles.deleteIfExists(sourceDirectory.resolve("hashed-download"));
			Files.deleteIfExists(sourceDirectory);
		}
	}

	@Test
	void hashedPromotionRejectsWrongHashOrSizeAndPublishesOnlyMatchingBytes() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("hashed-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/hashed-target");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertThrows(VerifiedFileTransfer.VerificationMismatchException.class,
				() -> VerifiedFileTransfer.promoteHashed(source, target, size, hash, "0000000000000000000000000000000000000000", null));
		assertThrows(VerifiedFileTransfer.VerificationMismatchException.class, () -> VerifiedFileTransfer.promoteHashed(source, target, size + 1, hash, hash, null));
		assertThrows(VerifiedFileTransfer.VerificationMismatchException.class, () -> VerifiedFileTransfer.promoteHashed(source, target, size, hash, null, null));
		assertFalse(Files.exists(target));
		assertTrue(Files.exists(source));
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			VerifiedFileTransfer.promoteHashed(source, target, size, hash, hash.toUpperCase(Locale.ROOT), cache);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			assertTrue(ImmutableFiles.isProtected(target));
			assertTrue(cache.matchesImmutable(target, size, hash));
		}
	}

	@Test
	void sealedPublicationRejectsAnUnsealedSourceAndConsumesASealedOne() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("sealed-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/sealed-target");
		Path control = Files.writeString(temporaryDirectory.resolve("sealed-control"), "control", StandardCharsets.UTF_8);
		ImmutableFiles.protect(control);
		if (!ImmutableFiles.isProtected(control)) {
			ImmutableFiles.unprotect(control);
			assumeTrue(false, "filesystem cannot enforce read-only files");
		}
		try {
			String hash = HashUtils.getHash(source);
			long size = Files.size(source);
			assertThrows(IOException.class, () -> VerifiedFileTransfer.publishSealed(source, target, size, hash));
			assertFalse(Files.exists(target));
			assertTrue(Files.exists(source));
			ImmutableFiles.protectAndForce(source);
			assertTrue(ImmutableFiles.isSealed(source));
			Path parent = VerifiedFileTransfer.publishSealed(source, target, size, hash);
			assertEquals(target.toAbsolutePath().normalize().getParent(), parent);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			assertTrue(ImmutableFiles.isProtected(target));
		} finally {
			ImmutableFiles.unprotect(control);
		}
	}

	@Test
	void projectionLinksRefreshNamedSourcesAndReportTheirFingerprint() throws Exception {
		Path object = Files.writeString(temporaryDirectory.resolve("object"), "named-bytes", StandardCharsets.UTF_8);
		Path projection = temporaryDirectory.resolve("active/video.mp4");
		String hash = HashUtils.getHash(object);
		long size = Files.size(object);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			cache.overwriteCache(object, hash);
			assertTrue(VerifiedFileTransfer.linkAtomic(object, projection, size, hash, cache));
			assertTrue(Files.isSameFile(object, projection));
			assertTrue(FileIntegrity.matchesNamed(object, size, hash, cache));
			assertTrue(FileIntegrity.matchesObject(projection, object, size, hash, cache));
			assertEquals(List.of("video.mp4"), names(projection.getParent()), "the direct publication creates no temporary to clean up");
			assertFalse(VerifiedFileTransfer.linkAtomic(object, projection, size, hash, cache), "an already matching projection is left alone");
		}
		Path directObject = Files.writeString(temporaryDirectory.resolve("direct-object"), "direct-fingerprint", StandardCharsets.UTF_8);
		Path mods = Files.createDirectories(temporaryDirectory.resolve("mods"));
		Path directProjection = mods.resolve("file.jar");
		String directHash = HashUtils.getHash(directObject);
		long directSize = Files.size(directObject);
		ImmutableFiles.protect(directObject);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("direct-cache"))) {
			ValidatedSources sources = new ValidatedSources(cache);
			FileCache.FileFingerprint before = FileCache.statSnapshot(directObject).fingerprint();
			VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.linkAtomicResult(directObject, directProjection, directSize, directHash, cache, sources, true);
			assertTrue(publication.changed());
			assertNotNull(publication.fingerprint());
			assertEquals(before.size(), publication.fingerprint().size());
			assertEquals(before.lastModifiedNanos(), publication.fingerprint().lastModifiedNanos());
			assertEquals(before.fileKey(), publication.fingerprint().fileKey());
			cache.overwriteCacheBatch(Map.of(directProjection, directHash), Map.of(directProjection, publication.fingerprint()), Set.of(directProjection));
			assertTrue(cache.matchesImmutable(directProjection, directSize, directHash), "a record seeded from the link's source fingerprint answers the published name");
		}
	}

	@Test
	void aTargetTheCallerBelievedAbsentAndAStaleTargetConvergeToTheObject() throws Exception {
		Path object = Files.writeString(temporaryDirectory.resolve("object"), "published-bytes", StandardCharsets.UTF_8);
		Path mods = Files.createDirectories(temporaryDirectory.resolve("mods"));
		Path projection = Files.writeString(mods.resolve("file.jar"), "appeared-anyway", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(object);
		long size = Files.size(object);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.linkAtomicResult(object, projection, size, hash, cache, new ValidatedSources(cache), true);
			assertTrue(publication.changed());
			assertTrue(Files.isSameFile(object, projection), "the unobserved target converges to the verified object");
			assertEquals(List.of("file.jar"), names(mods));
		}
		Path staleObject = Files.writeString(temporaryDirectory.resolve("stale-object"), "replacement-bytes", StandardCharsets.UTF_8);
		Path staleMods = Files.createDirectories(temporaryDirectory.resolve("stale-mods"));
		Path stale = Files.writeString(staleMods.resolve("file.jar"), "stale-bytes", StandardCharsets.UTF_8);
		String staleHash = HashUtils.getHash(staleObject);
		long staleSize = Files.size(staleObject);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("stale-cache"))) {
			cache.overwriteCache(staleObject, staleHash);
			assertTrue(VerifiedFileTransfer.linkAtomic(staleObject, stale, staleSize, staleHash, cache));
			assertTrue(Files.isSameFile(staleObject, stale));
			assertEquals(List.of("file.jar"), names(staleMods), "the replace path moves its temporary instead of probing it afterwards");
		}
	}

	@Test
	void crossFilesystemLinkFallsBackToAVerifiedCopyAndKeepsTheObject() throws Exception {
		Path objectDirectory = differentFileStoreDirectory(temporaryDirectory);
		assumeTrue(objectDirectory != null, "requires a writable second filesystem");
		Path object = objectDirectory.resolve("object");
		try {
			Files.writeString(object, "cross-filesystem-bytes", StandardCharsets.UTF_8);
			Path projection = temporaryDirectory.resolve("mods/file.jar");
			String hash = HashUtils.getHash(object);
			long size = Files.size(object);
			assertTrue(VerifiedFileTransfer.linkAtomic(object, projection, size, hash, null));
			assertTrue(FileIntegrity.matches(projection, size, hash));
			assertTrue(Files.exists(object), "the content-addressed object survives an install that had to copy");
		} finally {
			ImmutableFiles.deleteIfExists(object);
		}
	}

	@Test
	void namedSourceCopySurvivesAHardlinkAndAFallbackCopyComesOutWritable() throws Exception {
		Path object = Files.writeString(temporaryDirectory.resolve("object"), "named-bytes", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("mods/out.jar");
		String hash = HashUtils.getHash(object);
		long size = Files.size(object);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			assertTrue(cache.matchesImmutable(object, size, hash));
			try {
				Files.createLink(temporaryDirectory.resolve("alias"), object);
			} catch (UnsupportedOperationException | FileSystemException e) {
				assumeTrue(false, "hardlinks unavailable");
				return;
			}
			assertTrue(VerifiedFileTransfer.copyAtomic(object, target, size, hash, cache));
			assertTrue(FileIntegrity.matches(target, size, hash, cache));
			assertTrue(FileIntegrity.matchesNamed(object, size, hash, cache));
		}
		Path protectedObject = Files.writeString(temporaryDirectory.resolve("protected-object"), "protected-bytes", StandardCharsets.UTF_8);
		String protectedHash = HashUtils.getHash(protectedObject);
		long protectedSize = Files.size(protectedObject);
		ImmutableFiles.protect(protectedObject);
		Path temporary = temporaryDirectory.resolve(".object.123.tmp");
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("protected-cache"))) {
			cache.overwriteCache(protectedObject, protectedHash);
			VerifiedFileTransfer.copyNamedOrHashed(protectedObject, temporary, protectedSize, protectedHash, cache);
			assertTrue(Files.isWritable(temporary), "the link fallback's copy is reopened for the force sync, so it must come out writable");
			assertTrue(FileIntegrity.matches(temporary, protectedSize, protectedHash));
		}
	}

	@Test
	void failedPromotionLeavesTheSourceAndTypedMismatchPublishesOnlyMatchingBytes() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("failed-promotion-source"), "verified content", StandardCharsets.UTF_8);
		Path notADirectory = Files.writeString(temporaryDirectory.resolve("not-a-directory"), "not a directory", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertThrows(IOException.class, () -> VerifiedFileTransfer.promoteAtomic(source, notADirectory.resolve("target"), size, hash, null));
		assertTrue(Files.exists(source));
		ImmutableFiles.deleteIfExists(source);
		Path mismatchSource = Files.writeString(temporaryDirectory.resolve("mismatch-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/promotion-target");
		assertThrows(VerifiedFileTransfer.VerificationMismatchException.class,
				() -> VerifiedFileTransfer.promoteAtomic(mismatchSource, target, size, "0000000000000000000000000000000000000000", null));
		assertFalse(Files.exists(target));
		assertTrue(Files.exists(mismatchSource));
		VerifiedFileTransfer.promoteAtomic(mismatchSource, target, size, hash, null);
		assertTrue(FileIntegrity.matches(target, size, hash));
	}

	private static Path differentFileStoreDirectory(Path targetRoot) throws IOException {
		FileStore targetStore = Files.getFileStore(targetRoot);
		for (Path candidate : List.of(Path.of(System.getProperty("user.home")), Path.of("/dev/shm"), Path.of("/tmp"))) {
			if (!Files.isDirectory(candidate) || targetStore.equals(Files.getFileStore(candidate))) continue;
			try {
				return Files.createTempDirectory(candidate, "verified-transfer-test-");
			} catch (IOException ignored) {
				// Try the next writable filesystem.
			}
		}
		return null;
	}

	private static List<String> names(Path directory) throws IOException {
		try (var entries = Files.list(directory)) {
			return entries.map(path -> path.getFileName().toString()).sorted().toList();
		}
	}
}
