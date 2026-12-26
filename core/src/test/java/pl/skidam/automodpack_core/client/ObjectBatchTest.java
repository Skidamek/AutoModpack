package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Object admission and promotion: held bytes stay untrusted until the batch sync publishes whole objects. */
class ObjectBatchTest extends DownloadManagerFixtures {
	private static final ForceProfile.Check SOLID_STATE = directory -> true;
	private static final ForceProfile.Check ROTATIONAL = directory -> false;

	@Test
	void heldObjectsStayOutOfTheStoreUntilTheBatchSyncPublishesThem() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		List<byte[]> objects = List.of(
				bytes(10_000, 1), bytes(NetUtils.WIRE_CHUNK_BYTES, 2), bytes(NetUtils.WIRE_CHUNK_BYTES * 2 + 9, 3),
				new byte[0]);
		for (byte[] data : objects) {
			QueuedDownload task = stage(batch, data);
			assertNull(task.partialFile, "the batch owns the slice directory once the object is held");
		}
		assertEquals(objects.size(), batch.size());
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			for (byte[] data : objects) {
				String sha1 = HashUtils.sha1(data);
				assertFalse(
						Files.exists(layout.objectFile(sha1)),
						"nothing that reads the store can see an object before its sync");
				assertNull(
						cache.getHashOrNull(layout.objectFile(sha1)),
						"no cache record names an object before its sync");
			}
		}

		assertEquals(List.of(), batch.flush());

		assertEquals(0, batch.size());
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			for (byte[] data : objects) {
				String sha1 = HashUtils.sha1(data);
				assertArrayEquals(data, Files.readAllBytes(layout.objectFile(sha1)));
				assertTrue(cache.matchesImmutable(layout.objectFile(sha1), data.length, sha1));
			}
		}
		assertEquals(List.of(), staged(layout), "the flush leaves no held file or slice directory behind");
	}

	@Test
	void aCrashBeforeTheBatchSyncLeavesOnlyUntrustedHeldFilesThatAreHashedAgain() throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] intact = bytes(200_000, 4);
		byte[] torn = bytes(NetUtils.WIRE_CHUNK_BYTES + 1234, 5);
		ObjectBatch crashed = new ObjectBatch(layout);
		stage(crashed, intact);
		stage(crashed, torn);
		Path tornHeld = PartialResume
				.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(torn)))
				.get(0);
		Files.write(tornHeld, new byte[torn.length]);

		ObjectBatch next = new ObjectBatch(layout);
		String tornSha1 = HashUtils.sha1(torn);
		assertFalse(
				next.adoptHeld(objectTask(tornSha1, torn.length)),
				"torn held bytes fail their hash and are downloaded again");
		assertFalse(Files.exists(layout.objectFile(tornSha1)), "a torn object never reaches the store");
		assertEquals(
				List.of(), PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), tornSha1)),
				"the torn copy is dropped");

		String intactSha1 = HashUtils.sha1(intact);
		assertTrue(
				next.adoptHeld(objectTask(intactSha1, intact.length)),
				"intact held bytes still pass their hash and need no download");
		assertFalse(
				Files.exists(layout.objectFile(intactSha1)),
				"adoption holds for this run's batch instead of publishing on its own");
		assertEquals(1, next.size());
		assertEquals(List.of(), next.flush());
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			assertArrayEquals(intact, Files.readAllBytes(layout.objectFile(intactSha1)));
			assertTrue(cache.matchesImmutable(layout.objectFile(intactSha1), intact.length, intactSha1));
		}
		assertFalse(Files.exists(PartialResume.directory(layout.stagingDirectory(), intactSha1)));
		assertEquals(0, next.size());
	}

	@Test
	void adoptionNeverTakesAnObjectThisRunStillHolds() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		byte[] data = bytes(5_000, 6);
		String sha1 = HashUtils.sha1(data);
		stage(batch, data);
		assertFalse(batch.adoptHeld(objectTask(sha1, data.length)));
		assertEquals(List.of(), batch.flush());
		assertArrayEquals(data, Files.readAllBytes(layout.objectFile(sha1)));
	}

	@Test
	void aHeldObjectLostBeforeTheFlushFailsItsTaskUnlessTheStoreAlreadyHasIt() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		byte[] won = bytes(7_000, 7);
		byte[] lost = bytes(8_000, 8);
		stage(batch, won);
		QueuedDownload lostTask = stage(batch, lost);
		for (byte[] data : List.of(won, lost)) {
			for (Path held : PartialResume
					.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(data)))) {
				Files.delete(held);
			}
		}
		Path wonObject = layout.objectFile(HashUtils.sha1(won));
		Files.createDirectories(wonObject.getParent());
		Files.write(wonObject, won);

		List<QueuedDownload> failed = batch.flush();

		assertEquals(List.of(lostTask), failed);
		assertEquals(DownloadManager.FailureCategory.UNKNOWN, lostTask.lastFailureCategory);
		assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(lost))));
		assertEquals(List.of(), staged(layout));
	}

	@Test
	void anInterruptedJoinFanOutDoesNotForceAFinishedObjectAgain() throws Exception {
		assumeTrue(
				Runtime.getRuntime().availableProcessors() > 1,
				"the join fan-out needs a second worker to deliver the interrupt");
		DataRootResolver.Layout layout = layout();
		Thread testThread = Thread.currentThread();
		Map<Path, Integer> attempts = new ConcurrentHashMap<>();
		ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
			if (step == ObjectBatch.Step.BEFORE_FORCE) attempts.merge(path, 1, Integer::sum);
			if (step == ObjectBatch.Step.FORCED && Thread.currentThread() != testThread) testThread.interrupt();
		}, SOLID_STATE);
		List<byte[]> objects = List.of(
				bytes(70_000, 31), bytes(80_000, 32), bytes(90_000, 33), bytes(100_000, 34), bytes(110_000, 35),
				bytes(120_000, 36));
		for (byte[] data : objects) stage(batch, data);

		try {
			batch.flush();
		} finally {
			Thread.interrupted();
			batch.close();
		}

		assertEquals(objects.size(), attempts.size(), "every held object reaches the join force");
		for (Map.Entry<Path, Integer> attempt : attempts.entrySet()) {
			assertEquals(1, attempt.getValue(), "an interrupted fan-out forced " + attempt.getKey() + " again");
		}
	}

	@Test
	void onlyARotationalStoreForcesWhileDownloadsRun() throws Exception {
		for (boolean rotational : List.of(true, false)) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(
					temporaryDirectory.resolve("overlap-" + rotational));
			Map<Path, Thread> forcedBy = new ConcurrentHashMap<>();
			AtomicInteger forces = new AtomicInteger();
			ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
				if (step != ObjectBatch.Step.FORCED) return;
				forces.incrementAndGet();
				forcedBy.put(path, Thread.currentThread());
			}, rotational ? ROTATIONAL : SOLID_STATE);
			List<byte[]> objects = List.of(bytes(70_000, 41), bytes(80_000, 42), bytes(90_000, 43));
			try {
				for (byte[] data : objects) hold(batch, data).background.join();

				assertEquals(rotational ? objects.size() : 0, forces.get(), "forces before the join");
				Set<Thread> background = Set.copyOf(forcedBy.values());
				assertEquals(rotational ? 1 : 0, background.size(), "a spinning disk gets one force at a time");
				assertFalse(background.contains(Thread.currentThread()), "a download thread never waits for a force");
				for (byte[] data : objects) {
					assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(data))), "a force publishes nothing");
				}

				assertEquals(List.of(), batch.flush());
			} finally {
				batch.close();
			}
			assertEquals(objects.size(), forces.get(), "every object is forced exactly once");
			for (byte[] data : objects) {
				assertArrayEquals(data, Files.readAllBytes(layout.objectFile(HashUtils.sha1(data))));
			}
		}
	}

	@Test
	void aFailedBackgroundForceFailsOnlyItsOwnObjectAndIsNotRetried() throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] doomed = bytes(60_000, 51);
		Path doomedDirectory = PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(doomed));
		AtomicInteger attempts = new AtomicInteger();
		ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
			if (step != ObjectBatch.Step.BEFORE_FORCE || !path.startsWith(doomedDirectory)) return;
			attempts.incrementAndGet();
			try {
				ImmutableFiles.deleteIfExists(path);
			} catch (Exception e) {
				throw new AssertionError(e);
			}
		}, ROTATIONAL);
		byte[] before = bytes(50_000, 52);
		byte[] after = bytes(70_000, 53);
		try {
			stage(batch, before);
			QueuedDownload doomedTask = stage(batch, doomed);
			stage(batch, after);

			assertEquals(List.of(doomedTask), batch.flush());
		} finally {
			batch.close();
		}
		assertEquals(1, attempts.get(), "a failed force cannot be proven durable by a second one");
		assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(doomed))));
		for (byte[] data : List.of(before, after)) {
			assertArrayEquals(data, Files.readAllBytes(layout.objectFile(HashUtils.sha1(data))));
		}
	}

	@Test
	@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void closingDropsQueuedBackgroundForcesAndALaterFlushStillPublishesEverything() throws Exception {
		DataRootResolver.Layout layout = layout();
		Thread testThread = Thread.currentThread();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger background = new AtomicInteger();
		AtomicInteger atJoin = new AtomicInteger();
		ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
			if (step != ObjectBatch.Step.BEFORE_FORCE) return;
			if (Thread.currentThread() == testThread) {
				atJoin.incrementAndGet();
				return;
			}
			background.incrementAndGet();
			started.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				throw new AssertionError("a running force must not be interrupted", e);
			}
		}, ROTATIONAL);
		List<byte[]> objects = List.of(bytes(50_000, 61), bytes(60_000, 62), bytes(70_000, 63), bytes(80_000, 64));
		try {
			for (byte[] data : objects.subList(0, 3)) stage(batch, data);
			started.await();
			batch.close();
			stage(batch, objects.get(3));
		} finally {
			release.countDown();
		}

		assertEquals(List.of(), batch.flush());

		assertEquals(1, background.get(), "only the force already running at the close stays in the background");
		assertEquals(3, atJoin.get(), "the flush forces what the background thread did not");
		for (byte[] data : objects) {
			assertArrayEquals(data, Files.readAllBytes(layout.objectFile(HashUtils.sha1(data))));
		}
	}

	private static ObjectBatch.Held hold(ObjectBatch batch, byte[] data) throws Exception {
		QueuedDownload task = objectTask(data);
		Path partial = stagePartial(batch, task, data);
		Path file = PartialResume.newHeldFile(partial);
		assertTrue(PartialResume.adoptSoleTile(partial, file, data.length));
		ObjectBatch.Held held = new ObjectBatch.Held(task.sha1, data.length, file, task);
		batch.hold(held);
		return held;
	}

	@Test
	void anObjectVerifiedAfterTheRunEndedPinsNothingAndServesTheNextRun() throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] data = bytes(4096, 77);
		ObjectBatch batch = new ObjectBatch(layout);
		batch.end();

		QueuedDownload late = stage(batch, data);

		assertNull(
				late.sliceGuard, "nothing flushes this batch again, so it may not keep the staging directory pinned");
		assertEquals(0, batch.size());
		ObjectBatch next = new ObjectBatch(layout);
		assertTrue(next.adoptHeld(objectTask(data)), "the verified bytes are not downloaded twice");
		assertEquals(List.of(), next.flush());
		assertTrue(Files.isRegularFile(layout.objectFile(late.sha1)));
	}

	@Test
	void mismatchedBytesAreNeverHeldOrPublished() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		for (int size : new int[]{3_000, NetUtils.WIRE_CHUNK_BYTES + 3, 4_096, NetUtils.WIRE_CHUNK_BYTES * 2 + 1}) {
			byte[] advertised = bytes(size, size);
			byte[] received = advertised.clone();
			received[0] ^= 1;
			String sha1 = HashUtils.sha1(advertised);
			QueuedDownload task = objectTask(sha1, size);
			Path partial = stagePartial(batch, task, received);
			assertFalse(batch.promote(task, partial), "size " + size);
			assertEquals(DownloadManager.FailureCategory.REMOTE_SOURCE, task.lastFailureCategory);
			assertFalse(Files.exists(layout.objectFile(sha1)), "unverified bytes never appear under a hash name");
			assertNull(task.partialFile, "a mismatched partial is dropped so the retry starts from zero");
			assertEquals(0, batch.size(), "nothing unverified is held for the store");
			assertEquals(List.of(), stagingLeftovers(layout));
		}
		assertEquals(List.of(), staged(layout));
	}

	@Test
	void failedForceOrPublicationNeverSeedsAHashRecord() throws Exception {
		for (ObjectBatch.Step failAt : List.of(ObjectBatch.Step.BEFORE_FORCE, ObjectBatch.Step.BEFORE_PUBLISH)) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(
					temporaryDirectory.resolve("object-fail-" + failAt.name()));
			ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
				if (step == failAt) {
					try {
						ImmutableFiles.deleteIfExists(path);
					} catch (Exception e) {
						throw new AssertionError(e);
					}
				}
			}, null);
			byte[] content = "one verified object".getBytes(StandardCharsets.UTF_8);
			stage(batch, content);
			assertEquals(1, batch.flush().size());
			assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(content))));
			if (Files.exists(layout.fileCacheFile())) {
				try (var files = Files.walk(layout.fileCacheFile())) {
					assertTrue(
							files.noneMatch(file -> file.toString().endsWith(".json")),
							"failed objects have no trusted cache record");
				}
			}
		}
	}

	@ParameterizedTest(name = "background force {0}")
	@ValueSource(booleans = {false, true})
	void crashAtEveryBarrierCanOnlyExposeWholeObjects(boolean backgroundForce) throws Exception {
		ForceProfile.Check profile = backgroundForce ? ROTATIONAL : null;
		List<byte[]> contents = List.of(
				"one verified object".getBytes(StandardCharsets.UTF_8),
				"another verified object".getBytes(StandardCharsets.UTF_8));
		List<ObjectBatch.Step> trace = Collections.synchronizedList(new ArrayList<>());
		DataRootResolver.Layout countLayout = new DataRootResolver.Layout(temporaryDirectory.resolve("object-count"));
		ObjectBatch counted = new ObjectBatch(
				countLayout, countLayout.stagingDirectory(), (step, path) -> trace.add(step), profile);
		for (byte[] bytes : contents) stage(counted, bytes);
		assertTrue(counted.flush().isEmpty());
		counted.close();
		assertFalse(trace.isEmpty());
		for (int crashAt = 0; crashAt < trace.size(); crashAt++) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(
					temporaryDirectory.resolve("object-crash-" + crashAt));
			int stop = crashAt;
			AtomicInteger position = new AtomicInteger();
			Set<Path> forced = ConcurrentHashMap.newKeySet();
			Set<Path> directories = ConcurrentHashMap.newKeySet();
			ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
				if (step == ObjectBatch.Step.FORCED) forced.add(path);
				if (step == ObjectBatch.Step.BEFORE_PUBLISH) {
					assertTrue(forced.contains(path), "no namespace publication before its content barrier");
				}
				if (step == ObjectBatch.Step.DIRECTORY_FORCED) directories.add(path);
				if (step == ObjectBatch.Step.BEFORE_RECORD) {
					assertTrue(
							directories.contains(path.getParent()), "no trusted record before the namespace barrier");
				}
				if (position.getAndIncrement() == stop) throw new Crash();
			}, profile);
			for (byte[] bytes : contents) stage(batch, bytes);
			Throwable crash = assertThrows(Throwable.class, batch::flush, "crash point " + crashAt);
			assertInstanceOf(Crash.class, crash instanceof CompletionException ? crash.getCause() : crash);
			batch.close();
			for (byte[] bytes : contents) {
				Path object = layout.objectFile(HashUtils.sha1(bytes));
				if (Files.exists(object)) assertArrayEquals(bytes, Files.readAllBytes(object));
			}
			try (var paths = Files.walk(layout.stagingDirectory())) {
				for (Path file : paths.filter(Files::isRegularFile).toList()) {
					ImmutableFiles.unprotect(file);
					Files.write(file, new byte[(int) Files.size(file)]);
				}
			}
			ObjectBatch restarted = new ObjectBatch(layout);
			try (FileCache cache = new FileCache(layout.fileCacheFile())) {
				for (byte[] bytes : contents) {
					assertFalse(
							restarted.adoptHeld(objectTask(bytes)), "torn held bytes cannot become a trusted object");
					stage(restarted, bytes);
				}
				assertTrue(restarted.flush().isEmpty());
				for (byte[] bytes : contents) {
					assertArrayEquals(bytes, Files.readAllBytes(layout.objectFile(HashUtils.sha1(bytes))));
				}
			}
		}
	}

	private static final class Crash extends Error {}

	@Test
	void aSealedHeldObjectIsRehashedAndAdoptedAfterRestart() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch firstBatch = new ObjectBatch(layout);
		byte[] data = bytes(300_000, 111);
		String sha1 = HashUtils.sha1(data);
		QueuedDownload task = objectTask(sha1, data.length);
		Path partial = stagePartial(firstBatch, task, data);
		assertTrue(firstBatch.promote(task, partial));
		Path held = PartialResume.heldFiles(partial).get(0);
		ImmutableFiles.protectAndForce(held);
		assertFalse(Files.exists(layout.objectFile(sha1)), "sealing is not publication");
		ObjectBatch restartedBatch = new ObjectBatch(layout);
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			assertTrue(
					restartedBatch.adoptHeld(objectTask(sha1, data.length)), "durable held bytes need no redownload");
			assertEquals(List.of(), restartedBatch.flush(), "the adopted object reached the store");
			assertPublished(layout, sha1, data, cache);
		}
	}

	private record PromotionCase(int size, long seed, boolean movedTile) {}

	static Stream<PromotionCase> promotionCases() {
		return Stream.of(
				new PromotionCase(300_000, 1, true), new PromotionCase(NetUtils.WIRE_CHUNK_BYTES, 2, false),
				new PromotionCase(NetUtils.WIRE_CHUNK_BYTES * 2 + 12_345, 3, false));
	}

	@ParameterizedTest(name = "size {0}")
	@MethodSource("promotionCases")
	void promotesEachTileShapeIntoTheStore(PromotionCase c) throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		byte[] data = bytes(c.size(), c.seed());
		String sha1 = HashUtils.sha1(data);
		QueuedDownload task = objectTask(sha1, data.length);
		Path partial = stagePartial(batch, task, data);
		Object tileKey = c.movedTile()
				? Files.readAttributes(PartialResume.sliceFile(partial, 0), "basic:fileKey").get("fileKey")
				: null;

		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			assertTrue(batch.promote(task, partial));
			assertEquals(List.of(), batch.flush(), "the held object reached the store");
			assertPublished(layout, sha1, data, cache);
		}
		if (tileKey != null) {
			assertEquals(
					tileKey, Files.readAttributes(layout.objectFile(sha1), "basic:fileKey").get("fileKey"),
					"the store object is the downloaded tile itself, not a second copy of its bytes");
		}
		if (c.movedTile()) assertNull(task.partialFile);
	}

	@Test
	void aResumedTransferPromotesTheSameBytesOnBothPaths() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		for (int size : new int[]{1_000_000, NetUtils.WIRE_CHUNK_BYTES + 777_777}) {
			byte[] data = bytes(size, size);
			String sha1 = HashUtils.sha1(data);
			QueuedDownload task = objectTask(sha1, data.length);
			Path partial = batch.preparePartial(task);
			int cut = size / 3;
			try (OutputStream out = PartialResume.writer(partial, size, 0)) {
				out.write(data, 0, cut);
			}
			assertFalse(PartialResume.complete(partial, size));
			long from = PartialResume.nextByte(partial, size);
			assertEquals(cut, from);
			try (OutputStream out = PartialResume.writer(partial, size, from)) {
				out.write(data, (int) from, size - (int) from);
			}
			try (FileCache cache = new FileCache(layout.fileCacheFile())) {
				assertTrue(batch.promote(task, partial), "size " + size);
				assertEquals(List.of(), batch.flush(), "the held object reached the store");
				assertPublished(layout, sha1, data, cache);
			}
		}
	}

	@Test
	void anIncompletePartialIsNotPromoted() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		byte[] data = bytes(100_000, 4);
		String sha1 = HashUtils.sha1(data);
		QueuedDownload task = objectTask(sha1, data.length);
		Path partial = batch.preparePartial(task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data, 0, 50_000);
		}
		assertFalse(batch.promote(task, partial));
		assertEquals(0, batch.size(), "an incomplete partial is never held");
		assertFalse(Files.exists(layout.objectFile(sha1)));
		assertEquals(List.of(), stagingLeftovers(layout));
	}

	private enum StoreState {
		MATCHING, CORRUPT
	}

	private record StoreCase(int size, long seed, StoreState state) {}

	static Stream<StoreCase> storeCases() {
		return Stream.of(
				new StoreCase(64_000, 20 + 64_000, StoreState.MATCHING),
				new StoreCase(NetUtils.WIRE_CHUNK_BYTES + 5, 20 + NetUtils.WIRE_CHUNK_BYTES + 5, StoreState.MATCHING),
				new StoreCase(70_000, 5, StoreState.CORRUPT));
	}

	@ParameterizedTest(name = "{0} {2}")
	@MethodSource("storeCases")
	void anExistingStoreEntryIsDedupedOrReplaced(StoreCase c) throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		byte[] data = bytes(c.size(), c.seed());
		String sha1 = HashUtils.sha1(data);
		Path object = layout.objectFile(sha1);
		Files.createDirectories(object.getParent());
		Files.write(object, c.state() == StoreState.MATCHING ? data : new byte[data.length]);
		if (c.state() == StoreState.MATCHING) ImmutableFiles.protect(object);
		QueuedDownload task = objectTask(sha1, data.length);
		Path partial = stagePartial(batch, task, data);
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			assertTrue(batch.promote(task, partial));
			assertEquals(List.of(), batch.flush(), "the held object reached the store");
			assertPublished(layout, sha1, data, cache);
		}
	}

	@Test
	void anEmptyObjectIsPromoted() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		String sha1 = HashUtils.sha1(new byte[0]);
		QueuedDownload task = objectTask(sha1, 0);
		Path partial = batch.preparePartial(task);
		try (FileCache cache = new FileCache(layout.fileCacheFile())) {
			assertTrue(batch.promote(task, partial));
			assertEquals(List.of(), batch.flush(), "the held object reached the store");
			assertPublished(layout, sha1, new byte[0], cache);
		}
	}
}
