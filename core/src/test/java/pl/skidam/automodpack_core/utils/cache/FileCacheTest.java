package pl.skidam.automodpack_core.utils.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

class FileCacheTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void detectsContentChangesBelowMillisecondTimestampPrecision() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		FileTime firstTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L, 123_000_000L));
		FileTime secondTime = FileTime.from(firstTime.toInstant().plusNanos(999_999L));
		Files.setLastModifiedTime(file, firstTime);
		FileTime storedFirstTime = Files.getLastModifiedTime(file);
		Files.setLastModifiedTime(file, secondTime);
		FileTime storedSecondTime = Files.getLastModifiedTime(file);
		assumeTrue(!storedFirstTime.equals(storedSecondTime), "The filesystem does not expose sub-millisecond timestamps");
		Files.setLastModifiedTime(file, firstTime);

		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, secondTime);

			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
	}

	@Test
	void persistsMetadataForAnUnchangedFileAcrossFreshCacheInstance() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "persisted", StandardCharsets.UTF_8);
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		String expectedHash;

		try (FileCache cache = FileCache.open(cacheDirectory)) {
			expectedHash = cache.getOrComputeHash(file);
		}
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			assertEquals(expectedHash, cache.getOrComputeHash(file));
		}
	}

	/** Instances on different builds share one data root: an older build never writes over the cache a newer one owns. */
	@Test
	void aCacheInANewerFormatIsNeverWrittenOver() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "content", StandardCharsets.UTF_8);
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		byte[] newer = ByteBuffer.allocate(24).putInt(0x414D5043).putInt(Integer.MAX_VALUE).putInt(0).putInt(7).putLong(42).array();
		Files.write(cacheFile, newer);

		try (FileCache cache = FileCache.open(cacheFile)) {
			assertEquals(HashUtils.sha1("content".getBytes(StandardCharsets.UTF_8)), cache.getOrComputeHash(file));
		}

		assertArrayEquals(newer, Files.readAllBytes(cacheFile));
	}

	@Test
	void batchRecordsSurviveIntoAFreshCacheDirectory() throws Exception {
		Path first = temporaryDirectory.resolve("batch-first.bin");
		Path second = temporaryDirectory.resolve("batch-second.bin");
		Files.writeString(first, "first", StandardCharsets.UTF_8);
		Files.writeString(second, "second", StandardCharsets.UTF_8);
		FileTime settled = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(first, settled);
		Files.setLastModifiedTime(second, settled);
		String firstHash = HashUtils.getHash(first);
		String secondHash = HashUtils.getHash(second);
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		try (FileCache cache = FileCache.open(cacheFile)) {
			cache.overwriteCacheBatch(Map.of(first, firstHash, second, secondHash));
		}

		// A copied cache file stands in for a process that never saw the warm map.
		Path freshFile = temporaryDirectory.resolve("fresh-file-cache.bin");
		Files.copy(cacheFile, freshFile);
		try (FileCache cache = FileCache.open(freshFile)) {
			assertTrue(cache.matchesImmutable(first, Files.size(first), firstHash));
			assertTrue(cache.matchesImmutable(second, Files.size(second), secondHash));
		}
	}

	@Test
	void batchUsesSuppliedFingerprintInsteadOfRestattingThePublishedName() throws Exception {
		Path file = temporaryDirectory.resolve("published.bin");
		Files.writeString(file, "linked-bytes", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(file);
		FileCache.FileFingerprint supplied = new FileCache.FileFingerprint(1_700_000_123L, 1_700_000_456L, 1_700_000_789L, 12_345L, "supplied-inode");
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			cache.overwriteCacheBatch(Map.of(file, hash), Map.of(file, supplied), Set.of(file));
			FileCache.CachedFile record = cache.readRecord(file.toAbsolutePath().normalize().toString());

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
	void batchSkipsThePreviousRecordOnlyWhenThePathHeldNothing() throws Exception {
		Path file = temporaryDirectory.resolve("previous.bin");
		Files.writeString(file, "preserved-murmur", StandardCharsets.UTF_8);
		String hash = HashUtils.getHash(file);
		FileCache.FileFingerprint fingerprint = FileCache.statSnapshot(file).fingerprint();
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			cache.overwriteCache(file, hash);
			cache.publishMurmur(file, "987654321");
			String key = file.toAbsolutePath().normalize().toString();

			cache.overwriteCacheBatch(Map.of(file, hash), Map.of(file, fingerprint), Set.of(file));
			assertNull(cache.readRecord(key).murmur(), "a path that held nothing has no earlier record to carry");

			cache.publishMurmur(file, "987654321");
			cache.overwriteCacheBatch(Map.of(file, hash), Map.of(file, fingerprint), Set.of());
			assertEquals("987654321", cache.readRecord(key).murmur(), "a path that may have a record keeps its murmur");
		}
	}

	@Test
	void immutableHashAnswersACtimeOnlyDisturbanceWithoutRehashing() throws Exception {
		Path file = temporaryDirectory.resolve("immutable.bin");
		Files.writeString(file, "immutable-bytes", StandardCharsets.UTF_8);
		// A file written in the tick the record is proven in is racily clean and pays one rehash, which a coarse clock (an
		// NTFS tick, FAT's two seconds) makes likely; the ctime tripwire this test is about is only reachable on a settled record.
		Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		String realHash = HashUtils.getHash(file);
		FileCache.FileFingerprint real = FileCache.statSnapshot(file).fingerprint();
		FileCache.FileFingerprint changedCtime = new FileCache.FileFingerprint(real.lastModifiedNanos(), real.creationTimeNanos(), real.changeTimeNanos() + 1, real.size(), real.fileKey());
		String sentinel = "0123456789abcdef0123456789abcdef01234567";
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			cache.overwriteCacheBatch(Map.of(file, sentinel), Map.of(file, changedCtime), Set.of(file));

			assertEquals(sentinel, cache.getOrComputeHashImmutable(file), "size, mtime and file key still name the record");
			assertEquals(realHash, cache.getOrComputeHash(file), "worktree identity treats the ctime change as disturbed");
		}
	}

	@Test
	void windowsNativeStatIsAbsentOrComplete() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "native-stat", StandardCharsets.UTF_8);

		// The one-stat seam works everywhere: fused unix read here, the native stat on Windows.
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
		System.err.println("WindowsFileStat: " + WindowsFileStat.loadError());
		System.err.flush();
		assertNotNull(snapshot, WindowsFileStat.loadError());
		assertNotEquals(Long.MIN_VALUE, snapshot.changeTimeNanos());
		assertNotNull(snapshot.fileKey());
		assertTrue(snapshot.fileKey().contains(":"));
	}

	@Test
	void fusedStatSnapshotAgreesWithTheSplitReads() throws Exception {
		assumeTrue(PlatformUtils.operatingSystem() != PlatformUtils.OperatingSystem.WINDOWS, "the fused unix stat is not the Windows path");
		Path file = temporaryDirectory.resolve("fused.bin");
		Files.writeString(file, "fused-stat", StandardCharsets.UTF_8);

		FileCache.StatSnapshot fused = FileCache.statSnapshot(file);
		FileCache.StatSnapshot split = FileCache.splitSnapshot(file);
		assertEquals(split.fingerprint(), fused.fingerprint(), "the named-attribute fusion must read the same fingerprint as the split reads");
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
	void detectsSameSizeChangeWhenModifiedTimeIsRestoredOnWindows() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "first", StandardCharsets.UTF_8);
		WindowsFileStat.Snapshot before = WindowsFileStat.read(file);
		assumeTrue(before != null, "Windows NTFS stat native is unavailable");
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		before = WindowsFileStat.read(file);
		assumeTrue(before != null, "Windows NTFS stat native is unavailable");

		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, originalLastModifiedTime);
			WindowsFileStat.Snapshot after = WindowsFileStat.read(file);
			assumeTrue(after != null && after.changeTimeNanos() != before.changeTimeNanos(), "The filesystem did not advance NTFS change time");
			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
	}

	@Test
	void detectsSameSizeChangeWhenModifiedTimeIsRestoredOnUnix() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "first", StandardCharsets.UTF_8);
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		Object originalChangeTime;
		try {
			originalChangeTime = Files.getAttribute(file, "unix:ctime");
		} catch (UnsupportedOperationException e) {
			assumeTrue(false, "The filesystem does not expose Unix change time");
			return;
		}

		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			String firstHash = cache.getOrComputeHash(file);
			Files.writeString(file, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, originalLastModifiedTime);
			assumeTrue(!originalChangeTime.equals(Files.getAttribute(file, "unix:ctime")), "The filesystem did not advance change time");

			assertNotEquals(firstHash, cache.getOrComputeHash(file));
		}
	}

	@Test
	void detectsMutationThroughAnotherHardlinkOnUnix() throws Exception {
		Path object = temporaryDirectory.resolve("object");
		Path projection = temporaryDirectory.resolve("projection");
		Files.writeString(object, "first", StandardCharsets.UTF_8);
		try {
			Files.createLink(projection, object);
		} catch (UnsupportedOperationException e) {
			assumeTrue(false, "The filesystem does not support hardlinks");
			return;
		}
		FileTime originalLastModifiedTime = Files.getLastModifiedTime(object);
		Object originalChangeTime;
		try {
			originalChangeTime = Files.getAttribute(object, "unix:ctime");
		} catch (UnsupportedOperationException e) {
			assumeTrue(false, "The filesystem does not expose Unix change time");
			return;
		}

		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			String originalHash = cache.getOrComputeHash(object);
			Files.writeString(projection, "other", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(projection, originalLastModifiedTime);
			assumeTrue(!originalChangeTime.equals(Files.getAttribute(object, "unix:ctime")), "The filesystem did not advance change time");

			assertNotEquals(originalHash, cache.getOrComputeHash(object));
		}
	}

	@Test
	void trustedHashReusesANonRacyPersistedRecord() throws Exception {
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "first", StandardCharsets.UTF_8);
		FileTime originalLastModifiedTime = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
		Files.setLastModifiedTime(file, originalLastModifiedTime);
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		String expectedHash;

		try (FileCache cache = FileCache.open(cacheFile)) {
			expectedHash = cache.getOrComputeHash(file);
		}
		FileTime sentinel = FileTime.from(Instant.ofEpochSecond(1_600_000_000L));
		Files.setLastModifiedTime(cacheFile, sentinel);
		try (FileCache cache = FileCache.open(cacheFile)) {
			assertEquals(expectedHash, cache.getOrComputeHash(file));
		}
		assertEquals(sentinel, Files.getLastModifiedTime(cacheFile));
	}

	@Test
	void murmurIsComputedOnceAndReusedForAnUnchangedFile() throws Exception {
		Path file = temporaryDirectory.resolve("pack.zip");
		Files.writeString(file, "resource pack", StandardCharsets.UTF_8);
		Path cacheDirectory = temporaryDirectory.resolve("file-cache");
		String murmur;
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			cache.getOrComputeHash(file);
			murmur = cache.getOrComputeMurmur(file);
			assertEquals(murmur, cache.getOrComputeMurmur(file));
		}
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			assertEquals(murmur, cache.getOrComputeMurmur(file));
		}
	}

	@Test
	void namedObjectTripwireTrustsSizeAndRejectsDisturbedFingerprint() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		String sha1;
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
			Files.writeString(object, "other-bytes", StandardCharsets.UTF_8);
			assertFalse(cache.matchesImmutable(object, Files.size(object), sha1));
		}
	}

	@Test
	void namedObjectTripwirePublishesTheObservedHashWhenTheAnswerIsFalse() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		Path cacheFile = temporaryDirectory.resolve("file-cache-false.bin");
		String expectedSha1;
		try (FileCache cache = FileCache.open(cacheFile)) {
			expectedSha1 = cache.getOrComputeHash(object);
		}
		Files.writeString(object, "other-bytes", StandardCharsets.UTF_8);
		try (FileCache cache = FileCache.open(cacheFile)) {
			assertFalse(cache.matchesImmutable(object, Files.size(object), expectedSha1));
			// The false answer was paid for with a full read, so it must seed the tripwire instead of being dropped.
			assertNotNull(cache.readRecord(object.toAbsolutePath().normalize().toString()));
			String observedSha1 = cache.getOrComputeHash(object);
			assertFalse(cache.matchesImmutable(object, Files.size(object), expectedSha1));
			assertTrue(cache.matchesImmutable(object, Files.size(object), observedSha1));
			Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
			assertTrue(cache.matchesImmutable(object, Files.size(object), expectedSha1));
		}
	}

	@Test
	void namedObjectTripwireRehashesARacyRecordEvenWhenTheRewriteKeptEveryStatField() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		// A modification time not older than the proof stands in for a rewrite landing in the same timestamp tick.
		FileTime racy = FileTime.from(Instant.now().plusSeconds(3600));
		Files.setLastModifiedTime(object, racy);
		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache"))) {
			String sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
			Files.writeString(object, "other-bytes", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(object, racy);
			assertFalse(cache.matchesImmutable(object, Files.size(object), sha1));
		}
	}

	@Test
	void reproofOfARacyRecordPersistsTheSettledStampSoARestartTrustsIt() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(object, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		String pathKey = object.toAbsolutePath().normalize().toString();
		Path cacheFile = temporaryDirectory.resolve("file-cache.bin");
		String sha1;
		try (FileCache cache = FileCache.open(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
			FileCache.CachedFile existing = cache.readRecord(pathKey);
			// Simulate a racy proof (validatedAtNanos == lastModifiedNanos) persisted to disk.
			cache.writeRecord(pathKey, new FileCache.CachedFile(existing.path(), existing.contentHash(), existing.lastModifiedNanos(), existing.creationTimeNanos(),
					existing.changeTimeNanos(), existing.size(), existing.fileKey(), existing.lastModifiedNanos(), existing.murmur()));
		}
		// Copy to a fresh path so the process has no warm entry, simulating a restart.
		Path restartedFile = temporaryDirectory.resolve("restarted-file-cache.bin");
		Files.copy(cacheFile, restartedFile);
		try (FileCache cache = FileCache.open(restartedFile)) {
			assertTrue(isRacyRecord(cache.readRecord(pathKey)));
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		Path secondRestartFile = temporaryDirectory.resolve("restarted-file-cache-2.bin");
		Files.copy(restartedFile, secondRestartFile);
		try (FileCache cache = FileCache.open(secondRestartFile)) {
			assertFalse(isRacyRecord(cache.readRecord(pathKey)), "the settled re-proof must reach disk, or every restart rehashes the object again");
		}
	}

	@Test
	void clockReadingsRewriteOnePersistentFileBesideTheBinaryCache() throws Exception {
		Path cacheDir = temporaryDirectory.resolve("data");
		Path cacheFile = cacheDir.resolve("file-cache.bin");
		try (FileCache cache = FileCache.open(cacheFile)) {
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
			assertTrue(entries.allMatch(entry -> {
				String name = entry.getFileName().toString();
				return name.equals(FileCache.CLOCK_FILE) || name.equals("file-cache.bin") || name.equals("file-cache.bin.lock");
			}));
		}
	}

	@Test
	void anUnwritableClockFallsBackToTheWallClock() throws Exception {
		Path cacheDir = temporaryDirectory.resolve("unwritable-clock-data");
		Path cacheFile = cacheDir.resolve("file-cache.bin");
		Files.createDirectories(cacheDir.resolve(FileCache.CLOCK_FILE));
		Path file = temporaryDirectory.resolve("file.bin");
		Files.writeString(file, "bytes", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		try (FileCache cache = FileCache.open(cacheFile)) {
			String sha1 = cache.getOrComputeHash(file);
			assertNotNull(sha1);
			assertTrue(cache.matchesImmutable(file, Files.size(file), sha1));
			assertFalse(isRacyRecord(cache.readRecord(file.toAbsolutePath().normalize().toString())));
		}
	}

	@Test
	void anUnwritableClockKeepsTheLastRecordsClockReading() throws Exception {
		Path cacheDir = temporaryDirectory.resolve("sticky-clock-data");
		Path cacheFile = cacheDir.resolve("file-cache.bin");
		try (FileCache cache = FileCache.open(cacheFile)) {
			Path first = temporaryDirectory.resolve("first.bin");
			Files.writeString(first, "first", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(first, FileTime.from(Instant.now().plusSeconds(3600)));
			cache.getOrComputeHash(first);
			long reading = cache.readRecord(first.toAbsolutePath().normalize().toString()).validatedAtNanos();
			// A concurrent open refused (a Windows sharing violation) stands in as a clock that cannot be rewritten.
			Files.delete(cacheDir.resolve(FileCache.CLOCK_FILE));
			Files.createDirectories(cacheDir.resolve(FileCache.CLOCK_FILE));
			Path second = temporaryDirectory.resolve("second.bin");
			Files.writeString(second, "second", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(second, FileTime.from(Instant.now().plusSeconds(3600)));
			cache.getOrComputeHash(second);
			assertEquals(reading, cache.readRecord(second.toAbsolutePath().normalize().toString()).validatedAtNanos(), "an earlier records-clock reading is the conservative stamp");
		}
	}

	@Test
	void aReproofThatIsStillRacyKeepsThePersistedRecord() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		// A modification time ahead of the records clock (a skewed share, an archive's future stamp) stays racy for every proof.
		Files.setLastModifiedTime(object, FileTime.from(Instant.now().plusSeconds(3600)));
		Path cacheFile = temporaryDirectory.resolve("racy-file-cache.bin");
		String sha1;
		try (FileCache cache = FileCache.open(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
		}
		Object key = Files.readAttributes(cacheFile, BasicFileAttributes.class).fileKey();
		assumeTrue(key != null, "The filesystem does not expose file keys");
		try (FileCache cache = FileCache.open(cacheFile)) {
			for (int i = 0; i < 3; i++) assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		assertEquals(key, Files.readAttributes(cacheFile, BasicFileAttributes.class).fileKey(), "a re-proof that cannot settle must not rewrite the cache file on every ask");
	}

	private static boolean isRacyRecord(FileCache.CachedFile record) {
		assertNotNull(record);
		return record.lastModifiedNanos() >= record.validatedAtNanos();
	}

	@Test
	void namedObjectTripwireTrustsChangeTimeBumpsFromOurOwnHardlinks() throws Exception {
		Path object = temporaryDirectory.resolve("object.bin");
		Files.writeString(object, "named-bytes", StandardCharsets.UTF_8);
		// A settled object, so the only disturbance left to answer is the link's ctime bump; a racy record is re-persisted by design.
		Files.setLastModifiedTime(object, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
		Path cacheFile = temporaryDirectory.resolve("hardlink-file-cache.bin");
		String sha1;
		try (FileCache cache = FileCache.open(cacheFile)) {
			sha1 = cache.getOrComputeHash(object);
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		FileTime recordStamp = Files.getLastModifiedTime(cacheFile);
		Files.createLink(temporaryDirectory.resolve("alias.bin"), object);
		try (FileCache cache = FileCache.open(cacheFile)) {
			assertTrue(cache.matchesImmutable(object, Files.size(object), sha1));
		}
		// A ctime-only bump must be trusted without a rehash, so the persisted cache file stays untouched.
		assertEquals(recordStamp, Files.getLastModifiedTime(cacheFile));
	}

	@Test
	void gitRacyMtimeIsUntrustedForWorktreeEvenWhenChangeTimeMatches() {
		long validatedAt = 1_700_000_000L * 1_000_000_000L;
		long futureModified = validatedAt + 2 * 1_000_000_000L;
		FileCache.FileFingerprint racy = new FileCache.FileFingerprint(futureModified, 1L, 2L, 4L, "key");
		FileCache.CachedFile record = new FileCache.CachedFile("path", "hash", futureModified, 1L, 2L, 4L, "key", validatedAt, null);

		assertTrue(FileCache.statsMatch(record, racy));
		assertFalse(FileCache.isCacheValid(record, racy));
	}

	@Test
	void editableWorktreeDistrustsASameTickChangeTimeWhenMtimeIsOld() {
		long validatedAt = 1_700_000_000L * 1_000_000_000L;
		long oldModified = validatedAt - 10_000_000_000L;
		// Windows can stamp a same-tick rewrite with the same change time while the writer restores the old mtime.
		FileCache.FileFingerprint racy = new FileCache.FileFingerprint(oldModified, 1L, validatedAt, 4L, "key");
		FileCache.CachedFile record = new FileCache.CachedFile("path", "hash", oldModified, 1L, validatedAt, 4L, "key", validatedAt, null);

		assertTrue(FileCache.statsMatch(record, racy));
		assertFalse(FileCache.isCacheValid(record, racy, true), "a same-tick rewrite that keeps mtime must be answered by ctime");
		assertTrue(FileCache.isCacheValid(record, racy), "ordinary worktree identity stays Git's mtime rule");
	}

	@Test
	void worktreeCacheTrustsMtimeOlderThanTheRecord() {
		long validatedAt = 1_700_000_000L * 1_000_000_000L;
		long olderModified = validatedAt - 1;
		FileCache.FileFingerprint fingerprint = new FileCache.FileFingerprint(olderModified, 1L, Long.MIN_VALUE, 4L, "key");
		FileCache.CachedFile record = new FileCache.CachedFile("path", "hash", olderModified, 1L, Long.MIN_VALUE, 4L, "key", validatedAt, null);

		assertTrue(FileCache.statsMatch(record, fingerprint));
		assertTrue(FileCache.isCacheValid(record, fingerprint));
	}

	@Test
	void immutableTripwireUsesStatMatchEvenWhenWorktreeCacheIsRacy() {
		long validatedAt = 1_700_000_000L * 1_000_000_000L;
		FileCache.FileFingerprint racy = new FileCache.FileFingerprint(validatedAt, 1L, Long.MIN_VALUE, 4L, "key");
		FileCache.CachedFile record = new FileCache.CachedFile("path", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", validatedAt, 1L, Long.MIN_VALUE, 4L, "key", validatedAt, null);

		assertTrue(FileCache.statsMatch(record, racy));
		assertFalse(FileCache.isCacheValid(record, racy));
	}
}
