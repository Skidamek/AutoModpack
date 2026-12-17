package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.utils.HashUtils;

/** Atomic and verified publication of files and projections, including their filesystem fallbacks. */

class VerifiedFileTransferTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void atomicAndCreateOnlyCopiesSkipCorrectTargetsAndNeverReplaceDifferentBytes() throws IOException {
		Path source = Files
				.writeString(temporaryDirectory.resolve("store-object"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("mods/example.jar");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertTrue(
				publish(
						source, target, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).changed());
		assertFalse(Files.isSameFile(source, target));
		assertFalse(
				publish(
						source, target, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).changed());
		Files.writeString(target, "corrupt", StandardCharsets.UTF_8);
		assertTrue(
				publish(
						source, target, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE).changed());
		assertTrue(FileIntegrity.matches(target, size, hash));
		Path createSource = Files.writeString(
				temporaryDirectory.resolve("create-only-source"), "verified content", StandardCharsets.UTF_8);
		Path createTarget = temporaryDirectory.resolve("mods/create-only.jar");
		String createHash = HashUtils.getHash(createSource);
		long createSize = Files.size(createSource);
		assertTrue(
				publish(
						createSource, createTarget, createSize, createHash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.KEEP_EXISTING, VerifiedFileTransfer.Protection.MUTABLE)
						.changed());
		assertFalse(
				publish(
						createSource, createTarget, createSize, createHash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.KEEP_EXISTING, VerifiedFileTransfer.Protection.MUTABLE)
						.changed());
		Files.writeString(createTarget, "different", StandardCharsets.UTF_8);
		assertThrows(
				IOException.class,
				() -> publish(
						createSource, createTarget, createSize, createHash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.KEEP_EXISTING, VerifiedFileTransfer.Protection.MUTABLE));
		assertEquals("different", Files.readString(createTarget, StandardCharsets.UTF_8));
	}

	@Test
	void immutableCopyProtectsNewAndReplacedTargets() throws IOException {
		Path source = Files.writeString(
				temporaryDirectory.resolve("immutable-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/example");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertTrue(
				publish(
						source, target, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).changed());
		assertTrue(ImmutableFiles.isProtected(target));
		ImmutableFiles.protect(target);
		assertTrue(ImmutableFiles.isProtected(target));
		ImmutableFiles.allowOwnerWrite(target);
		Files.writeString(target, "corrupt", StandardCharsets.UTF_8);
		assertTrue(
				publish(
						source, target, size, hash, VerifiedFileTransfer.How.COPY,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE).changed());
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
			publish(
					source, target, size, hash, VerifiedFileTransfer.How.MOVE,
					VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			Path hashed = sourceDirectory.resolve("hashed-download");
			Files.writeString(hashed, "verified content", StandardCharsets.UTF_8);
			Path hashedTarget = temporaryDirectory.resolve("objects/hashed-cross-filesystem");
			String hashedHash = HashUtils.getHash(hashed);
			long hashedSize = Files.size(hashed);
			publish(
					hashed, hashedTarget, hashedSize, hashedHash, VerifiedFileTransfer.How.MOVE,
					VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE,
					hashedHash);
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
		Path source = Files
				.writeString(temporaryDirectory.resolve("hashed-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/hashed-target");
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertThrows(
				VerifiedFileTransfer.VerificationMismatchException.class,
				() -> promote(source, target, size, hash, "0000000000000000000000000000000000000000", null));
		assertThrows(
				VerifiedFileTransfer.VerificationMismatchException.class,
				() -> promote(source, target, size + 1, hash, hash, null));
		assertThrows(
				VerifiedFileTransfer.VerificationMismatchException.class,
				() -> promote(source, target, size, hash, null, null));
		assertFalse(Files.exists(target));
		assertTrue(Files.exists(source));
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			promote(source, target, size, hash, hash.toUpperCase(Locale.ROOT), cache);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			assertTrue(ImmutableFiles.isProtected(target));
			assertTrue(cache.matchesImmutable(target, size, hash));
		}
	}

	@Test
	void sealedPublicationRejectsAnUnsealedSourceAndConsumesASealedOne() throws IOException {
		Path source = Files
				.writeString(temporaryDirectory.resolve("sealed-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/sealed-target");
		Path control = Files
				.writeString(temporaryDirectory.resolve("sealed-control"), "control", StandardCharsets.UTF_8);
		ImmutableFiles.protect(control);
		if (!ImmutableFiles.isProtected(control)) {
			ImmutableFiles.unprotect(control);
			assumeTrue(false, "filesystem cannot enforce read-only files");
		}
		try {
			String hash = HashUtils.getHash(source);
			long size = Files.size(source);
			assertThrows(
					IOException.class,
					() -> VerifiedFileTransfer.publish(
							VerifiedFileTransfer.Request
									.of(
											source, target, size, hash, VerifiedFileTransfer.How.MOVE,
											VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
											VerifiedFileTransfer.Protection.IMMUTABLE)
									.deferred()
									.sealedSource()));
			assertFalse(Files.exists(target));
			assertTrue(Files.exists(source));
			ImmutableFiles.protectAndForce(source);
			assertTrue(ImmutableFiles.isSealed(source));
			Path parent = VerifiedFileTransfer
					.publish(
							VerifiedFileTransfer.Request
									.of(
											source, target, size, hash, VerifiedFileTransfer.How.MOVE,
											VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
											VerifiedFileTransfer.Protection.IMMUTABLE)
									.deferred()
									.sealedSource())
					.directory();
			assertEquals(target.toAbsolutePath().normalize().getParent(), parent);
			assertFalse(Files.exists(source));
			assertTrue(FileIntegrity.matches(target, size, hash));
			assertTrue(ImmutableFiles.isProtected(target));
		} finally {
			ImmutableFiles.unprotect(control);
		}
	}

	@Test
	void sealedMoveReplacesAProtectedTargetAndConsumesTheSealedSource() throws IOException {
		assumeTrue(readOnlyPolicyWorks(), "filesystem cannot enforce read-only files");
		Path source = Files
				.writeString(temporaryDirectory.resolve("move-source"), "verified content", StandardCharsets.UTF_8);
		Path targetDirectory = Files.createDirectories(temporaryDirectory.resolve("objects"));
		Path target = Files
				.writeString(targetDirectory.resolve("corrupt-object"), "corrupt content", StandardCharsets.UTF_8);
		ImmutableFiles.protect(target);
		assertTrue(ImmutableFiles.isProtected(target));
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		DurableFiles.moveOperation = (from, to, options) -> {
			if (ImmutableFiles.isProtected(to)) throw new AccessDeniedException(to.toString());
			Files.move(from, to, options);
		};
		try {
			assertTrue(
					publish(
							source, target, size, hash, VerifiedFileTransfer.How.MOVE,
							VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.changed());
		} finally {
			DurableFiles.moveOperation = null;
		}
		assertTrue(FileIntegrity.matches(target, size, hash));
		assertTrue(ImmutableFiles.isProtected(target));
		assertFalse(Files.exists(source));
	}

	@Test
	void projectionLinksRefreshNamedSourcesAndReportTheirFingerprint() throws Exception {
		Path object = Files.writeString(temporaryDirectory.resolve("object"), "named-bytes", StandardCharsets.UTF_8);
		Path projection = temporaryDirectory.resolve("active/video.mp4");
		String hash = HashUtils.getHash(object);
		long size = Files.size(object);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			cache.overwriteCache(object, hash);
			assertTrue(
					publish(
							object, projection, size, hash, VerifiedFileTransfer.How.LINK,
							VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE, cache)
							.changed());
			assertTrue(Files.isSameFile(object, projection));
			assertTrue(FileIntegrity.matchesNamed(object, size, hash, cache));
			assertTrue(FileIntegrity.matchesObject(projection, object, size, hash, cache));
			assertEquals(
					List.of("video.mp4"), names(projection.getParent()),
					"the direct publication creates no temporary to clean up");
			assertFalse(
					publish(
							object, projection, size, hash, VerifiedFileTransfer.How.LINK,
							VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE, cache)
							.changed(),
					"an already matching projection is left alone");
		}
		Path directObject = Files
				.writeString(temporaryDirectory.resolve("direct-object"), "direct-fingerprint", StandardCharsets.UTF_8);
		Path mods = Files.createDirectories(temporaryDirectory.resolve("mods"));
		Path directProjection = mods.resolve("file.jar");
		String directHash = HashUtils.getHash(directObject);
		long directSize = Files.size(directObject);
		ImmutableFiles.protect(directObject);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("direct-cache"))) {
			ValidatedSources sources = new ValidatedSources(cache);
			FileCache.FileFingerprint before = FileCache.statSnapshot(directObject).fingerprint();
			VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									directObject, directProjection, directSize, directHash,
									VerifiedFileTransfer.How.LINK, VerifiedFileTransfer.Collision.REPLACE,
									VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache)
							.sources(sources)
							.targetKnownAbsent(true));
			assertTrue(publication.changed());
			assertNotNull(publication.fingerprint());
			assertEquals(before.size(), publication.fingerprint().size());
			assertEquals(before.lastModifiedNanos(), publication.fingerprint().lastModifiedNanos());
			assertEquals(before.fileKey(), publication.fingerprint().fileKey());
			cache.overwriteCacheBatch(
					Map.of(directProjection, directHash), Map.of(directProjection, publication.fingerprint()),
					Set.of(directProjection));
			assertTrue(
					cache.matchesImmutable(directProjection, directSize, directHash),
					"a record seeded from the link's source fingerprint answers the published name");
		}
	}

	@Test
	void aTargetTheCallerBelievedAbsentAndAStaleTargetConvergeToTheObject() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object"), "published-bytes", StandardCharsets.UTF_8);
		Path mods = Files.createDirectories(temporaryDirectory.resolve("mods"));
		Path projection = Files.writeString(mods.resolve("file.jar"), "appeared-anyway", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(object);
		long size = Files.size(object);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			VerifiedFileTransfer.Publication publication = VerifiedFileTransfer.publish(
					VerifiedFileTransfer.Request
							.of(
									object, projection, size, hash, VerifiedFileTransfer.How.LINK,
									VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.cache(cache)
							.sources(new ValidatedSources(cache))
							.targetKnownAbsent(true));
			assertTrue(publication.changed());
			assertTrue(Files.isSameFile(object, projection), "the unobserved target converges to the verified object");
			assertEquals(List.of("file.jar"), names(mods));
		}
		Path staleObject = Files
				.writeString(temporaryDirectory.resolve("stale-object"), "replacement-bytes", StandardCharsets.UTF_8);
		Path staleMods = Files.createDirectories(temporaryDirectory.resolve("stale-mods"));
		Path stale = Files.writeString(staleMods.resolve("file.jar"), "stale-bytes", StandardCharsets.UTF_8);
		String staleHash = HashUtils.getHash(staleObject);
		long staleSize = Files.size(staleObject);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("stale-cache"))) {
			cache.overwriteCache(staleObject, staleHash);
			assertTrue(
					publish(
							staleObject, stale, staleSize, staleHash, VerifiedFileTransfer.How.LINK,
							VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE, cache)
							.changed());
			assertTrue(Files.isSameFile(staleObject, stale));
			assertEquals(
					List.of("file.jar"), names(staleMods),
					"the replace path moves its temporary instead of probing it afterwards");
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
			assertTrue(
					publish(
							object, projection, size, hash, VerifiedFileTransfer.How.LINK,
							VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE)
							.changed());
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
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			assertTrue(cache.matchesImmutable(object, size, hash));
			try {
				Files.createLink(temporaryDirectory.resolve("alias"), object);
			} catch (UnsupportedOperationException | FileSystemException e) {
				assumeTrue(false, "hardlinks unavailable");
				return;
			}
			assertTrue(
					publish(
							object, target, size, hash, VerifiedFileTransfer.How.COPY,
							VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE, cache)
							.changed());
			assertTrue(FileIntegrity.matches(target, size, hash, cache));
			assertTrue(FileIntegrity.matchesNamed(object, size, hash, cache));
		}
		Path protectedObject = Files
				.writeString(temporaryDirectory.resolve("protected-object"), "protected-bytes", StandardCharsets.UTF_8);
		String protectedHash = HashUtils.getHash(protectedObject);
		long protectedSize = Files.size(protectedObject);
		ImmutableFiles.protect(protectedObject);
		Path temporary = temporaryDirectory.resolve(".object.123.tmp");
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("protected-cache"))) {
			cache.overwriteCache(protectedObject, protectedHash);
			publish(
					protectedObject, temporary, protectedSize, protectedHash, VerifiedFileTransfer.How.COPY,
					VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.MUTABLE, cache);
			assertTrue(
					Files.isWritable(temporary),
					"the link fallback's copy is reopened for the force sync, so it must come out writable");
			assertTrue(FileIntegrity.matches(temporary, protectedSize, protectedHash));
		}
	}

	@Test
	void failedPromotionLeavesTheSourceAndTypedMismatchPublishesOnlyMatchingBytes() throws IOException {
		Path source = Files.writeString(
				temporaryDirectory.resolve("failed-promotion-source"), "verified content", StandardCharsets.UTF_8);
		Path notADirectory = Files
				.writeString(temporaryDirectory.resolve("not-a-directory"), "not a directory", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		assertThrows(
				IOException.class,
				() -> publish(
						source, notADirectory.resolve("target"), size, hash, VerifiedFileTransfer.How.MOVE,
						VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE));
		assertTrue(Files.exists(source));
		ImmutableFiles.deleteIfExists(source);
		Path mismatchSource = Files
				.writeString(temporaryDirectory.resolve("mismatch-source"), "verified content", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("objects/promotion-target");
		assertThrows(
				VerifiedFileTransfer.VerificationMismatchException.class,
				() -> publish(
						mismatchSource, target, size, "0000000000000000000000000000000000000000",
						VerifiedFileTransfer.How.MOVE, VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
						VerifiedFileTransfer.Protection.IMMUTABLE));
		assertFalse(Files.exists(target));
		assertTrue(Files.exists(mismatchSource));
		publish(
				mismatchSource, target, size, hash, VerifiedFileTransfer.How.MOVE,
				VerifiedFileTransfer.Collision.ALWAYS_REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE);
		assertTrue(FileIntegrity.matches(target, size, hash));
	}

	private enum TargetState {
		ABSENT, STALE, CORRECT, DIFFERENT
	}

	@ParameterizedTest(name = "{0} {1} {2} target {3}")
	@MethodSource("publicationMatrix")
	void publicationMatrixKeepsTheTargetAndCacheContract(
			VerifiedFileTransfer.How how,
			VerifiedFileTransfer.Collision collision,
			VerifiedFileTransfer.Protection protection,
			TargetState state) throws IOException {
		String content = "verified content";
		Path source = Files.writeString(temporaryDirectory.resolve("source"), content, StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(source);
		long size = Files.size(source);
		Path target = temporaryDirectory.resolve("targets/file.bin");
		Files.createDirectories(target.getParent());
		if (protection == VerifiedFileTransfer.Protection.IMMUTABLE) {
			assumeTrue(readOnlyPolicyWorks(), "filesystem cannot enforce read-only files");
		}
		switch (state) {
			case ABSENT -> {
			}
			case STALE -> Files.write(target, "x".repeat((int) size).getBytes(StandardCharsets.UTF_8));
			case CORRECT -> Files.writeString(target, content, StandardCharsets.UTF_8);
			case DIFFERENT -> Files.writeString(target, "different", StandardCharsets.UTF_8);
		}

		boolean refused = collision == VerifiedFileTransfer.Collision.KEEP_EXISTING
				&& (state == TargetState.STALE || state == TargetState.DIFFERENT);
		boolean expectedChanged = state != TargetState.CORRECT
				|| collision == VerifiedFileTransfer.Collision.ALWAYS_REPLACE
				|| how == VerifiedFileTransfer.How.MOVE && collision != VerifiedFileTransfer.Collision.KEEP_EXISTING;
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			if (refused) {
				assertThrows(
						IOException.class,
						() -> publish(source, target, size, hash, how, collision, protection, cache));
				assertTrue(Files.exists(target));
				assertTrue(Files.exists(source));
				return;
			}
			VerifiedFileTransfer.Publication publication = publish(
					source, target, size, hash, how, collision, protection, cache);
			assertEquals(expectedChanged, publication.changed());
			assertEquals(target.toAbsolutePath().normalize().getParent(), publication.directory());
			assertTrue(Files.exists(target));
			assertTrue(FileIntegrity.matches(target, size, hash), "the target holds the advertised bytes");
			if (how == VerifiedFileTransfer.How.MOVE) {
				assertEquals(
						!expectedChanged, Files.exists(source), "a move consumes its source only when it publishes");
			} else {
				assertTrue(Files.exists(source), "a copy or link leaves its source in place");
			}
			if (how == VerifiedFileTransfer.How.LINK && expectedChanged) {
				assertTrue(Files.isSameFile(source, target), "a link publishes the verified object inode");
			}
			if (protection == VerifiedFileTransfer.Protection.IMMUTABLE) assertTrue(ImmutableFiles.isProtected(target));
			else assertFalse(ImmutableFiles.isProtected(target));
		}
	}

	static Stream<Arguments> publicationMatrix() {
		List<Arguments> cells = new ArrayList<>();
		for (VerifiedFileTransfer.How how : VerifiedFileTransfer.How.values()) {
			for (VerifiedFileTransfer.Collision collision : VerifiedFileTransfer.Collision.values()) {
				for (VerifiedFileTransfer.Protection protection : VerifiedFileTransfer.Protection.values()) {
					for (TargetState state : TargetState.values()) {
						cells.add(Arguments.of(how, collision, protection, state));
					}
				}
			}
		}
		return cells.stream();
	}

	private boolean readOnlyPolicyWorks() throws IOException {
		Path control = Files
				.writeString(temporaryDirectory.resolve("protection-control"), "control", StandardCharsets.UTF_8);
		ImmutableFiles.protect(control);
		boolean enforced = ImmutableFiles.isProtected(control);
		ImmutableFiles.unprotect(control);
		return enforced;
	}

	private static VerifiedFileTransfer.Publication publish(
			Path source,
			Path target,
			long size,
			String hash,
			VerifiedFileTransfer.How how,
			VerifiedFileTransfer.Collision collision,
			VerifiedFileTransfer.Protection protection) throws IOException {
		return VerifiedFileTransfer
				.publish(VerifiedFileTransfer.Request.of(source, target, size, hash, how, collision, protection));
	}

	private static VerifiedFileTransfer.Publication publish(
			Path source,
			Path target,
			long size,
			String hash,
			VerifiedFileTransfer.How how,
			VerifiedFileTransfer.Collision collision,
			VerifiedFileTransfer.Protection protection,
			FileCache cache) throws IOException {
		return VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(source, target, size, hash, how, collision, protection).cache(cache));
	}

	private static VerifiedFileTransfer.Publication publish(
			Path source,
			Path target,
			long size,
			String hash,
			VerifiedFileTransfer.How how,
			VerifiedFileTransfer.Collision collision,
			VerifiedFileTransfer.Protection protection,
			String callerSha1) throws IOException {
		return VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(source, target, size, hash, how, collision, protection)
						.callerSha1(callerSha1));
	}

	private static void promote(Path source, Path target, long size, String hash, String callerSha1, FileCache cache)
			throws IOException {
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request
						.of(
								source, target, size, hash, VerifiedFileTransfer.How.MOVE,
								VerifiedFileTransfer.Collision.ALWAYS_REPLACE,
								VerifiedFileTransfer.Protection.IMMUTABLE)
						.callerSha1(callerSha1)
						.cache(cache));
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
