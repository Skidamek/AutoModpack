package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.net.DownloadSource;

/** The dead-link refetch path's edge cases: untracked objects, hash case, and the two platform legs. */
class FetchManagerRefetchTest {
	private static final String SHA1 = "a".repeat(40);
	private static final String MURMUR = "12345";

	@Test
	void anUntrackedDeadLinkRefetchesNothing(@TempDir Path directory) throws Exception {
		AtomicInteger lookups = new AtomicInteger();
		FetchManager.Lookups counting = new FetchManager.Lookups(sha1s -> {
			lookups.incrementAndGet();
			return List.of();
		}, ids -> Map.of(), hashes -> {
			lookups.incrementAndGet();
			return List.of();
		});
		try (PlatformCache cache = new PlatformCache(directory)) {
			FetchManager manager = new FetchManager(List.of(), cache, counting);
			manager.markDeadPlatformLink(SHA1, MURMUR, "mods");
			assertEquals(
					List.of(), manager.awaitMetadataRefetch(SHA1), "a manager with no entries has nothing to refetch");
			assertEquals(0, lookups.get(), "an untracked sha1 must not be sent to either platform");
		}
	}

	@Test
	void aPlatformAnswerInAnotherHashCaseStillReachesItsEntry(@TempDir Path directory) throws Exception {
		ModrinthAPI answer = new ModrinthAPI(
				"aaaa1111", "http://cdn.example/a.jar", "1.2.3", "a.jar", 123, SHA1.toUpperCase(Locale.ROOT));
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				sha1s -> List.of(answer), ids -> Map.of("aaaa1111", "a-mod"), hashes -> List.of());
		try (PlatformCache cache = new PlatformCache(directory)) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, lookups);
			manager.fetchAsync().join();
			assertTrue(
					manager.hasListing(SHA1),
					"the platform answer must reach the entry it was requested for despite the hash case");
			assertEquals(
					List.of(new DownloadSource("http://cdn.example/a.jar", DownloadSource.Provider.MODRINTH)),
					manager.sourcesFor(SHA1));
		}
	}

	@Test
	void aDeadLinkRefetchAsksBothPlatformsAtOnce(@TempDir Path directory) throws Exception {
		CyclicBarrier together = new CyclicBarrier(2);
		AtomicBoolean overlapped = new AtomicBoolean();
		FetchManager.Lookups lookups = new FetchManager.Lookups(sha1s -> {
			meetAt(together, overlapped);
			return List.of();
		}, ids -> Map.of(), hashes -> {
			meetAt(together, overlapped);
			return List.of();
		});
		try (PlatformCache cache = new PlatformCache(directory)) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, lookups);
			manager.markDeadPlatformLink(SHA1, MURMUR, "mods");
			manager.awaitMetadataRefetch(SHA1);
			assertTrue(overlapped.get(), "the Modrinth and CurseForge refetches must run in parallel");
		}
	}

	@Test
	void aSecondBatchNeverStrandsAWaitersFirstBatch(@TempDir Path directory) throws Exception {
		String shaA = "a".repeat(40);
		String shaB = "b".repeat(40);
		CountDownLatch firstLookupEntered = new CountDownLatch(1);
		CountDownLatch releaseFirstLookup = new CountDownLatch(1);
		AtomicInteger lookups = new AtomicInteger();
		ModrinthAPI answerA = new ModrinthAPI("proj-a", "http://cdn.example/a.jar", "1.0", "a.jar", 123, shaA);
		FetchManager.Lookups lookupsByHash = new FetchManager.Lookups(sha1s -> {
			if (lookups.incrementAndGet() == 1) {
				firstLookupEntered.countDown();
				awaitLatch(releaseFirstLookup);
				return List.of(answerA);
			}
			return List.of();
		}, ids -> ids.contains("proj-a") ? Map.of("proj-a", "a-mod") : Map.of(), hashes -> List.of());
		try (PlatformCache cache = new PlatformCache(directory)) {
			FetchManager manager = new FetchManager(
					List.of(
							new FetchManager.FetchData("mods/a.jar", shaA, "", "mod"),
							new FetchManager.FetchData("mods/b.jar", shaB, "", "mod")),
					cache, lookupsByHash);

			manager.markDeadPlatformLink(shaA, "", "mods");
			CompletableFuture<List<DownloadSource>> firstBatch = CompletableFuture
					.supplyAsync(() -> manager.awaitMetadataRefetch(shaA));
			assertTrue(firstLookupEntered.await(5, TimeUnit.SECONDS), "the first batch must reach its platform lookup");

			manager.markDeadPlatformLink(shaB, "", "mods");
			CompletableFuture<List<DownloadSource>> secondBatch = CompletableFuture
					.supplyAsync(() -> manager.awaitMetadataRefetch(shaB));
			secondBatch.get(5, TimeUnit.SECONDS);

			// This waiter arrives after the second batch replaced the first in a single-batch tracker, but the first
			// batch is still running. It must join that batch, not read the sources the batch already cleared.
			CountDownLatch lateWaiterStarted = new CountDownLatch(1);
			CompletableFuture<List<DownloadSource>> lateFirstWaiter = CompletableFuture.supplyAsync(() -> {
				lateWaiterStarted.countDown();
				return manager.awaitMetadataRefetch(shaA);
			});
			assertTrue(lateWaiterStarted.await(5, TimeUnit.SECONDS), "the late first-batch waiter must start");
			assertThrows(
					TimeoutException.class, () -> lateFirstWaiter.get(200, TimeUnit.MILLISECONDS),
					"the late waiter must still wait for its own batch");
			releaseFirstLookup.countDown();

			List<DownloadSource> expected = List
					.of(new DownloadSource("http://cdn.example/a.jar", DownloadSource.Provider.MODRINTH));
			assertEquals(expected, firstBatch.get(5, TimeUnit.SECONDS));
			assertEquals(
					expected, lateFirstWaiter.get(5, TimeUnit.SECONDS),
					"the late waiter must receive the first batch's sources");
		} finally {
			releaseFirstLookup.countDown();
		}
	}

	private static void awaitLatch(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Waits for the other leg; a leg that finishes first leaves the barrier broken and the test red. */
	private static void meetAt(CyclicBarrier barrier, AtomicBoolean overlapped) {
		try {
			barrier.await(2, TimeUnit.SECONDS);
			overlapped.set(true);
		} catch (Exception e) {
			// the other leg never arrived, so they did not run in parallel
		}
	}
}
