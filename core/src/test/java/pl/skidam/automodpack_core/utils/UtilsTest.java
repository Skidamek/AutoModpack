package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** File identity, immutable publication, path folding, OS budgets, and the small pure helpers around them. */

class UtilsTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void protectionAndContentShareOneForceAndResealingStillForcesOnce() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("private.bin"), "verified content");
		Path control = Files.writeString(temporaryDirectory.resolve("control.bin"), "control");
		ImmutableFiles.protect(control);
		boolean expectedProtection = ImmutableFiles.isProtected(control);
		Path recording = temporaryDirectory.resolve("forces.jfr");
		try (Recording events = new Recording()) {
			events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
			events.start();
			ImmutableFiles.protectAndForce(file);
			events.stop();
			events.dump(recording);
		}
		try {
			assertEquals("verified content", Files.readString(file));
			assertEquals(expectedProtection, ImmutableFiles.isProtected(file), "the existing enforcement or degraded policy is unchanged");
			assertEquals(1, forceEvents(recording, file), "a content force is never skipped or followed by a redundant protection force");
		} finally {
			ImmutableFiles.unprotect(file);
			ImmutableFiles.unprotect(control);
		}
		ImmutableFiles.protectAndForce(file);
		assertEquals(expectedProtection, ImmutableFiles.isProtected(file));
		Path reopenRecording = temporaryDirectory.resolve("reopen-forces.jfr");
		try (Recording events = new Recording()) {
			events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
			events.start();
			ImmutableFiles.protectAndForce(file);
			events.stop();
			events.dump(reopenRecording);
		} finally {
			ImmutableFiles.unprotect(file);
		}
		assertEquals("verified content", Files.readString(file));
		assertEquals(1, forceEvents(reopenRecording, file), "reopening a sealed file still forces its content once");
	}

	@Test
	void forceAndProtectRejectsDirectoriesAndMissingFilesAndLeavesNoProbes() throws Exception {
		assertThrows(IOException.class, () -> ImmutableFiles.protectAndForce(temporaryDirectory));
		assertThrows(IOException.class, () -> ImmutableFiles.protectAndForce(temporaryDirectory.resolve("missing")));
		Path first = Files.writeString(temporaryDirectory.resolve("a.bin"), "a", StandardCharsets.UTF_8);
		Path second = Files.writeString(temporaryDirectory.resolve("b.bin"), "b", StandardCharsets.UTF_8);
		try {
			ImmutableFiles.protect(first);
			ImmutableFiles.protect(second);
			try (Stream<Path> stream = Files.list(temporaryDirectory)) {
				assertTrue(stream.noneMatch(path -> path.getFileName().toString().startsWith(".read-only-probe-")));
			}
		} finally {
			ImmutableFiles.unprotect(first);
			ImmutableFiles.unprotect(second);
		}
	}

	@Test
	void everyIoErrorFromTheForceInvocationIsTerminalAndAPreCallInterruptNeverInvokesIt() throws Exception {
		for (var cause : List.of(new IOException("Input/output error"), new AccessDeniedException("sharing"), new ClosedByInterruptException())) {
			AtomicInteger calls = new AtomicInteger();
			try (var channel = new ForceChannel(cause, calls)) {
				var failure = assertThrows(ImmutableFiles.ForceFailedException.class, () -> ImmutableFiles.force(channel, Path.of("held.obj")));
				assertSame(cause, failure.getCause());
				assertEquals(1, calls.get());
				assertTrue(channel.metadata);
			} finally {
				Thread.interrupted();
			}
		}
		AtomicInteger calls = new AtomicInteger();
		try (var channel = new ForceChannel(null, calls)) {
			Thread.currentThread().interrupt();
			assertThrows(ClosedByInterruptException.class, () -> ImmutableFiles.force(channel, Path.of("held.obj")));
			assertEquals(0, calls.get());
			assertTrue(Thread.currentThread().isInterrupted());
		} finally {
			Thread.interrupted();
		}
		AtomicInteger successful = new AtomicInteger();
		try (var channel = new ForceChannel(null, successful)) {
			ImmutableFiles.force(channel, Path.of("held.obj"));
			assertEquals(1, successful.get());
			assertTrue(channel.metadata);
		}
	}

	private static long forceEvents(Path recording, Path file) throws IOException {
		Path expected = file.toAbsolutePath().normalize();
		return RecordingFile.readAllEvents(recording).stream().filter(event -> event.getEventType().getName().equals("jdk.FileForce")).map(event -> event.getString("path"))
				.filter(Objects::nonNull).map(path -> Path.of(path).toAbsolutePath().normalize()).filter(expected::equals).count();
	}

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

	@Test
	void nonAtomicRenameFallbackPublishesTheTemporaryWhole() throws IOException {
		Path target = Files.writeString(temporaryDirectory.resolve("target.json"), "old", StandardCharsets.UTF_8);
		Path temporary = Files.writeString(temporaryDirectory.resolve(".target.json.tmp"), "new", StandardCharsets.UTF_8);
		DurableFiles.replaceWithoutAtomicRename(temporary, target, new AtomicMoveNotSupportedException("source", "target", "simulated reason"));
		assertEquals("new", Files.readString(target, StandardCharsets.UTF_8));
		assertFalse(Files.exists(temporary));
	}

	@Test
	void linkedDirectoriesAndLeavesAreRefusedWhileAProvenDirectoryStaysProven() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("object"), "outside");
		Files.createSymbolicLink(root.resolve("config"), outside);
		IOException linked = assertThrows(IOException.class, () -> FileTrees.Confinement.under(root).resolve("config/object", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("config"), linked.getMessage());
		Path leafRoot = Files.createDirectories(temporaryDirectory.resolve("managed-leaf"));
		Path config = Files.createDirectories(leafRoot.resolve("config"));
		Files.writeString(config.resolve("first.toml"), "first");
		FileTrees.Confinement pass = FileTrees.Confinement.under(leafRoot);
		assertEquals(config.resolve("first.toml"), pass.resolve("config/first.toml", "Transaction target"));
		Path elsewhere = Files.writeString(temporaryDirectory.resolve("elsewhere.toml"), "elsewhere");
		Files.createSymbolicLink(config.resolve("second.toml"), elsewhere);
		IOException leaf = assertThrows(IOException.class, () -> pass.resolve("config/second.toml", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + config.resolve("second.toml"), leaf.getMessage());
		Path freshRoot = Files.createDirectories(temporaryDirectory.resolve("fresh-managed"));
		Path freshConfig = Files.createDirectories(freshRoot.resolve("config"));
		Files.writeString(freshConfig.resolve("first.toml"), "first");
		assertEquals(freshConfig.resolve("first.toml"), FileTrees.Confinement.under(freshRoot).resolve("config/first.toml", "Transaction target"));
		Path moved = temporaryDirectory.resolve("moved-config");
		Files.move(freshConfig, moved);
		Path freshOutside = Files.createDirectories(temporaryDirectory.resolve("fresh-outside"));
		Files.writeString(freshOutside.resolve("first.toml"), "outside");
		Files.createSymbolicLink(freshConfig, freshOutside);
		IOException fresh = assertThrows(IOException.class, () -> FileTrees.Confinement.under(freshRoot).resolve("config/second.toml", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + freshConfig, fresh.getMessage());
	}

	@Test
	void invalidationRefusesASwappedDirectoryButKeepsAProvenSibling() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path config = Files.createDirectories(root.resolve("config"));
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path removed = Files.writeString(config.resolve("removed.toml"), "removed");
		FileTrees.Confinement execution = FileTrees.Confinement.under(root);
		assertEquals(mods.resolve("kept.jar"), execution.resolve("mods/kept.jar", "Operation target"));
		assertEquals(config.resolve("next.toml"), execution.resolve("config/next.toml", "Operation target"));
		Path moved = temporaryDirectory.resolve("moved-config");
		Files.move(config, moved);
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.createSymbolicLink(config, outside);
		execution.invalidate(removed);
		IOException refused = assertThrows(IOException.class, () -> execution.resolve("config/next.toml", "Operation target"));
		assertEquals("Operation target contains a symbolic link: " + config, refused.getMessage());
		assertEquals(mods.resolve("kept.jar"), execution.resolve("mods/kept.jar", "Operation target"), "invalidating one subtree must not throw a sibling's proof away");
	}

	@Test
	void relativePathCannotEscapeAndReadOnlyManagedFilesStillDelete() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		IOException refused = assertThrows(IOException.class, () -> FileTrees.Confinement.under(root).resolve("../outside", "Transaction target"));
		assertEquals("Transaction target escapes its root: " + root.resolve("../outside").normalize(), refused.getMessage());
		Path deleteRoot = Files.createDirectories(temporaryDirectory.resolve("delete-managed"));
		Path file = Files.writeString(deleteRoot.resolve("object"), "immutable");
		DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
		assumeTrue(dos != null, "requires a DOS read-only attribute view");
		dos.setReadOnly(true);
		try {
			FileTrees.delete(deleteRoot);
		} finally {
			if (Files.exists(file)) {
				dos.setReadOnly(false);
				Files.deleteIfExists(file);
			}
			Files.deleteIfExists(deleteRoot);
		}
		assertFalse(Files.exists(deleteRoot));
	}

	@Test
	void aPlayerConfiguredRootMayRedirectButItsDescendantsMayNot() throws IOException {
		Path real = Files.createDirectories(temporaryDirectory.resolve("real-game"));
		Path root = temporaryDirectory.resolve("linked-game");
		try {
			Files.createSymbolicLink(root, real);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		FileTrees.Confinement trusted = FileTrees.Confinement.under(root, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of());
		assertEquals(root.resolve("mods/alpha.jar"), trusted.resolve("mods/alpha.jar", "Transaction target"));
		assertThrows(IOException.class, () -> FileTrees.Confinement.under(root).resolve("mods/alpha.jar", "Transaction target"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("secret.txt"), "outside");
		Files.createSymbolicLink(real.resolve("escape"), outside);
		IOException refused = assertThrows(IOException.class, () -> trusted.resolve("escape/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("escape"), refused.getMessage());
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocatedMods = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		try {
			Files.createSymbolicLink(game.resolve("mods"), relocatedMods);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		FileTrees.Confinement relocated = FileTrees.Confinement.under(game, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of(game.resolve("mods")));
		assertEquals(game.resolve("mods/alpha.jar"), relocated.resolve("mods/alpha.jar", "Pack path"));
		assertThrows(IOException.class, () -> FileTrees.Confinement.under(game, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of()).resolve("mods/alpha.jar", "Pack path"));
		Path gameOutside = Files.createDirectories(temporaryDirectory.resolve("game-outside"));
		Files.writeString(gameOutside.resolve("nested.jar"), "outside");
		Files.createSymbolicLink(relocatedMods.resolve("nested"), gameOutside);
		IOException inner = assertThrows(IOException.class, () -> relocated.resolve("mods/nested/nested.jar", "Pack path"));
		assertEquals("Pack path contains a symbolic link: " + game.resolve("mods/nested"), inner.getMessage());
	}

	@Test
	void junctionPlayerRootIsTrustedButInnerJunctionIsRefused() throws Exception {
		assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		Path real = Files.createDirectories(temporaryDirectory.resolve("real-game"));
		Path root = temporaryDirectory.resolve("linked-game");
		assertEquals(0, TestDataRoot.mklinkJunction(root, real), "mklink /J should succeed without elevation");
		FileTrees.requirePlayerDirectory(root, "Game directory");
		FileTrees.Confinement trusted = FileTrees.Confinement.under(root, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of());
		assertEquals(root.resolve("mods/alpha.jar"), trusted.resolve("mods/alpha.jar", "Transaction target"));
		assertThrows(IOException.class, () -> FileTrees.Confinement.under(root).resolve("mods/alpha.jar", "Transaction target"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("secret.txt"), "outside");
		Path escape = real.resolve("escape");
		assertEquals(0, TestDataRoot.mklinkJunction(escape, outside), "mklink /J should succeed without elevation");
		IOException refused = assertThrows(IOException.class, () -> trusted.resolve("escape/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("escape"), refused.getMessage());
	}

	@Test
	void junctionInsideManagedRootIsRefusedAndDeletingItKeepsTheTarget() throws Exception {
		assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path kept = Files.writeString(outside.resolve("kept.txt"), "must survive");
		Path junction = root.resolve("linked");
		assertEquals(0, TestDataRoot.mklinkJunction(junction, outside), "mklink /J should succeed without elevation");
		assertFalse(Files.isSymbolicLink(junction), "the defect this guards: Java does not call a junction a symbolic link");
		assertTrue(Files.isDirectory(junction, LinkOption.NOFOLLOW_LINKS));
		IOException refused = assertThrows(IOException.class, () -> FileTrees.Confinement.under(root).resolve("linked/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + junction, refused.getMessage());
		FileTrees.delete(root);
		assertFalse(Files.exists(root));
		assertTrue(Files.exists(kept), "deleting the managed tree must remove the junction entry, not its target's contents");
	}

	@Test
	void cacheBackedMatchReusesTheIdentityHashAndTreatsDirectoriesAsMismatches() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("object.bin"), "expected-bytes", StandardCharsets.UTF_8);
		long size = Files.size(file);
		String hash = HashUtils.getHash(file);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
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
	void observedHashAndHardlinkObjectsTrustTheNamedTripwire() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("live.bin"), "pack-bytes", StandardCharsets.UTF_8);
		long size = Files.size(file);
		String hash = HashUtils.getHash(file);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			assertEquals(hash, FileIntegrity.observedHash(file, size, hash, cache));
			Files.writeString(file, "other-bytes", StandardCharsets.UTF_8);
			assertNotEquals(hash, FileIntegrity.observedHash(file, size, hash, cache));
			Path object = Files.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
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
	void identityAnswersHoldAcrossTheFixtureMatrix() throws Exception {
		Path object = Files.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		long size = Files.size(object);
		String hash = HashUtils.getHash(object);
		Path copied = Files.writeString(temporaryDirectory.resolve("copied.bin"), "named-bytes", StandardCharsets.UTF_8);
		Path edited = Files.writeString(temporaryDirectory.resolve("edited.bin"), "tampered-x!", StandardCharsets.UTF_8);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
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
		Path copy = Files.writeString(temporaryDirectory.resolve("gone-projection"), "named-bytes", StandardCharsets.UTF_8);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("gone-cache"))) {
			assertTrue(FileIntegrity.matchesNamed(copy, size, hash, cache));
			Files.delete(gone);
			assertTrue(FileIntegrity.matchesObject(copy, gone, size, hash, cache), "a published copy still matches when the canonical object is gone");
		}
	}

	@Test
	void reservedWindowsNamesMatchBeforeAnyExtension() {
		for (String name : List.of("CON", "con", "con.txt", "AUX.tar.gz", "Nul", "lpt0", "lpt9", "com0.tar.gz")) assertTrue(OsPaths.isReservedWindowsDeviceName(name), name);
		for (String name : List.of("com10", "connection", "auxiliary.tar.gz", "normal.txt")) assertFalse(OsPaths.isReservedWindowsDeviceName(name), name);
	}

	@Test
	void anInsensitiveFoldJoinsCaseNormalizationAndNtfsSpellings() {
		assertEquals(PathFold.key("config/Caf\u00e9.toml"), PathFold.key("CONFIG/cafe\u0301.TOML"));
		assertEquals(PathFold.key("config/\u03c3.txt"), PathFold.key("config/\u03c2.txt"));
		assertEquals(PathFold.key("config/\u0131.txt"), PathFold.key("config/i.txt"));
		assertEquals(PathFold.key("config/stra\u00dfe.txt"), PathFold.key("config/strasse.txt"));
		assertEquals(PathFold.key("config/\ufb01le.txt"), PathFold.key("config/file.txt"));
		assertEquals(PathFold.key("config/\u039F\u0394\u039F\u03A3/a.toml"), PathFold.key("config/\u03BF\u03B4\u03BF\u03C3/a.toml"));
		assertEquals(PathFold.key("config/stra\u00DFe.toml"), PathFold.key("config/STRA\u1E9EE.toml"));
	}

	@Test
	void onlyTheFilesystemJoinsTwoSpellingsAndHardlinksStayTwoNames() throws Exception {
		Files.writeString(temporaryDirectory.resolve("named"), "a");
		boolean folds = Files.exists(temporaryDirectory.resolve("NAMED"));
		assertTrue(PathFold.sameFile(temporaryDirectory, "named", "named"));
		assertEquals(folds, PathFold.sameFile(temporaryDirectory, "named", "NAMED"));
		assertFalse(PathFold.sameFile(temporaryDirectory, "named", "missing"));
		Files.writeString(temporaryDirectory.resolve("Dup"), "x");
		assumeFalse(Files.exists(temporaryDirectory.resolve("dup")), "needs a case-sensitive filesystem");
		Files.createLink(temporaryDirectory.resolve("dup"), temporaryDirectory.resolve("Dup"));
		assertTrue(Files.isSameFile(temporaryDirectory.resolve("Dup"), temporaryDirectory.resolve("dup")));
		assertFalse(PathFold.sameFile(temporaryDirectory, "Dup", "dup"), "two entries of one object are two names, as a pack's equal-byte projection rows are");
	}

	@Test
	void fileAndByteSha1ShareCanonicalEncodingAndValidation() throws IOException {
		Path file = Files.writeString(temporaryDirectory.resolve("test-hash.txt"), "test content 2137!", StandardCharsets.UTF_8);
		assertEquals("16883d77e42fcb574c70e31cda49b3f955a48be8", HashUtils.getHash(file));
		byte[] bytes = "test content 2137!".getBytes(StandardCharsets.UTF_8);
		assertEquals("16883d77e42fcb574c70e31cda49b3f955a48be8", HashUtils.sha1(bytes));
		assertEquals(HashUtils.sha1(bytes), HashUtils.sha1("test content 2137!"));
		assertTrue(HashUtils.isSha1("16883d77e42fcb574c70e31cda49b3f955a48be8"));
		assertTrue(HashUtils.isSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
		assertTrue(HashUtils.isCanonicalSha1("16883d77e42fcb574c70e31cda49b3f955a48be8"));
		assertFalse(HashUtils.isCanonicalSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
		assertEquals("16883d77e42fcb574c70e31cda49b3f955a48be8", HashUtils.normalizeSha1("16883D77E42FCB574C70E31CDA49B3F955A48BE8"));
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
		Path file = Files.writeString(temporaryDirectory.resolve("murmur-test.txt"), "test content 2137!", StandardCharsets.UTF_8);
		assertEquals("3151456706", HashUtils.getCurseforgeMurmurHash(file));
		Path cleanFile = Files.writeString(temporaryDirectory.resolve("clean.txt"), "test", StandardCharsets.UTF_8);
		Path messyFile = Files.writeString(temporaryDirectory.resolve("messy.txt"), " t\te\ns\rt ", StandardCharsets.UTF_8);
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
		IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> HashUtils.requireDigest("invalid", "test"));
		assertEquals("Invalid test", failure.getMessage());
	}

	@Test
	void nestedJarsOpenAtDepthAndMissingEntriesFailLoudly() throws IOException {
		byte[] inner = jar(Map.of("inner.txt", "one".getBytes(StandardCharsets.UTF_8)));
		byte[] deepest = jar(Map.of("deep.txt", "two".getBytes(StandardCharsets.UTF_8)));
		Path jar = temporaryDirectory.resolve("root.jar");
		Files.write(jar, jar(Map.of("META-INF/jars/inner.jar", inner, "META-INF/jars/middle.jar", jar(Map.of("META-INF/jars/deep.jar", deepest)))));
		try (var in = JarUtils.openNestedJar(jar, List.of("META-INF/jars/inner.jar"))) {
			assertArrayEquals(inner, in.readAllBytes());
		}
		try (var in = JarUtils.openNestedJar(jar, List.of("META-INF/jars/middle.jar", "META-INF/jars/deep.jar"))) {
			assertArrayEquals(deepest, in.readAllBytes());
		}
		assertThrows(IOException.class, () -> JarUtils.openNestedJar(jar, List.of("META-INF/jars/absent.jar")));
		assertThrows(IOException.class, () -> JarUtils.openNestedJar(jar, List.of("META-INF/jars/inner.jar", "META-INF/jars/absent.jar")));
	}

	@Test
	void aCleanJarStreamsButACorruptLaterEntryFailsValidation() throws IOException {
		byte[] payload = jar(Map.of("a.txt", "a".getBytes(StandardCharsets.UTF_8), "b.txt", "b".getBytes(StandardCharsets.UTF_8)));
		JarUtils.validateStreamedJar(new ByteArrayInputStream(payload));
		assertThrows(IOException.class, () -> JarUtils.validateStreamedJar(new ByteArrayInputStream(corruptSecondDataDescriptor(payload))));
	}

	private static byte[] corruptSecondDataDescriptor(byte[] zip) {
		byte[] signature = {0x50, 0x4B, 0x07, 0x08};
		int occurrences = 0;
		for (int index = 0; index <= zip.length - signature.length; index++) {
			boolean match = true;
			for (int offset = 0; offset < signature.length; offset++) if (zip[index + offset] != signature[offset]) match = false;
			if (!match) continue;
			occurrences++;
			if (occurrences == 2) {
				zip[index] ^= 0x5A;
				return zip;
			}
		}
		throw new IllegalArgumentException("Zip has no second data descriptor");
	}

	private static byte[] jar(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}

	@Test
	void semanticVersionsOrderTheRealisticModSpace() {
		assertEquals(0, compare("1.0.0+build.5", "1.0.0+build.2"));
		assertEquals(0, compare("v1.2.3", "1.2.3"));
		assertOrder("1.0.0-beta.1", "1.0.0-rc.1", "1.0.0");
		assertOrder("1.0.0-dev", "1.0.0-SNAPSHOT", "1.0.0-alpha.1");
		assertTrue(compare("1.0.0-SNAPSHOT", "1.0.0") < 0);
		assertTrue(compare("1.0.0-fabric", "1.0.0") > 0);
		assertTrue(compare("0.5.3f", "0.5.3") > 0);
		assertTrue(compare("1.16", "1.16.5") < 0);
		assertTrue(compare("1.19.2-v2", "1.19.2") > 0);
		assertTrue(compare("1.2.3-rc1", "1.2.3") < 0);
		assertTrue(compare("1.2.3-beta.1", "1.2.3-beta.2") < 0);
		assertTrue(compare("1.0.0-BETA.1", "1.0.0-beta.2") < 0);
		assertTrue(compare("1.19.2", "1.19.10") < 0);
	}

	@Test
	void semanticVersionParsingIsTolerantWhileStrictParseAndSaturationKeepTheirRules() {
		assertNull(SemanticVersion.parseOrNull(null));
		assertNull(SemanticVersion.parseOrNull("   "));
		assertNotNull(SemanticVersion.parseOrNull("not-a-version"));
		assertThrows(IllegalArgumentException.class, () -> SemanticVersion.parse("1.2"));
		assertThrows(IllegalArgumentException.class, () -> SemanticVersion.parse("abc"));
		assertEquals("1.2.3.rc.9", SemanticVersion.parse("1.2.3-rc.9").toString());
		for (int digits = 19; digits <= 45; digits++) assertEquals(Long.MAX_VALUE, SemanticVersion.parseOrNull("1.0.0-" + "9".repeat(digits)).tail().get(0).number(), digits + " digits");
		assertOrder("4294967297.0.0", "8589934593.0.0", "12884901889.0.0");
		assertTrue(compare("1.0.0-" + "9".repeat(40), "1.0.0") > 0);
	}

	@Test
	void pluralCategoriesFollowEachLanguageFamily() {
		for (String language : List.of("en", "de", "es", "hu", "xx", "")) {
			assertCategory(language, 0, PluralCategory.OTHER);
			assertCategory(language, 1, PluralCategory.ONE);
			assertCategory(language, 2, PluralCategory.OTHER);
			assertCategory(language, 21, PluralCategory.OTHER);
		}
		assertCategory("pl", 1, PluralCategory.ONE);
		assertCategory("pl", 2, PluralCategory.FEW);
		assertCategory("pl", 4, PluralCategory.FEW);
		for (int count : List.of(5, 11, 12, 13, 14, 21, 112, 23423412, 23423413, 23423414)) assertCategory("pl", count, PluralCategory.MANY);
		assertCategory("pl", 22, PluralCategory.FEW);
		assertCategory("pl", 23423422, PluralCategory.FEW);
		assertCategory("szl", 3, PluralCategory.FEW);
		assertCategory("szl", 5, PluralCategory.MANY);
		assertCategory("ru", 1, PluralCategory.ONE);
		assertCategory("ru", 2, PluralCategory.FEW);
		assertCategory("ru", 5, PluralCategory.MANY);
		assertCategory("ru", 11, PluralCategory.MANY);
		assertCategory("ru", 21, PluralCategory.ONE);
		assertCategory("ru", 22, PluralCategory.FEW);
		assertCategory("ru", 111, PluralCategory.MANY);
		assertCategory("ru", 121, PluralCategory.ONE);
		assertCategory("ru", 23423411, PluralCategory.MANY);
		assertCategory("ru", 23423421, PluralCategory.ONE);
		assertCategory("uk", 2, PluralCategory.FEW);
		assertCategory("uk", 12, PluralCategory.MANY);
		assertCategory("uk", 21, PluralCategory.ONE);
		assertCategory("fr", 0, PluralCategory.ONE);
		assertCategory("fr", 2, PluralCategory.OTHER);
		assertCategory("pt", 0, PluralCategory.ONE);
		assertCategory("zh", 1, PluralCategory.OTHER);
		assertCategory("zh", 5, PluralCategory.OTHER);
		assertCategory("ko", 3, PluralCategory.OTHER);
		assertCategory("pl_PL", 3, PluralCategory.FEW);
		assertCategory("pt-BR", 0, PluralCategory.ONE);
		assertCategory("zh_CN", 2, PluralCategory.OTHER);
	}

	private static void assertCategory(String language, long count, PluralCategory expected) {
		assertEquals(expected, PluralCategory.select(language, count), language + " count " + count);
	}

	@Test
	void footerDistributionFillsTheRailAndLeavesTheRemainderOnTheLastButton() {
		ActionAreaLayout.Layout three = ActionAreaLayout.fromTop(10, 0, 600, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 3)));
		assertEquals(610, three.placements().get(2).x() + three.placements().get(2).width());
		ActionAreaLayout.Layout narrow = ActionAreaLayout.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 3)));
		assertEquals(100, narrow.placements().get(0).width());
		assertEquals(100, narrow.placements().get(1).width());
		assertEquals(102, narrow.placements().get(2).width());
		assertTrue(narrow.placements().get(0).width() >= ActionAreaLayout.MIN_BUTTON_WIDTH);
		assertEquals(320, narrow.placements().get(2).x() + narrow.placements().get(2).width());
		ActionAreaLayout.Layout two = ActionAreaLayout.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 2)));
		assertEquals(153, two.placements().get(0).width());
		assertEquals(153, two.placements().get(1).width());
		assertEquals(320, two.placements().get(1).x() + two.placements().get(1).width());
	}

	@Test
	void loneButtonsAreCenteredOrFillANarrowRailAndRowsStackByButtonHeight() {
		ActionAreaLayout.Layout lone = ActionAreaLayout.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 1)));
		assertEquals(ActionAreaLayout.LONE_BUTTON, lone.placements().get(0).width());
		assertEquals(65, lone.placements().get(0).x());
		ActionAreaLayout.Layout narrow = ActionAreaLayout.fromTop(10, 0, 180, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 1)));
		assertEquals(180, narrow.placements().get(0).width());
		assertEquals(10, narrow.placements().get(0).x());
		ActionAreaLayout.Layout rows = ActionAreaLayout.fromTop(10, 0, 310, ActionAreaLayout.GAP,
				List.of(row(ActionAreaLayout.RowKind.AUXILIARY, 1), row(ActionAreaLayout.RowKind.FOOTER, 2)));
		ActionAreaLayout.Placement auxiliary = rows.placements().get(0);
		ActionAreaLayout.Placement footer = rows.placements().get(2);
		assertEquals(ActionAreaLayout.LONE_BUTTON, auxiliary.width());
		assertEquals(65, auxiliary.x());
		assertEquals(320, footer.x() + footer.width());
		assertEquals(auxiliary.y() + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP, rows.placements().get(1).y());
	}

	@Test
	void emptyRowIsSkippedAndKeepsTopAndBottom() {
		ActionAreaLayout.Layout layout = ActionAreaLayout.fromTop(10, 5, 310, ActionAreaLayout.GAP, List.of(new ActionAreaLayout.Row(ActionAreaLayout.RowKind.FOOTER, List.of())));
		assertEquals(List.of(), layout.placements());
		assertEquals(5, layout.top());
		assertEquals(5, layout.bottom());
	}

	private static ActionAreaLayout.Row row(ActionAreaLayout.RowKind kind, int count) {
		List<ActionAreaLayout.Action> actions = new ArrayList<>(count);
		for (int i = 0; i < count; i++) actions.add(new ActionAreaLayout.Action("a" + i, ActionAreaLayout.Role.SECONDARY));
		return new ActionAreaLayout.Row(kind, actions);
	}

	@Test
	void screenshotSettlerNeedsTwoCleanFramesAndReportsAGoneTargetAfterTwoForeignOnes() {
		Object target = new Object();
		Object other = new Object();
		ScreenshotSettler settler = new ScreenshotSettler(target);
		assertEquals(ScreenshotSettler.Observation.WAIT, settler.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(ScreenshotSettler.Observation.SETTLED, settler.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(ScreenshotSettler.Observation.SETTLED, settler.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler overlay = new ScreenshotSettler(target);
		overlay.observe(new ScreenshotSettler.Frame(target, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, overlay.observe(new ScreenshotSettler.Frame(target, true)));
		assertEquals(ScreenshotSettler.Observation.WAIT, overlay.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(ScreenshotSettler.Observation.SETTLED, overlay.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler changed = new ScreenshotSettler(target);
		changed.observe(new ScreenshotSettler.Frame(target, false));
		changed.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, changed.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(ScreenshotSettler.Observation.SETTLED, changed.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler gone = new ScreenshotSettler(target);
		gone.observe(new ScreenshotSettler.Frame(target, false));
		gone.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(ScreenshotSettler.Observation.TARGET_GONE, gone.observe(new ScreenshotSettler.Frame(other, false)));
		ScreenshotSettler returning = new ScreenshotSettler(target);
		returning.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, returning.observe(new ScreenshotSettler.Frame(target, false)));
	}

	@Test
	void normalizesDnsIpv4AndDefaultOriginPortsWithoutResolution() {
		var origin = AddressHelpers.parseOrigin("  B\u00DCCHER.Example.  ");
		assertTrue(origin.isUnresolved());
		assertEquals("xn--bcher-kva.example", origin.getHostString());
		assertEquals(25565, origin.getPort());
		assertEquals("xn--bcher-kva.example:25565", AddressHelpers.formatAddress(origin));
		var ipv4 = AddressHelpers.parseOrigin("192.0.2.10:24444");
		assertTrue(ipv4.isUnresolved());
		assertEquals("192.0.2.10", ipv4.getHostString());
		assertEquals(24444, ipv4.getPort());
		assertEquals("127.0.0", AddressHelpers.format("127.0.0", 25565).getHostString());
		assertEquals("0.0", AddressHelpers.format("0.0", 25565).getHostString());
	}

	@Test
	void canonicalizesAndBracketsIpv6WhileEndpointsRequireAValidPort() {
		var defaultPort = AddressHelpers.parseOrigin("2001:0DB8:0:0:0:0:0:1");
		var explicitPort = AddressHelpers.parseEndpoint("[2001:0DB8:0:0:0:0:0:1]:24444");
		assertEquals("[2001:db8::1]:25565", AddressHelpers.formatAddress(defaultPort));
		assertEquals("[2001:db8::1]:24444", AddressHelpers.formatAddress(explicitPort));
		assertTrue(defaultPort.isUnresolved());
		assertTrue(explicitPort.isUnresolved());
		for (String invalid : List.of("downloads.example.com", "downloads.example.com:0", "downloads.example.com:65536", "2001:db8::1"))
			assertThrows(IllegalArgumentException.class, () -> AddressHelpers.parseEndpoint(invalid), invalid);
		assertEquals("downloads.example.com:24444", AddressHelpers.formatAddress(AddressHelpers.parseEndpoint("Downloads.Example.com:24444")));
	}

	@Test
	void endpointHostKeepsTheReachedLiteralOrConnectedHostname() throws Exception {
		var loopback4 = AddressHelpers.format("127.0.0.1", 25570);
		assertEquals("127.0.0.1", AddressHelpers.endpointHost(new InetSocketAddress(InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1}), 25570), loopback4));
		assertEquals("127.0.0.1", AddressHelpers.endpointHost(new InetSocketAddress(InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1}), 25570),
				AddressHelpers.format("localhost", 25570)));
		byte[] loopback6 = new byte[16];
		loopback6[15] = 1;
		var connected6 = new InetSocketAddress(InetAddress.getByAddress("localhost6.example", loopback6), 25570);
		assertEquals("::1", AddressHelpers.format(AddressHelpers.endpointHost(connected6, AddressHelpers.format("::1", 25570)), 25570).getHostString());
		var edge = InetAddress.getByAddress("edge.example.com", new byte[]{(byte) 203, 0, 113, 8});
		assertEquals("edge.example.com", AddressHelpers.endpointHost(new InetSocketAddress(edge, 25565), AddressHelpers.format("play.example.com", 25565)));
		var custom = AddressHelpers.format("random.e4mc.link", 25565);
		assertEquals("random.e4mc.link", AddressHelpers.endpointHost(custom, custom));
	}

	@Test
	void loopbackAndLiteralFormattingUseAddressBytes() throws Exception {
		assertTrue(AddressHelpers.isLoopbackLiteral("127.0.0.1"));
		assertTrue(AddressHelpers.isLoopbackLiteral("::1"));
		assertFalse(AddressHelpers.isLoopbackLiteral("203.0.113.8"));
		assertFalse(AddressHelpers.isLoopbackLiteral("localhost"));
		var named = InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1});
		assertEquals("127.0.0.1:25565", AddressHelpers.formatAddressLiteral(new InetSocketAddress(named, 25565)));
		byte[] loopback6 = new byte[16];
		loopback6[15] = 1;
		var named6 = InetAddress.getByAddress("localhost6.example", loopback6);
		assertEquals("[0:0:0:0:0:0:0:1]:25565", AddressHelpers.formatAddressLiteral(new InetSocketAddress(named6, 25565)));
	}

	@Test
	void fanOutMapsInInputOrderOnAtMostTheGivenThreads() throws Exception {
		List<Integer> inputs = IntStream.range(0, 64).boxed().toList();
		Set<String> threads = ConcurrentHashMap.newKeySet();
		List<Integer> doubled = BoundedFanOut.map("FanOutTest", 3, inputs, value -> {
			threads.add(Thread.currentThread().getName());
			return value * 2;
		});
		assertEquals(inputs.stream().map(value -> value * 2).toList(), doubled);
		assertTrue(threads.size() <= 3, threads.toString());
		assertTrue(threads.stream().allMatch(name -> name.startsWith("FanOutTest-")), threads.toString());
		String caller = Thread.currentThread().getName();
		assertEquals(List.of(caller, caller, caller), BoundedFanOut.map("FanOutTest", 1, List.of(1, 2, 3), value -> Thread.currentThread().getName()));
	}

	@Test
	void firstFailureInInputOrderIsRethrownAfterStartedTasksFinish() throws Exception {
		IOException early = new IOException("early");
		IOException late = new IOException("late");
		CountDownLatch earlyStarted = new CountDownLatch(1);
		CountDownLatch lateThrown = new CountDownLatch(1);
		AtomicInteger finished = new AtomicInteger();
		IOException thrown = assertThrows(IOException.class, () -> BoundedFanOut.map("FanOutTest", 2, List.of(0, 1), value -> {
			if (value == 1) {
				assertTrue(earlyStarted.await(10, TimeUnit.SECONDS));
				lateThrown.countDown();
				throw late;
			}
			earlyStarted.countDown();
			assertTrue(lateThrown.await(10, TimeUnit.SECONDS));
			finished.incrementAndGet();
			throw early;
		}));
		assertSame(early, thrown);
		assertEquals(1, finished.get(), "the started task ran to its end before the failure surfaced");
	}

	@Test
	void tasksNotYetStartedAreSkippedAndInterruptDrainsStartedTasks() throws Exception {
		AtomicInteger started = new AtomicInteger();
		assertThrows(IllegalStateException.class, () -> BoundedFanOut.map("FanOutTest", 2, IntStream.range(0, 1_000).boxed().toList(), value -> {
			started.incrementAndGet();
			throw new IllegalStateException("broken");
		}));
		assertTrue(started.get() < 1_000, "started " + started.get());
		CountDownLatch entered = new CountDownLatch(2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch callerDone = new CountDownLatch(1);
		AtomicInteger queuedRan = new AtomicInteger();
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		AtomicBoolean callerInterrupted = new AtomicBoolean();
		AtomicBoolean startedTaskInterrupted = new AtomicBoolean();
		Thread caller = new Thread(() -> {
			try {
				BoundedFanOut.map("FanOutTest", 2, IntStream.range(0, 64).boxed().toList(), value -> {
					if (value < 2) {
						entered.countDown();
						assertTrue(release.await(10, TimeUnit.SECONDS));
						if (Thread.currentThread().isInterrupted()) startedTaskInterrupted.set(true);
						return value;
					}
					queuedRan.incrementAndGet();
					return value;
				});
			} catch (Throwable failure) {
				thrown.set(failure);
				callerInterrupted.set(Thread.currentThread().isInterrupted());
			} finally {
				callerDone.countDown();
			}
		}, "FanOutCaller");
		caller.start();
		assertTrue(entered.await(10, TimeUnit.SECONDS), "both workers entered their tasks");
		caller.interrupt();
		assertFalse(callerDone.await(1, TimeUnit.SECONDS), "the caller returned while its started tasks were still running");
		release.countDown();
		assertTrue(callerDone.await(10, TimeUnit.SECONDS), "the caller returned only after the started tasks finished");
		caller.join(TimeUnit.SECONDS.toMillis(10));
		assertInstanceOf(InterruptedIOException.class, thrown.get());
		assertTrue(callerInterrupted.get(), "the caller's interrupt flag is restored");
		assertFalse(startedTaskInterrupted.get(), "a started task was interrupted");
		assertEquals(0, queuedRan.get(), "a task that never started ran");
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

	private static long compare(String left, String right) {
		return SemanticVersion.parseOrNull(left).compareTo(SemanticVersion.parseOrNull(right));
	}

	private static void assertOrder(String lesser, String middle, String greater) {
		assertTrue(compare(lesser, middle) < 0, lesser + " < " + middle);
		assertTrue(compare(middle, greater) < 0, middle + " < " + greater);
	}

	private static final class ForceChannel extends FileChannel {

		private final IOException error;

		private final AtomicInteger calls;
		private boolean metadata;
		ForceChannel(IOException error, AtomicInteger calls) {
			this.error = error;
			this.calls = calls;
		}

		@Override
		public void force(boolean metadata) throws IOException {
			this.metadata = metadata;
			calls.incrementAndGet();
			if (error instanceof ClosedByInterruptException) Thread.currentThread().interrupt();
			if (error != null) throw error;
		}

		@Override
		protected void implCloseChannel() {}

		@Override
		public int read(ByteBuffer buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long read(ByteBuffer[] buffers, int offset, int length) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int write(ByteBuffer buffer) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long write(ByteBuffer[] buffers, int offset, int length) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long position() {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileChannel position(long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long size() {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileChannel truncate(long size) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long transferTo(long position, long count, WritableByteChannel target) {
			throw new UnsupportedOperationException();
		}

		@Override
		public long transferFrom(ReadableByteChannel source, long position, long count) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int read(ByteBuffer buffer, long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public int write(ByteBuffer buffer, long position) {
			throw new UnsupportedOperationException();
		}

		@Override
		public MappedByteBuffer map(MapMode mode, long position, long size) {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileLock lock(long position, long size, boolean shared) {
			throw new UnsupportedOperationException();
		}

		@Override
		public FileLock tryLock(long position, long size, boolean shared) {
			throw new UnsupportedOperationException();
		}
	}
}
