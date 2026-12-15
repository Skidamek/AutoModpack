package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.winprobe.WinKernel;
import pl.skidam.automodpack_core.winprobe.WinProbeFailed;

/** The package-private stat seams and Windows reparse-tag rules behind {@link FileCache}. */

class CacheInternalsTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void fusedStatSnapshotAgreesWithSplitReadsAndSeesSymlinks() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() != PlatformUtils.OperatingSystem.WINDOWS,
				"the fused unix stat is not the Windows path");
		Path file = Files.writeString(temporaryDirectory.resolve("fused.bin"), "fused-stat", StandardCharsets.UTF_8);
		FileCache.StatSnapshot fused = FileCache.statSnapshot(file);
		FileCache.StatSnapshot split = FileCache.splitSnapshot(file);
		assertEquals(
				split.fingerprint(), fused.fingerprint(),
				"the named-attribute fusion must read the same fingerprint as the split reads");
		assertEquals(split.isTrackedRegularFile(), fused.isTrackedRegularFile());
		assertNotNull(fused.fileKey());
		assertNotEquals(Long.MIN_VALUE, fused.changeTimeNanos());
		Path link = temporaryDirectory.resolve("fused-link.bin");
		Files.createSymbolicLink(link, file.getFileName());
		FileCache.StatSnapshot fusedLink = FileCache.statSnapshot(link);
		assertEquals(FileCache.splitSnapshot(link).fingerprint(), fusedLink.fingerprint());
		assertTrue(fusedLink.symbolicLink());
		assertFalse(fusedLink.isTrackedRegularFile());
	}

	@Test
	void windowsNativeStatIsAbsentOrComplete() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("native.bin"), "native-stat", StandardCharsets.UTF_8);
		FileCache.StatSnapshot fused = FileCache.statSnapshot(file);
		assertNotNull(fused);
		assertTrue(fused.isTrackedRegularFile());
		assertEquals(Files.size(file), fused.size());
		assertEquals(Files.getLastModifiedTime(file).toMillis(), fused.lastModifiedTime().toMillis());
		WindowsFileStat.Snapshot snapshot = WindowsFileStat.read(file);
		if (PlatformUtils.operatingSystem() != PlatformUtils.OperatingSystem.WINDOWS) {
			assertNull(snapshot);
			return;
		}
		if (!PlatformUtils.isX8664()) return;
		assertNotNull(snapshot, WindowsFileStat.loadError());
		assertNotEquals(Long.MIN_VALUE, snapshot.changeTimeNanos());
		assertTrue(snapshot.fileKey().contains(":"));
	}

	@Test
	void detectsSameSizeRestoredMtimeOnWindows() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"NTFS change time is the Windows tripwire");
		Path file = Files.writeString(temporaryDirectory.resolve("file.bin"), "first", StandardCharsets.UTF_8);
		WindowsFileStat.Snapshot before = WindowsFileStat.read(file);
		assumeTrue(before != null, "Windows NTFS stat native is unavailable");
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		before = WindowsFileStat.read(file);
		assumeTrue(before != null, "Windows NTFS stat native is unavailable");
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, originalLastModifiedTime);
			WindowsFileStat.Snapshot after = WindowsFileStat.read(file);
			assumeTrue(
					after != null && after.changeTimeNanos() != before.changeTimeNanos(),
					"The filesystem did not advance NTFS change time");
			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
	}

	@Test
	void worktreeRacyRulesFollowGitAndTheEditableCtimePolicy() {
		long validatedAt = 1_700_000_000L * 1_000_000_000L;
		long futureModified = validatedAt + 2 * 1_000_000_000L;
		FileCache.FileFingerprint racy = new FileCache.FileFingerprint(futureModified, 1L, 2L, 4L, "key");
		FileCache.CachedFile record = new FileCache.CachedFile(
				"path", "hash", futureModified, 1L, 2L, 4L, "key", validatedAt, null);
		assertTrue(FileCache.statsMatch(record, racy));
		assertFalse(FileCache.isCacheValid(record, racy));
		long oldModified = validatedAt - 10_000_000_000L;
		FileCache.FileFingerprint sameTick = new FileCache.FileFingerprint(oldModified, 1L, validatedAt, 4L, "key");
		FileCache.CachedFile editable = new FileCache.CachedFile(
				"path", "hash", oldModified, 1L, validatedAt, 4L, "key", validatedAt, null);
		assertTrue(FileCache.statsMatch(editable, sameTick));
		assertFalse(
				FileCache.isCacheValid(editable, sameTick, true),
				"a same-tick rewrite that keeps mtime must be answered by ctime");
		assertTrue(FileCache.isCacheValid(editable, sameTick), "ordinary worktree identity stays Git's mtime rule");
		FileCache.FileFingerprint older = new FileCache.FileFingerprint(validatedAt - 1, 1L, Long.MIN_VALUE, 4L, "key");
		FileCache.CachedFile olderRecord = new FileCache.CachedFile(
				"path", "hash", validatedAt - 1, 1L, Long.MIN_VALUE, 4L, "key", validatedAt, null);
		assertTrue(FileCache.isCacheValid(olderRecord, older));
		FileCache.FileFingerprint immutableRacy = new FileCache.FileFingerprint(
				validatedAt, 1L, Long.MIN_VALUE, 4L, "key");
		FileCache.CachedFile immutable = new FileCache.CachedFile(
				"path", "hash", validatedAt, 1L, Long.MIN_VALUE, 4L, "key", validatedAt, null);
		assertTrue(FileCache.statsMatch(immutable, immutableRacy));
		assertFalse(FileCache.isCacheValid(immutable, immutableRacy));
	}

	@Test
	void benignReparseTagsAreCompressionOrPlaceholderMetadata() {
		for (long tag : List.of(0x80000013L, 0x80000017L, 0x9000001AL, 0x9000101AL, 0x9000F01AL)) {
			assertTrue(WindowsFileStat.isBenignReparseTag(tag), Long.toHexString(tag));
		}
		for (long tag : List.of(0xA000000CL, 0xA0000003L, 0x80000000L)) {
			assertFalse(WindowsFileStat.isBenignReparseTag(tag), Long.toHexString(tag));
		}
	}

	@Test
	void compactedFileIsRegularAndNotAJunction() throws Exception {
		try (WinKernel kernel = WinKernel.boot()) {
			Path file = temporaryDirectory.resolve("compacted.bin");
			Process create = new ProcessBuilder("fsutil", "file", "createnew", file.toString(), "2097152")
					.redirectErrorStream(true)
					.start();
			assertEquals(0, create.waitFor(), "fsutil file createnew");
			Process compact = new ProcessBuilder("compact", "/c", "/f", file.toString()).redirectErrorStream(true)
					.start();
			byte[] output = compact.getInputStream().readAllBytes();
			assertEquals(
					0, compact.waitFor(),
					"compact.exe could not compress this file: " + new String(output, StandardCharsets.UTF_8));
			FileCache.StatSnapshot snapshot = WindowsFileStat.statSnapshot(file);
			assertNotNull(snapshot, "the Windows native stat is unavailable: " + WindowsFileStat.loadError());
			assertTrue(snapshot.regularFile(), "a WOF-compressed file is still a regular file");
			assertFalse(snapshot.junction(), "WOF compression is not a junction");
			assertFalse(snapshot.symbolicLink(), "WOF compression is not a symbolic link");
			assertNotNull(kernel.root());
		} catch (WinProbeFailed failed) {
			assertTrue(
					failed.getMessage().startsWith("not Windows")
							|| failed.getMessage().startsWith("unsupported architecture"),
					failed.getMessage());
		}
	}

	@Test
	void detectsContentChangesBelowMillisecondTimestampPrecision() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("file.bin"), "one", StandardCharsets.UTF_8);
		FileTime firstTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L, 123_000_000L));
		FileTime secondTime = FileTime.from(firstTime.toInstant().plusNanos(999_999L));
		Files.setLastModifiedTime(file, firstTime);
		FileTime storedFirstTime = Files.getLastModifiedTime(file);
		Files.setLastModifiedTime(file, secondTime);
		FileTime storedSecondTime = Files.getLastModifiedTime(file);
		assumeTrue(
				!storedFirstTime.equals(storedSecondTime), "The filesystem does not expose sub-millisecond timestamps");
		Files.setLastModifiedTime(file, firstTime);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, secondTime);
			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
	}

	@Test
	void persistsMetadataAcrossFreshInstanceAndNeverWritesOverANewerFormat() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("file.bin"), "persisted", StandardCharsets.UTF_8);
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		String expectedHash;
		try (FileCache cache = new FileCache(cacheDirectory)) {
			expectedHash = cache.getOrComputeHash(file);
		}
		try (FileCache cache = new FileCache(cacheDirectory)) {
			assertEquals(expectedHash, cache.getOrComputeHash(file));
		}
		Path newerCache = temporaryDirectory.resolve("file-cache.bin");
		byte[] newer = ByteBuffer.allocate(24)
				.putInt(0x414D5043)
				.putInt(Integer.MAX_VALUE)
				.putInt(0)
				.putInt(7)
				.putLong(42)
				.array();
		Files.write(newerCache, newer);
		try (FileCache cache = new FileCache(newerCache)) {
			assertEquals(HashUtils.sha1("persisted".getBytes(StandardCharsets.UTF_8)), cache.getOrComputeHash(file));
		}
		assertArrayEquals(newer, Files.readAllBytes(newerCache));
	}

	@Test
	void anUnstableWorktreeFileFailsInsteadOfHashingToNull() throws Exception {
		Path file = Files.createDirectory(temporaryDirectory.resolve("unstable.bin"));
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("unstable-file-cache"))) {
			assertThrows(IOException.class, () -> cache.getOrComputeHash(file));
			assertNull(cache.getHashOrNull(file));
		}
	}

	@Test
	void batchRecordsSurviveAFreshDirectoryAndUseSuppliedFingerprints() throws Exception {
		Path first = Files.writeString(temporaryDirectory.resolve("batch-first.bin"), "first", StandardCharsets.UTF_8);
		Path second = Files
				.writeString(temporaryDirectory.resolve("batch-second.bin"), "second", StandardCharsets.UTF_8);
		FileTime settled = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(first, settled);
		Files.setLastModifiedTime(second, settled);
		String firstHash = HashUtils.getHash(first);
		String secondHash = HashUtils.getHash(second);
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		try (FileCache cache = new FileCache(cacheFile)) {
			cache.overwriteCacheBatch(Map.of(first, firstHash, second, secondHash));
		}
		Path freshFile = temporaryDirectory.resolve("fresh-file-cache.bin");
		Files.copy(cacheFile, freshFile);
		try (FileCache cache = new FileCache(freshFile)) {
			assertTrue(cache.matchesImmutable(first, Files.size(first), firstHash));
			assertTrue(cache.matchesImmutable(second, Files.size(second), secondHash));
		}
		Path published = Files
				.writeString(temporaryDirectory.resolve("published.bin"), "linked-bytes", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(published);
		FileCache.FileFingerprint supplied = new FileCache.FileFingerprint(
				1_700_000_123L, 1_700_000_456L, 1_700_000_789L, 12_345L, "supplied-inode");
		Path suppliedCache = temporaryDirectory.resolve("supplied-cache.bin");
		try (FileCache cache = new FileCache(suppliedCache)) {
			cache.overwriteCacheBatch(Map.of(published, hash), Map.of(published, supplied), Set.of(published));
			FileCache.CachedFile record = cache.readRecord(published.toAbsolutePath().normalize().toString());
			assertNotNull(record);
			assertEquals(hash, record.contentHash());
			assertEquals(supplied.lastModifiedNanos(), record.lastModifiedNanos());
			assertEquals(supplied.creationTimeNanos(), record.creationTimeNanos());
			assertEquals(supplied.changeTimeNanos(), record.changeTimeNanos());
			assertEquals(supplied.size(), record.size());
			assertEquals(supplied.fileKey(), record.fileKey());
		}
	}

	@Test
	void publishMurmurIgnoresARecordThatNamesDifferentBytes() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("murmur-race.bin"), "first", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("murmur-race-cache"))) {
			String first = cache.getOrComputeHash(file);
			cache.publishMurmur(file, first, 5L, "111");
			Files.writeString(file, "second", StandardCharsets.UTF_8);
			String second = cache.getOrComputeHash(file);
			assertNotEquals(first, second);
			cache.publishMurmur(file, first, 6L, "222");
			String key = file.toAbsolutePath().normalize().toString();
			FileCache.CachedFile record = cache.readRecord(key);
			assertEquals(second, record.contentHash());
			assertNull(record.murmur(), "a stale publish must not attach its murmur or length to other bytes");
			cache.publishMurmur(file, second, 6L, "333");
			record = cache.readRecord(key);
			assertEquals("333", record.murmur());
			assertEquals(6L, record.nonWhitespaceLength());
		}
	}

	@Test
	void batchSkipsThePreviousRecordOnlyWhenThePathHeldNothing() throws Exception {
		Path file = Files
				.writeString(temporaryDirectory.resolve("previous.bin"), "preserved-murmur", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(file);
		FileCache.FileFingerprint fingerprint = FileCache.statSnapshot(file).fingerprint();
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			cache.overwriteCache(file, hash);
			cache.publishMurmur(file, hash, -1L, "987654321");
			String key = file.toAbsolutePath().normalize().toString();
			cache.overwriteCacheBatch(Map.of(file, hash), Map.of(file, fingerprint), Set.of(file));
			assertNull(cache.readRecord(key).murmur(), "a path that held nothing has no earlier record to carry");
			cache.publishMurmur(file, hash, -1L, "987654321");
			cache.overwriteCacheBatch(Map.of(file, hash), Map.of(file, fingerprint), Set.of());
			assertEquals("987654321", cache.readRecord(key).murmur(), "a path that may have a record keeps its murmur");
		}
	}

	@Test
	void immutableHashAnswersACtimeOnlyDisturbanceWithoutRehashing() throws Exception {
		Path file = Files
				.writeString(temporaryDirectory.resolve("immutable.bin"), "immutable-bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		String realHash = HashUtils.getHash(file);
		FileCache.FileFingerprint real = FileCache.statSnapshot(file).fingerprint();
		FileCache.FileFingerprint changedCtime = new FileCache.FileFingerprint(
				real.lastModifiedNanos(), real.creationTimeNanos(), real.changeTimeNanos() + 1, real.size(),
				real.fileKey());
		String sentinel = "0123456789abcdef0123456789abcdef01234567";
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			cache.overwriteCacheBatch(Map.of(file, sentinel), Map.of(file, changedCtime), Set.of(file));
			assertEquals(
					sentinel, cache.getOrComputeHashImmutable(file), "size, mtime and file key still name the record");
			assertEquals(
					realHash, cache.getOrComputeHash(file), "worktree identity treats the ctime change as disturbed");
		}
	}

	@Test
	void detectsSameSizeRestoredMtimeAndHardlinkMutationOnUnix() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() != PlatformUtils.OperatingSystem.WINDOWS, "unix ctime is the tripwire");
		Path file = Files.writeString(temporaryDirectory.resolve("file.bin"), "first", StandardCharsets.UTF_8);
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		Object originalChangeTime;
		try {
			originalChangeTime = Files.getAttribute(file, "unix:ctime");
		} catch (UnsupportedOperationException e) {
			assumeTrue(false, "The filesystem does not expose Unix change time");
			return;
		}
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, originalLastModifiedTime);
			assumeTrue(
					!originalChangeTime.equals(Files.getAttribute(file, "unix:ctime")),
					"The filesystem did not advance change time");
			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
		Path object = Files.writeString(temporaryDirectory.resolve("object"), "first", StandardCharsets.UTF_8);
		Path projection = temporaryDirectory.resolve("projection");
		try {
			Files.createLink(projection, object);
		} catch (UnsupportedOperationException e) {
			assumeTrue(false, "The filesystem does not support hardlinks");
			return;
		}
		FileTime objectLastModifiedTime = Files.getLastModifiedTime(object);
		Object objectChangeTime = Files.getAttribute(object, "unix:ctime");
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("hardlink-cache"))) {
			String originalHash = cache.getOrComputeHash(object);
			Files.writeString(projection, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(projection, objectLastModifiedTime);
			assumeTrue(
					!objectChangeTime.equals(Files.getAttribute(object, "unix:ctime")),
					"The filesystem did not advance change time");
			assertNotEquals(originalHash, cache.getOrComputeHash(object));
		}
	}

	@Test
	void trustedHashReusesANonRacyPersistedRecordAndMurmurIsComputedOnce() throws Exception {
		Path file = Files.writeString(temporaryDirectory.resolve("file.bin"), "first", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		String expectedHash;
		try (FileCache cache = new FileCache(cacheFile)) {
			expectedHash = cache.getOrComputeHash(file);
		}
		FileTime sentinel = FileTime.from(Instant.ofEpochSecond(1_600_000_000L));
		Files.setLastModifiedTime(cacheFile, sentinel);
		try (FileCache cache = new FileCache(cacheFile)) {
			assertEquals(expectedHash, cache.getOrComputeHash(file));
		}
		assertEquals(sentinel, Files.getLastModifiedTime(cacheFile));
		Path pack = Files.writeString(temporaryDirectory.resolve("pack.zip"), "resource pack", StandardCharsets.UTF_8);
		Path cacheDirectory = temporaryDirectory.resolve("murmur-cache");
		String murmur;
		try (FileCache cache = new FileCache(cacheDirectory)) {
			cache.getOrComputeHash(pack);
			murmur = cache.getOrComputeMurmur(pack);
			assertEquals(murmur, cache.getOrComputeMurmur(pack));
		}
		try (FileCache cache = new FileCache(cacheDirectory)) {
			assertEquals(murmur, cache.getOrComputeMurmur(pack));
		}
	}

	@Test
	void namedObjectTripwireTrustsSizeAndPublishesTheObservedHashWhenFalse() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		String sha1;
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
			Files.writeString(object, "other-bytes", StandardCharsets.UTF_8);
			assertFalse(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		Path observedFile = Files
				.writeString(temporaryDirectory.resolve("observed.bin"), "named-bytes", StandardCharsets.UTF_8);
		Path cacheFile = temporaryDirectory.resolve("observed-cache.bin");
		String expectedSha1;
		try (FileCache cache = new FileCache(cacheFile)) {
			expectedSha1 = cache.getOrComputeHash(observedFile);
		}
		Files.writeString(observedFile, "other-bytes", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(cacheFile)) {
			assertFalse(cache.matchesImmutable(observedFile, Files.size(observedFile), expectedSha1));
			assertNotNull(
					cache.readRecord(observedFile.toAbsolutePath().normalize().toString()),
					"the false answer was paid for with a full read and seeds the tripwire");
			String observedSha1 = cache.getOrComputeHash(observedFile);
			assertFalse(cache.matchesImmutable(observedFile, Files.size(observedFile), expectedSha1));
			assertTrue(cache.matchesImmutable(observedFile, Files.size(observedFile), observedSha1));
			Files.writeString(observedFile, "named-bytes", StandardCharsets.UTF_8);
			assertTrue(cache.matchesImmutable(observedFile, Files.size(observedFile), expectedSha1));
		}
	}

	@Test
	void aRacyRecordIsRehashedAndAReproofPersistsTheSettledStamp() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		FileTime racy = FileTime.from(Instant.now().plusSeconds(3600));
		Files.setLastModifiedTime(object, racy);
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache"))) {
			String sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
			Files.writeString(object, "other-bytes", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(object, racy);
			assertFalse(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		Files.setLastModifiedTime(object, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		String pathKey = object.toAbsolutePath().normalize().toString();
		Path cacheFile = temporaryDirectory.resolve("reproof-cache.bin");
		String sha1;
		try (FileCache cache = new FileCache(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
			FileCache.CachedFile existing = cache.readRecord(pathKey);
			cache.writeRecord(
					pathKey,
					new FileCache.CachedFile(
							existing.path(), existing.contentHash(), existing.lastModifiedNanos(),
							existing.creationTimeNanos(), existing.changeTimeNanos(), existing.size(),
							existing.fileKey(), existing.lastModifiedNanos(), existing.murmur()));
		}
		Path restartedFile = temporaryDirectory.resolve("restarted-file-cache.bin");
		Files.copy(cacheFile, restartedFile);
		try (FileCache cache = new FileCache(restartedFile)) {
			assertTrue(isRacyRecord(cache.readRecord(pathKey)));
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		Path secondRestartFile = temporaryDirectory.resolve("restarted-file-cache-2.bin");
		Files.copy(restartedFile, secondRestartFile);
		try (FileCache cache = new FileCache(secondRestartFile)) {
			assertFalse(
					isRacyRecord(cache.readRecord(pathKey)),
					"the settled re-proof must reach disk, or every restart rehashes the object again");
		}
	}

	@Test
	void clockReadingsRewriteOnePersistentFileAndFallBackConservatively() throws Exception {
		Path cacheDir = temporaryDirectory.resolve("data");
		Path cacheFile = cacheDir.resolve("file-cache.bin");
		try (FileCache cache = new FileCache(cacheFile)) {
			for (int i = 0; i < 5; i++) {
				Path file = temporaryDirectory.resolve("file-" + i + ".bin");
				Files.writeString(file, "bytes-" + i, StandardCharsets.UTF_8);
				Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(3600)));
				assertNotNull(cache.getOrComputeHash(file));
			}
		}
		assertTrue(Files.isRegularFile(cacheFile));
		assertTrue(Files.isRegularFile(cacheDir.resolve(FileCache.CLOCK_FILE)));
		try (var entries = Files.list(cacheDir)) {
			assertTrue(
					entries.allMatch(
							entry -> Set.of(FileCache.CLOCK_FILE, "file-cache.bin", "file-cache.bin.lock")
									.contains(entry.getFileName().toString())));
		}
		Path unwritableDir = temporaryDirectory.resolve("unwritable-clock-data");
		Files.createDirectories(unwritableDir.resolve(FileCache.CLOCK_FILE));
		Path file = Files.writeString(temporaryDirectory.resolve("clock-file.bin"), "bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		try (FileCache cache = new FileCache(unwritableDir.resolve("file-cache.bin"))) {
			String sha1 = cache.getOrComputeHash(file);
			assertNotNull(sha1);
			assertTrue(cache.matchesImmutable(file, Files.size(file), sha1));
			assertFalse(isRacyRecord(cache.readRecord(file.toAbsolutePath().normalize().toString())));
		}
		Path stickyDir = temporaryDirectory.resolve("sticky-clock-data");
		Path stickyFile = stickyDir.resolve("file-cache.bin");
		try (FileCache cache = new FileCache(stickyFile)) {
			Path first = Files.writeString(temporaryDirectory.resolve("first.bin"), "first", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(first, FileTime.from(Instant.now().plusSeconds(3600)));
			cache.getOrComputeHash(first);
			long reading = cache.readRecord(first.toAbsolutePath().normalize().toString()).validatedAtNanos();
			Files.delete(stickyDir.resolve(FileCache.CLOCK_FILE));
			Files.createDirectories(stickyDir.resolve(FileCache.CLOCK_FILE));
			Path second = Files.writeString(temporaryDirectory.resolve("second.bin"), "second", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(second, FileTime.from(Instant.now().plusSeconds(3600)));
			cache.getOrComputeHash(second);
			assertEquals(
					reading, cache.readRecord(second.toAbsolutePath().normalize().toString()).validatedAtNanos(),
					"an earlier records-clock reading is the conservative stamp");
		}
	}

	@Test
	void aReproofThatIsStillRacyKeepsThePersistedRecord() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(object, FileTime.from(Instant.now().plusSeconds(3600)));
		Path cacheFile = temporaryDirectory.resolve("racy-file-cache.bin");
		String sha1;
		try (FileCache cache = new FileCache(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
		}
		Object key = Files.readAttributes(cacheFile, BasicFileAttributes.class).fileKey();
		assumeTrue(key != null, "The filesystem does not expose file keys");
		try (FileCache cache = new FileCache(cacheFile)) {
			for (int i = 0; i < 3; i++) assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		assertEquals(
				key, Files.readAttributes(cacheFile, BasicFileAttributes.class).fileKey(),
				"a re-proof that cannot settle must not rewrite the cache file on every ask");
	}

	@Test
	void changeTimeBumpsFromOwnHardlinksAreTrustedWithoutRehashing() throws Exception {
		Path object = Files
				.writeString(temporaryDirectory.resolve("object.bin"), "named-bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(object, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		Path cacheFile = temporaryDirectory.resolve("hardlink-file-cache.bin");
		String sha1;
		try (FileCache cache = new FileCache(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		FileTime recordStamp = Files.getLastModifiedTime(cacheFile);
		Files.createLink(temporaryDirectory.resolve("alias.bin"), object);
		try (FileCache cache = new FileCache(cacheFile)) {
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		assertEquals(
				recordStamp, Files.getLastModifiedTime(cacheFile), "a ctime-only bump is trusted without a rehash");
	}

	private static boolean isRacyRecord(FileCache.CachedFile record) {
		assertNotNull(record);
		return record.lastModifiedNanos() >= record.validatedAtNanos();
	}

	@Test
	void binaryRecordCacheNeverOverwritesANewerFormatAndFlushesPendingWrites() throws Exception {
		Path seeded = temporaryDirectory.resolve("seeded.bin");
		writeCache(seeded, Map.of("alpha", "alpha", "beta", "beta"));
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		Files.copy(seeded, cacheFile);
		byte[] newer = newerFormatBytes();
		try (TestCache cache = TestCache.open(cacheFile, () -> write(cacheFile, newer))) {
			cache.writeRecord("gamma", "gamma");
		}
		assertArrayEquals(newer, Files.readAllBytes(cacheFile));
		Path pendingFile = temporaryDirectory.resolve("pending.bin");
		Files.write(pendingFile, newer);
		try (TestCache cache = TestCache.open(pendingFile)) {
			cache.writeRecord("alpha", "alpha");
			cache.flush();
			assertArrayEquals(newer, Files.readAllBytes(pendingFile));
			Files.delete(pendingFile);
			cache.flush();
			assertTrue(
					Files.exists(pendingFile), "the pending write must still be flushed once the newer file is gone");
		}
		Path restarted = temporaryDirectory.resolve("restarted.bin");
		Files.copy(pendingFile, restarted);
		try (TestCache cache = TestCache.open(restarted)) {
			assertEquals("alpha", cache.readRecord("alpha"));
		}
	}

	@Test
	void aFailedFlushKeepsPendingRemoves() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("failed-flush-cache.bin");
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("alpha", "alpha");
			cache.writeRecord("beta", "beta");
			cache.flush();
			cache.removeRecord("alpha");
			Files.delete(cacheFile);
			Files.createDirectory(cacheFile);
			cache.flush();
			assertTrue(Files.isDirectory(cacheFile), "a directory target must refuse the cache write");
			Files.delete(cacheFile);
			cache.flush();
		}
		assertTrue(
				Files.isRegularFile(cacheFile),
				"the restored pending remove must be flushed once the target is writable");
		Path restarted = temporaryDirectory.resolve("failed-flush-restarted.bin");
		Files.copy(cacheFile, restarted);
		try (TestCache cache = TestCache.open(restarted)) {
			assertNull(cache.readRecord("alpha"), "the pending remove must survive the failed flush");
			assertEquals("beta", cache.readRecord("beta"));
		}
	}

	@Test
	void binaryRecordCachePrunesUsedDaysAndKeepsThePendingDayWhenFlushMerges() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("cache.bin");
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("alpha", "alpha");
			assertTrue(usedDays(cache).containsKey("alpha"));
			cache.removeRecord("alpha");
			assertFalse(usedDays(cache).containsKey("alpha"));
		}
		Path initial = temporaryDirectory.resolve("initial.bin");
		writeCache(initial, Map.of("disk", "disk"));
		Path changed = temporaryDirectory.resolve("changed.bin");
		writeCache(changed, Map.of("disk2", "disk2"));
		Path mergedFile = temporaryDirectory.resolve("merged.bin");
		Files.copy(initial, mergedFile);
		try (TestCache cache = TestCache.open(mergedFile)) {
			cache.writeRecord("pending", "pending");
			Files.copy(changed, mergedFile, StandardCopyOption.REPLACE_EXISTING);
			cache.flush();
		}
		Path restarted = temporaryDirectory.resolve("merged-restarted.bin");
		Files.copy(mergedFile, restarted);
		try (TestCache cache = TestCache.open(restarted)) {
			assertTrue(
					usedDays(cache).getOrDefault("pending", 0) > 0, "the pending write must keep the day it was used");
		}
	}

	@Test
	void aSameDayReadDoesNotReplaceOrDirtyTheStoredDay() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("touch-cache.bin");
		try (TestCache cache = TestCache.open(cacheFile)) {
			cache.writeRecord("alpha", "alpha");
			cache.flush();
			assertFalse(touched(cache), "the flush must clear the touched flag");
			Integer recordedDay = usedDays(cache).get("alpha");
			assertNotNull(recordedDay);
			assertEquals("alpha", cache.readRecord("alpha"));
			// A day number is far outside Integer's small-value cache, so a redundant put would store a fresh instance.
			assertSame(recordedDay, usedDays(cache).get("alpha"), "a same-day read must not rewrite the stored day");
			assertFalse(touched(cache), "a same-day read must not mark the store for a rewrite");
			usedDays(cache).put("alpha", 0);
			assertEquals("alpha", cache.readRecord("alpha"));
			assertTrue(touched(cache), "a read on a new day must persist the new day");
		}
	}

	@Test
	void twoHandlesOnOneStoreComputeOnce() throws Exception {
		Path cacheFile = temporaryDirectory.resolve("two-handle-cache.bin");
		try (TestCache first = TestCache.open(cacheFile); TestCache second = TestCache.open(cacheFile)) {
			AtomicInteger computations = new AtomicInteger();
			CountDownLatch bothComputing = new CountDownLatch(2);
			Supplier<String> compute = () -> {
				computations.incrementAndGet();
				bothComputing.countDown();
				try {
					bothComputing.await(1, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
				return "shared-key";
			};
			ExecutorService threads = Executors.newFixedThreadPool(2);
			try {
				CountDownLatch start = new CountDownLatch(1);
				Future<String> one = threads.submit(() -> {
					start.await();
					return first.getOrCompute("shared-key", compute);
				});
				Future<String> two = threads.submit(() -> {
					start.await();
					return second.getOrCompute("shared-key", compute);
				});
				start.countDown();
				assertEquals("shared-key", one.get(10, TimeUnit.SECONDS));
				assertEquals("shared-key", two.get(10, TimeUnit.SECONDS));
			} finally {
				threads.shutdownNow();
			}
			assertEquals(1, computations.get(), "two handles on one store must compute a key once");
		}
	}

	@Test
	void walkRegularFilesPopulatesFullSnapshotsAndMatchesCachedImmutableEntries() throws Exception {
		Path root = Files.createDirectories(temporaryDirectory.resolve("tree"));
		Path nested = Files.createDirectories(root.resolve("mods"));
		Path a = Files.writeString(root.resolve("a.txt"), "hello", StandardCharsets.UTF_8);
		Path b = Files.writeString(nested.resolve("b.jar"), "world!", StandardCharsets.UTF_8);
		FileTime past = FileTime.fromMillis(System.currentTimeMillis() - 10_000L);
		Files.setLastModifiedTime(a, past);
		Files.setLastModifiedTime(b, past);
		Map<Path, FileCache.StatSnapshot> walked = new HashMap<>();
		FileCache.walkRegularFiles(root, (file, snapshot) -> walked.put(file.toAbsolutePath().normalize(), snapshot));
		assertEquals(2, walked.size());
		FileCache.StatSnapshot snapA = walked.get(a.toAbsolutePath().normalize());
		FileCache.StatSnapshot snapB = walked.get(b.toAbsolutePath().normalize());
		assertTrue(snapA != null && snapA.isTrackedRegularFile() && snapA.size() == 5);
		assertTrue(snapB != null && snapB.isTrackedRegularFile() && snapB.size() == 6);
		assertEquals(FileCache.statSnapshot(a).fileKey(), snapA.fileKey());
		assertEquals(FileCache.statSnapshot(b).fileKey(), snapB.fileKey());
		try (FileCache cache = new FileCache(temporaryDirectory.resolve("file-cache.bin"))) {
			String sha1A = cache.getOrComputeHash(a, snapA);
			assertTrue(cache.matchesImmutableCachedOnly(a, 5, sha1A, snapA));
			assertEquals(sha1A, cache.getImmutableHashCachedOnly(a, snapA));
			Files.writeString(a, "tampered", StandardCharsets.UTF_8);
			FileCache.StatSnapshot afterEdit = FileCache.statSnapshot(a);
			assertFalse(cache.matchesImmutableCachedOnly(a, 5, sha1A, afterEdit));
			assertNull(cache.getImmutableHashCachedOnly(a, afterEdit));
		}
	}

	private static void writeCache(Path cacheFile, Map<String, String> records) throws IOException {
		try (TestCache cache = TestCache.open(cacheFile)) {
			records.forEach(cache::writeRecord);
		}
	}

	private static void write(Path file, byte[] bytes) {
		try {
			Files.write(file, bytes);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static byte[] newerFormatBytes() {
		return ByteBuffer.allocate(24).putInt(0x414D5043).putInt(2).putInt(0).putInt(7).putLong(42).array();
	}

	@SuppressWarnings("unchecked")

	private static Map<String, Integer> usedDays(BinaryRecordCache<?> cache) throws ReflectiveOperationException {
		Field storeField = BinaryRecordCache.class.getDeclaredField("store");
		storeField.setAccessible(true);
		Object store = storeField.get(cache);
		Field usedDaysField = store.getClass().getDeclaredField("usedDays");
		usedDaysField.setAccessible(true);
		return (Map<String, Integer>) usedDaysField.get(store);
	}

	private static boolean touched(BinaryRecordCache<?> cache) throws ReflectiveOperationException {
		Field storeField = BinaryRecordCache.class.getDeclaredField("store");
		storeField.setAccessible(true);
		Object store = storeField.get(cache);
		Field touchedField = store.getClass().getDeclaredField("touched");
		touchedField.setAccessible(true);
		return touchedField.getBoolean(store);
	}

	private static final class TestCache extends BinaryRecordCache<String> {

		private TestCache(Path cacheFile, Runnable afterRead) {
			super(cacheFile, "test", afterRead);
		}

		static TestCache open(Path cacheFile) {
			return open(cacheFile, null);
		}

		static TestCache open(Path cacheFile, Runnable afterRead) {
			TestCache cache = new TestCache(cacheFile, afterRead);
			cache.syncFromDisk();
			return cache;
		}

		String getOrCompute(String key, Supplier<String> compute) {
			synchronized (lock(key)) {
				String existing = readRecord(key);
				if (existing != null) return existing;
				String value = compute.get();
				writeRecord(key, value);
				return value;
			}
		}

		@Override
		protected int formatVersion() {
			return 1;
		}

		@Override
		protected void writeValue(DataOutputStream out, String record) throws IOException {
			writeString(out, record);
		}

		@Override
		protected String readValue(DataInputStream in) throws IOException {
			return readString(in);
		}

		@Override
		protected boolean belongsTo(String record, String key) {
			return record != null && record.equals(key);
		}
	}
}
