package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

class ObjectBatchTest {
	private static final class Crash extends Error {}

	private static final List<byte[]> CONTENTS = List.of("one verified object".getBytes(StandardCharsets.UTF_8), "another verified object".getBytes(StandardCharsets.UTF_8));

	private static byte[] bytes(int size, long seed) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return data;
	}

	private static QueuedDownload task(String sha1, long size) {
		return new QueuedDownload(sha1, sha1 + ".jar", List.of(), null, "mods", size, 0, () -> {}, category -> {});
	}

	private static QueuedDownload task(byte[] data) {
		return task(HashUtils.sha1(data), data.length);
	}

	private static QueuedDownload stage(ObjectPromotion promotion, byte[] data) throws Exception {
		QueuedDownload task = task(data);
		Path partial = promotion.preparePartial(task.sha1, task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data);
		}
		assertTrue(promotion.promote(task.sha1, task, partial));
		return task;
	}

	private static List<Path> staged(DataRootResolver.Layout layout) throws Exception {
		try (Stream<Path> files = Files.walk(layout.stagingDirectory())) {
			return files.filter(Files::isRegularFile).toList();
		}
	}

	@Test
	void heldObjectsStayOutOfTheStoreUntilTheBatchSyncPublishesThem(@TempDir Path root) throws Exception {
		DataRootResolver.Layout layout = new DataRootResolver.Layout(root);
		ObjectBatch batch = new ObjectBatch(layout);
		ObjectPromotion promotion = new ObjectPromotion(layout, layout.stagingDirectory(), batch);
		List<byte[]> objects = List.of(bytes(10_000, 1), bytes(NetUtils.WIRE_CHUNK_BYTES, 2), bytes(NetUtils.WIRE_CHUNK_BYTES * 2 + 9, 3), new byte[0]);
		for (byte[] data : objects) {
			QueuedDownload task = stage(promotion, data);
			assertNull(task.partialFile, "the batch owns the slice directory once the object is held");
		}
		assertEquals(objects.size(), batch.size());
		try (FileCache cache = FileCache.open(layout.fileCacheDirectory())) {
			for (byte[] data : objects) {
				String sha1 = HashUtils.sha1(data);
				assertFalse(Files.exists(layout.objectFile(sha1)), "nothing that reads the store can see an object before its sync");
				assertNull(cache.getHashOrNull(layout.objectFile(sha1)), "no cache record names an object before its sync");
			}
		}

		assertEquals(List.of(), batch.flush());

		assertEquals(0, batch.size());
		try (FileCache cache = FileCache.open(layout.fileCacheDirectory())) {
			for (byte[] data : objects) {
				String sha1 = HashUtils.sha1(data);
				assertArrayEquals(data, Files.readAllBytes(layout.objectFile(sha1)));
				assertTrue(cache.matchesImmutable(layout.objectFile(sha1), data.length, sha1));
			}
		}
		assertEquals(List.of(), staged(layout), "the flush leaves no held file or slice directory behind");
	}

	@Test
	void aCrashBeforeTheBatchSyncLeavesOnlyUntrustedHeldFilesThatAreHashedAgain(@TempDir Path root) throws Exception {
		DataRootResolver.Layout layout = new DataRootResolver.Layout(root);
		byte[] intact = bytes(200_000, 4);
		byte[] torn = bytes(NetUtils.WIRE_CHUNK_BYTES + 1234, 5);
		ObjectPromotion crashed = new ObjectPromotion(layout, layout.stagingDirectory(), new ObjectBatch(layout));
		stage(crashed, intact);
		stage(crashed, torn);
		// The process dies before joinAll flushes. A power cut can keep a held file's name and size but not its bytes.
		Path tornHeld = PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(torn))).get(0);
		Files.write(tornHeld, new byte[torn.length]);

		ObjectBatch next = new ObjectBatch(layout);
		ObjectPromotion rebooted = new ObjectPromotion(layout, layout.stagingDirectory(), next);
		String tornSha1 = HashUtils.sha1(torn);
		assertFalse(rebooted.adoptHeld(tornSha1, task(tornSha1, torn.length)), "torn held bytes fail their hash and are downloaded again");
		assertFalse(Files.exists(layout.objectFile(tornSha1)), "a torn object never reaches the store");
		assertEquals(List.of(), PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), tornSha1)), "the torn copy is dropped");

		String intactSha1 = HashUtils.sha1(intact);
		assertTrue(rebooted.adoptHeld(intactSha1, task(intactSha1, intact.length)), "intact held bytes still pass their hash and need no download");
		assertFalse(Files.exists(layout.objectFile(intactSha1)), "adoption holds for this run's batch instead of publishing on its own");
		assertEquals(1, next.size());
		assertEquals(List.of(), next.flush());
		try (FileCache cache = FileCache.open(layout.fileCacheDirectory())) {
			assertArrayEquals(intact, Files.readAllBytes(layout.objectFile(intactSha1)));
			assertTrue(cache.matchesImmutable(layout.objectFile(intactSha1), intact.length, intactSha1));
		}
		assertFalse(Files.exists(PartialResume.directory(layout.stagingDirectory(), intactSha1)));
		assertEquals(0, next.size());
	}

	@Test
	void adoptionNeverTakesAnObjectThisRunStillHolds(@TempDir Path root) throws Exception {
		DataRootResolver.Layout layout = new DataRootResolver.Layout(root);
		ObjectBatch batch = new ObjectBatch(layout);
		ObjectPromotion promotion = new ObjectPromotion(layout, layout.stagingDirectory(), batch);
		byte[] data = bytes(5_000, 6);
		String sha1 = HashUtils.sha1(data);
		stage(promotion, data);
		assertFalse(promotion.adoptHeld(sha1, task(sha1, data.length)));
		assertEquals(List.of(), batch.flush());
		assertArrayEquals(data, Files.readAllBytes(layout.objectFile(sha1)));
	}

	@Test
	void aHeldObjectLostBeforeTheFlushFailsItsTaskUnlessTheStoreAlreadyHasIt(@TempDir Path root) throws Exception {
		DataRootResolver.Layout layout = new DataRootResolver.Layout(root);
		ObjectBatch batch = new ObjectBatch(layout);
		ObjectPromotion promotion = new ObjectPromotion(layout, layout.stagingDirectory(), batch);
		byte[] won = bytes(7_000, 7);
		byte[] lost = bytes(8_000, 8);
		stage(promotion, won);
		QueuedDownload lostTask = stage(promotion, lost);
		for (byte[] data : List.of(won, lost))
			for (Path held : PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(data)))) Files.delete(held);
		// Another instance published the first object meanwhile; nobody published the second.
		Path wonObject = layout.objectFile(HashUtils.sha1(won));
		Files.createDirectories(wonObject.getParent());
		Files.write(wonObject, won);

		List<QueuedDownload> failed = batch.flush();

		assertEquals(List.of(lostTask), failed);
		// A removed staged file is lost work the next acquisition downloads again, not a condition of the disk.
		assertEquals(DownloadManager.FailureCategory.UNKNOWN, lostTask.lastFailureCategory);
		assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(lost))));
		assertEquals(List.of(), staged(layout));
	}

	@Test
	void aMismatchIsRejectedBeforeAnythingIsHeld(@TempDir Path root) throws Exception {
		DataRootResolver.Layout layout = new DataRootResolver.Layout(root);
		ObjectBatch batch = new ObjectBatch(layout);
		ObjectPromotion promotion = new ObjectPromotion(layout, layout.stagingDirectory(), batch);
		for (int size : new int[]{3_000, NetUtils.WIRE_CHUNK_BYTES + 3}) {
			byte[] advertised = bytes(size, size);
			byte[] received = advertised.clone();
			received[0] ^= 1;
			String sha1 = HashUtils.sha1(advertised);
			QueuedDownload task = task(sha1, size);
			Path partial = promotion.preparePartial(sha1, task);
			try (OutputStream out = PartialResume.writer(partial, size, 0)) {
				out.write(received);
			}
			assertFalse(promotion.promote(sha1, task, partial));
			assertEquals(DownloadManager.FailureCategory.REMOTE_SOURCE, task.lastFailureCategory);
		}
		assertEquals(0, batch.size());
		assertEquals(List.of(), staged(layout));
	}

	@Test
	void failedForceOrPublicationNeverSeedsAHashRecord(@TempDir Path root) throws Exception {
		for (ObjectBatch.Step failAt : List.of(ObjectBatch.Step.BEFORE_FORCE, ObjectBatch.Step.BEFORE_PUBLISH)) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(root.resolve(failAt.name()));
			ObjectBatch batch = new ObjectBatch(layout, (step, path) -> {
				if (step == failAt) {
					try {
						ImmutableFiles.deleteIfExists(path);
					} catch (Exception e) {
						throw new AssertionError(e);
					}
				}
			});
			stage(new ObjectPromotion(layout, layout.stagingDirectory(), batch), CONTENTS.get(0));
			assertEquals(1, batch.flush().size());
			assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(CONTENTS.get(0)))));
			if (Files.exists(layout.fileCacheDirectory())) {
				try (var files = Files.walk(layout.fileCacheDirectory())) {
					assertTrue(files.noneMatch(file -> file.toString().endsWith(".json")), "failed objects have no trusted cache record");
				}
			}
		}
	}

	@Test
	void crashAtEveryBarrierCanOnlyExposeWholeObjects(@TempDir Path root) throws Exception {
		List<ObjectBatch.Step> trace = new ArrayList<>();
		DataRootResolver.Layout countLayout = new DataRootResolver.Layout(root.resolve("count"));
		ObjectBatch counted = new ObjectBatch(countLayout, (step, path) -> trace.add(step));
		ObjectPromotion countedPromotion = new ObjectPromotion(countLayout, countLayout.stagingDirectory(), counted);
		for (byte[] bytes : CONTENTS) stage(countedPromotion, bytes);
		assertTrue(counted.flush().isEmpty());
		assertFalse(trace.isEmpty());
		for (int crashAt = 0; crashAt < trace.size(); crashAt++) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(root.resolve("crash-" + crashAt));
			int stop = crashAt;
			int[] position = {0};
			Set<Path> forced = new HashSet<>();
			Set<Path> directories = new HashSet<>();
			ObjectBatch batch = new ObjectBatch(layout, (step, path) -> {
				if (step == ObjectBatch.Step.FORCED) {
					forced.add(path);
				}
				if (step == ObjectBatch.Step.BEFORE_PUBLISH) assertTrue(forced.contains(path), "no namespace publication before its content barrier");
				if (step == ObjectBatch.Step.DIRECTORY_FORCED) directories.add(path);
				if (step == ObjectBatch.Step.BEFORE_RECORD) assertTrue(directories.contains(path.getParent()), "no trusted record before the namespace barrier");
				if (position[0]++ == stop) throw new Crash();
			});
			ObjectPromotion promotion = new ObjectPromotion(layout, layout.stagingDirectory(), batch);
			for (byte[] bytes : CONTENTS) stage(promotion, bytes);
			assertThrows(Crash.class, batch::flush, "crash point " + crashAt);
			for (byte[] bytes : CONTENTS) {
				Path object = layout.objectFile(HashUtils.sha1(bytes));
				if (Files.exists(object)) assertArrayEquals(bytes, Files.readAllBytes(object));
			}
			// A new process may lose unforced held bytes; held names never answer a CAS lookup. Simulate a torn
			// held copy, then retry acquisition. It must be rehashed or discarded, never treated as verified.
			try (var paths = Files.walk(layout.stagingDirectory())) {
				for (Path file : paths.filter(Files::isRegularFile).toList()) {
					ImmutableFiles.unprotect(file);
					Files.write(file, new byte[(int) Files.size(file)]);
				}
			}
			ObjectBatch restarted = new ObjectBatch(layout);
			ObjectPromotion retry = new ObjectPromotion(layout, layout.stagingDirectory(), restarted);
			try (FileCache cache = FileCache.open(layout.fileCacheDirectory())) {
				for (byte[] bytes : CONTENTS) {
					QueuedDownload task = task(bytes);
					assertFalse(retry.adoptHeld(task.sha1, task), "torn held bytes cannot become a trusted object");
					stage(retry, bytes);
				}
				assertTrue(restarted.flush().isEmpty());
				for (byte[] bytes : CONTENTS) assertArrayEquals(bytes, Files.readAllBytes(layout.objectFile(HashUtils.sha1(bytes))));
			}
		}
	}
}
