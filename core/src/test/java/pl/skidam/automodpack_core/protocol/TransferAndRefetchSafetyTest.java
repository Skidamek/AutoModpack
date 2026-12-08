package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.net.RateFuse;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The transfer, rate-fuse, and platform-refetch safety properties: self-healing tiles, one roller per window, and refreshed sources. */
class TransferAndRefetchSafetyTest {

	@Test
	void aLegacyPerTileStagingDirectoryIsSetAsideInsteadOfRead(@TempDir Path root) throws Exception {
		long fileSize = 100;
		Path directory = PartialResume.directory(root, HashUtils.sha1("oversized-temp"));
		Files.createDirectories(directory);
		// The old layout's temp: strictly read-only scanning must never truncate it in place, only move the whole
		// directory aside as evidence so the object starts over.
		Files.write(directory.resolve("0" + DurableFiles.TEMPORARY_SUFFIX), new byte[(int) fileSize + 25]);

		PartialResume.Tiles tiles = PartialResume.scan(directory, fileSize);
		assertEquals(0, tiles.present(0), "a legacy artifact is never progress");
		assertEquals(0, tiles.nextByte());
		assertFalse(Files.exists(directory), "the legacy directory is moved aside, not silently rewritten");
		List<Path> evidence = new ArrayList<>();
		try (var asides = Files
				.newDirectoryStream(root, directory.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER + "*")) {
			for (Path aside : asides) evidence.add(aside);
		}
		assertEquals(1, evidence.size(), "the legacy directory survives as one aside entry");
		assertEquals(
				125, Files.size(evidence.get(0).resolve("0" + DurableFiles.TEMPORARY_SUFFIX)),
				"the aside keeps the old bytes untouched");

		Path fresh = PartialResume.directory(root, HashUtils.sha1("oversized-temp"));
		Files.createDirectories(fresh);
		try (OutputStream out = Files.newOutputStream(PartialResume.dataFile(fresh))) {
			out.write(new byte[(int) fileSize]);
		}
		assertTrue(PartialResume.commit(fresh, 0, fileSize), "a fresh data file commits normally after the aside");
		assertTrue(PartialResume.complete(fresh, fileSize));
	}

	@Test
	void concurrentTilesLandAtTheirOwnOffsetsAndCommitIndependently(@TempDir Path root) throws Exception {
		long fileSize = 3L * NetUtils.WIRE_CHUNK_BYTES + 1234;
		byte[] object = new byte[(int) fileSize];
		new SecureRandom().nextBytes(object);
		Path directory = PartialResume.directory(root, HashUtils.sha1(object));
		Files.createDirectories(directory);
		int tiles = (int) ((fileSize - 1) / NetUtils.WIRE_CHUNK_BYTES + 1);
		ExecutorService pool = Executors.newFixedThreadPool(tiles);
		try {
			List<Future<?>> writes = new ArrayList<>(tiles);
			for (int tile = 0; tile < tiles; tile++) {
				long start = tile * (long) NetUtils.WIRE_CHUNK_BYTES;
				long end = Math.min(start + NetUtils.WIRE_CHUNK_BYTES, fileSize);
				writes.add(pool.submit(() -> {
					try (FileChannel channel = LocalFileWriter.channelAt(PartialResume.dataFile(directory), start)) {
						ByteBuffer buffer = ByteBuffer.wrap(object, (int) start, (int) (end - start));
						while (buffer.hasRemaining()) channel.write(buffer);
					}
					PartialResume.commit(directory, start, fileSize);
					return null;
				}));
			}
			for (Future<?> write : writes) write.get(60, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}
		assertTrue(PartialResume.complete(directory, fileSize), "every lane's commit makes its own tile whole");
		Path assembled = root.resolve("assembled");
		assertEquals(HashUtils.sha1(object), PartialResume.assembleHashing(directory, assembled, fileSize));
		assertArrayEquals(
				object, Files.readAllBytes(assembled), "disjoint positional writes never overwrite each other");
	}

	@Test
	void assemblyMovesTheDataFileInsteadOfWritingItAgain(@TempDir Path root) throws Exception {
		byte[] object = new byte[(int) (2L * NetUtils.WIRE_CHUNK_BYTES + 99)];
		new SecureRandom().nextBytes(object);
		Path directory = PartialResume.directory(root, HashUtils.sha1(object));
		try (OutputStream out = PartialResume.writer(directory, object.length, 0)) {
			out.write(object);
		}
		Path data = PartialResume.dataFile(directory);
		Path assembled = root.resolve("assembled");
		assertEquals(HashUtils.sha1(object), PartialResume.assembleHashing(directory, assembled, object.length));
		assertFalse(
				Files.exists(data), "the one data file is moved out of staging, never kept as a second writable name");
		assertArrayEquals(object, Files.readAllBytes(assembled));
		// The staging name is what promotion drops; the published object stays whole.
		PartialResume.deleteTiles(directory, object.length);
		assertArrayEquals(object, Files.readAllBytes(assembled));
	}

	@Test
	void concurrentBytesAndTicksNeverRecordAnEmptyWindow() throws Exception {
		long windowNanos = TimeUnit.SECONDS.toNanos(1);
		// Two rolls for one expired window let the loser drain an empty counter, and an empty window resets the streak
		// instead of counting as a sub-floor one. The streak is private bookkeeping, so it is read directly.
		Field streakField = RateFuse.class.getDeclaredField("subFloorWindows");
		streakField.setAccessible(true);
		int threads = 128;
		int rounds = 200;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			for (int trial = 0; trial < 3; trial++) {
				AtomicLong now = new AtomicLong(1_000_000L);
				// Never trips, so the streak is observed instead of being capped by the one-shot fuse.
				RateFuse fuse = new RateFuse(1_000_000, windowNanos, Integer.MAX_VALUE, now::get, () -> {});
				fuse.onBytes(1); // anchors the first window at the current clock
				for (int round = 1; round <= rounds; round++) {
					now.addAndGet(windowNanos);
					CyclicBarrier together = new CyclicBarrier(threads);
					List<Future<?>> work = new ArrayList<>(threads);
					for (int index = 0; index < threads; index++) {
						boolean bytes = index % 2 == 0;
						work.add(pool.submit(() -> {
							together.await(5, TimeUnit.SECONDS);
							if (bytes) fuse.onBytes(1);
							else fuse.tick();
							return null;
						}));
					}
					for (Future<?> future : work) future.get(5, TimeUnit.SECONDS);
					// Every window is seeded at its start, so exactly one roll may count it and the streak must rise.
					assertEquals(
							round, ((AtomicInteger) streakField.get(fuse)).get(), "trial " + trial + " round " + round
									+ ": a concurrent roll drained an empty window and reset the streak");
					// Seed the next window at the rolled clock, so its roll always has a byte whichever thread wins it.
					fuse.onBytes(1);
				}
			}
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void aMultiFileModrinthVersionResolvesEveryRequestedSha1() throws Exception {
		String shaA = "a".repeat(40);
		String shaB = "b".repeat(40);
		// Both requested hashes name the same version, and the b file comes first: each map entry must match its own key.
		String version = """
				"project_id":"pppp1111","version_number":"1.0.0","status":"listed","files":[
				{"url":"http://cdn.example/b.jar","filename":"b.jar","size":2,"hashes":{"sha1":"%s"}},
				{"url":"http://cdn.example/a.jar","filename":"a.jar","size":1,"hashes":{"sha1":"%s"}}]"""
				.formatted(shaB, shaA);
		String body = "{\"" + shaA + "\":{" + version + "},\"" + shaB + "\":{" + version + "}}";
		try (StubServer server = new StubServer(body)) {
			List<ModrinthAPI> results = ModrinthAPI
					.getModsInfosFromListOfSHA1(server.url("/version_files"), List.of(shaA, shaB));
			assertEquals(2, results.size(), "one answer per requested hash, not one per version");
			ModrinthAPI a = bySha1(results).get(shaA);
			ModrinthAPI b = bySha1(results).get(shaB);
			assertNotNull(a, "the first requested hash keeps its own file");
			assertNotNull(b, "the second requested hash keeps its own file");
			assertEquals("http://cdn.example/a.jar", a.downloadUrl());
			assertEquals("a.jar", a.fileName());
			assertEquals(1L, a.fileSize());
			assertEquals("http://cdn.example/b.jar", b.downloadUrl());
			assertEquals("b.jar", b.fileName());
			assertEquals(2L, b.fileSize());
		}
	}

	@Test
	void anUppercaseTrackedSha1RefetchesAndKeepsOneListingPerProvider(@TempDir Path directory) throws Exception {
		String lowercase = "c".repeat(40);
		String uppercase = lowercase.toUpperCase(Locale.ROOT);
		ModrinthAPI stale = new ModrinthAPI("pid", "http://cdn.example/stale.jar", "0.9", "stale.jar", 10, lowercase);
		ModrinthAPI fresh = new ModrinthAPI("pid", "http://cdn.example/fresh.jar", "1.0", "fresh.jar", 20, lowercase);
		AtomicInteger lookups = new AtomicInteger();
		FetchManager.Lookups answers = new FetchManager.Lookups(
				sha1s -> lookups.getAndIncrement() == 0 ? List.of(stale) : List.of(fresh),
				ids -> Map.of("pid", "a-mod"), hashes -> List.of());
		try (PlatformCache cache = new PlatformCache(directory.resolve("platform-cache.bin"))) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", uppercase, null, "mod")), cache, answers);
			manager.fetchAsync().join();
			assertEquals(
					List.of(new DownloadSource(stale.downloadUrl(), DownloadSource.Provider.MODRINTH)),
					manager.sourcesFor(uppercase));

			assertTrue(
					manager.markDeadPlatformLink(uppercase, null, "mod"),
					"the dead link joins the refetch batch under either hash case");
			assertEquals(
					List.of(new DownloadSource(fresh.downloadUrl(), DownloadSource.Provider.MODRINTH)),
					manager.awaitMetadataRefetch(uppercase),
					"an uppercase tracked sha1 must receive the refreshed source");
			assertTrue(manager.listedOn(uppercase, DownloadSource.Provider.MODRINTH));
			assertEquals(
					1, listingCount(manager, uppercase),
					"a refetch replaces the provider's listing instead of appending a duplicate");
		}
	}

	@Test
	void aRefetchWaiterWhoseSha1IsAlreadyInTheBatchJoinsThatBatch(@TempDir Path directory) throws Exception {
		String shaA = "d".repeat(40);
		String shaB = "e".repeat(40);
		ModrinthAPI staleA = new ModrinthAPI("pa", "http://cdn.example/stale-a.jar", "0.9", "stale-a.jar", 10, shaA);
		ModrinthAPI staleB = new ModrinthAPI("pb", "http://cdn.example/stale-b.jar", "0.9", "stale-b.jar", 10, shaB);
		ModrinthAPI freshA = new ModrinthAPI("pa", "http://cdn.example/fresh-a.jar", "1.0", "fresh-a.jar", 20, shaA);
		ModrinthAPI freshB = new ModrinthAPI("pb", "http://cdn.example/fresh-b.jar", "1.0", "fresh-b.jar", 20, shaB);
		AtomicInteger rounds = new AtomicInteger();
		CountDownLatch batchStarted = new CountDownLatch(1);
		CountDownLatch releaseBatch = new CountDownLatch(1);
		FetchManager.Lookups answers = new FetchManager.Lookups(sha1s -> {
			if (rounds.getAndIncrement() == 0) return List.of(staleA, staleB);
			batchStarted.countDown();
			try {
				releaseBatch.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
			return List.of(freshA, freshB);
		}, ids -> Map.of("pa", "a-mod", "pb", "b-mod"), hashes -> List.of());
		try (PlatformCache cache = new PlatformCache(directory.resolve("platform-cache.bin"))) {
			FetchManager manager = new FetchManager(
					List.of(
							new FetchManager.FetchData("mods/a.jar", shaA, null, "mod"),
							new FetchManager.FetchData("mods/b.jar", shaB, null, "mod")),
					cache, answers);
			manager.fetchAsync().join();
			manager.markDeadPlatformLink(shaA, null, "mods");
			manager.markDeadPlatformLink(shaB, null, "mods");
			ExecutorService pool = Executors.newFixedThreadPool(2);
			try {
				Future<List<DownloadSource>> first = pool.submit(() -> manager.awaitMetadataRefetch(shaA));
				assertTrue(batchStarted.await(5, TimeUnit.SECONDS), "the batched refetch must start");
				Future<List<DownloadSource>> second = pool.submit(() -> manager.awaitMetadataRefetch(shaB));
				Thread.sleep(200); // let the sibling reach the batch join before the answers land
				releaseBatch.countDown();
				assertEquals(
						List.of(new DownloadSource(freshA.downloadUrl(), DownloadSource.Provider.MODRINTH)),
						first.get(5, TimeUnit.SECONDS));
				assertEquals(
						List.of(new DownloadSource(freshB.downloadUrl(), DownloadSource.Provider.MODRINTH)),
						second.get(5, TimeUnit.SECONDS),
						"a waiter whose sha1 the running batch already took must wait for that batch instead of reading the cleared entry");
			} finally {
				pool.shutdownNow();
			}
		}
	}

	private static Map<String, ModrinthAPI> bySha1(List<ModrinthAPI> results) {
		Map<String, ModrinthAPI> bySha1 = new HashMap<>();
		for (ModrinthAPI result : results) bySha1.put(result.SHA1Hash(), result);
		return bySha1;
	}

	/** The provider listings are private bookkeeping; a duplicate is only visible by reading the entry's ledger. */
	private static int listingCount(FetchManager manager, String sha1) throws Exception {
		Field entriesField = FetchManager.class.getDeclaredField("entries");
		entriesField.setAccessible(true);
		Object entry = ((Map<?, ?>) entriesField.get(manager)).get(sha1.toLowerCase(Locale.ROOT));
		assertNotNull(entry, "the tracked entry is keyed by its normalized sha1");
		Field listingsField = entry.getClass().getDeclaredField("listings");
		listingsField.setAccessible(true);
		return ((List<?>) listingsField.get(entry)).size();
	}

	private static final class StubServer implements AutoCloseable {
		private final HttpServer server;

		StubServer(String body) throws IOException {
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/", exchange -> {
				exchange.getRequestBody().readAllBytes();
				exchange.sendResponseHeaders(200, bytes.length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(bytes);
				}
				exchange.close();
			});
			server.start();
		}

		String url(String path) {
			return "http://127.0.0.1:" + server.getAddress().getPort() + path;
		}

		@Override
		public void close() {
			server.stop(0);
		}
	}
}
