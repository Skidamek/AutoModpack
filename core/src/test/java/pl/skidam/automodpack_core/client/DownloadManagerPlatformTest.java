package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Downloads over a real platform HTTP server: fallback, resume, cancellation and the body-length guard. */
class DownloadManagerPlatformTest extends DownloadManagerFixtures {

	// The crawling platform still measures 64 KiB/s; a shorter window just reports that real rate before the production ten seconds.
	private static final long FAST_SPEED_SAMPLE_WINDOW_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

	@ParameterizedTest
	@MethodSource("platformServedFiles")
	void platformServesAndTheTransportStaysIdle(String name) throws Exception {
		byte[] expected = CONTENTS.get(name);
		FakeTransport transport = new FakeTransport(null);
		Path stored = downloadViaPlatform(name, name, "/good/" + name, transport);
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(List.of(), transport.fetches, "the host wire must stay idle while the platform serves");
	}

	@Test
	void refreshedPlatformMetadataReplacesAnImmutableSourceSnapshot() {
		List<DownloadSource> original = List
				.of(new DownloadSource("https://dead.example/old.jar", DownloadSource.Provider.MODRINTH));
		DownloadSource refreshed = new DownloadSource(
				"https://cdn.example/new.jar", DownloadSource.Provider.CURSEFORGE);
		FetchManager metadataFetcher = new FetchManager(List.of(), null) {
			@Override
			public boolean markDeadPlatformLink(String sha1, String murmur, String fileType) {
				return true;
			}

			@Override
			public List<DownloadSource> awaitMetadataRefetch(String sha1) {
				return List.of(refreshed);
			}
		};
		QueuedDownload task = new QueuedDownload(
				"a".repeat(40), "mod.jar", original, null, "mods", 1, 0, () -> {}, category -> {});
		task.needsMetadataRefetch = true;

		assertDoesNotThrow(() -> DownloadManager.refreshDeadLinkSources(metadataFetcher, "a".repeat(40), task));
		assertEquals(List.of(refreshed), task.sources);
		assertEquals(List.of("cdn.example"), task.domains);
	}

	@Test
	void gzippedPlatformBodiesDecodeToTheSameBytes() throws Exception {
		Path stored = downloadViaPlatform(
				"gzipped.bin", "chunk-over.bin", "/gzipped/chunk-over.bin", new FakeTransport(null));
		assertArrayEquals(CONTENTS.get("chunk-over.bin"), Files.readAllBytes(stored));
	}

	@Test
	void platformMissFallsBackToTheHostWire() throws Exception {
		byte[] expected = CONTENTS.get("multi-chunk.bin");
		FakeTransport transport = new FakeTransport(expected);
		Path stored = downloadViaPlatform("fallback.bin", "multi-chunk.bin", "/missing/fallback.bin", transport);
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(
				1, transport.fetches.size(),
				"the burned budget falls through to exactly one host transfer, whose tiling is the transport's business");
	}

	@Test
	void anErrorInsideATransferFailsTheFileInsteadOfHangingTheRun() throws Exception {
		DownloadManager manager = hostOnlyManager(new FakeTransport(null) {
			@Override
			public CompletableFuture<Path> downloadObject(
					byte[] key,
					Path destination,
					long fileSize,
					IntConsumer progress) {
				throw new StackOverflowError("planted");
			}
		});
		List<DownloadManager.FailureCategory> failures = new CopyOnWriteArrayList<>();
		manager.download("mod.jar", "a".repeat(40), null, "mods", List.of(), 1, () -> {}, failures::add);

		assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll);
		manager.finish();
		assertEquals(List.of(DownloadManager.FailureCategory.UNKNOWN), failures);
	}

	@Test
	void aRunWhoseOwnCallbackBreaksEndsWithTheCause() throws Exception {
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = hostOnlyManager(new FakeTransport(content));
		RuntimeException planted = new IllegalStateException("planted");
		manager.download("one-byte.txt", HashUtils.sha1(content), null, "mods", List.of(), content.length, () -> {
			throw planted;
		}, category -> {});

		IllegalStateException thrown = assertThrows(
				IllegalStateException.class, () -> assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll));
		assertEquals(planted, thrown.getCause());
	}

	private DownloadManager hostOnlyManager(FakeTransport transport) throws IOException {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		DownloadManager manager = new DownloadManager(
				1, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache),
				new FileCache(layout.fileCacheFile()));
		manager.attachTransport(transport);
		return manager;
	}

	@Test
	void aHostOnlyTaskSettlesAfterItsHostBudgetBurns() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		String sha1 = HashUtils.getHash(writeExpected("host-only.bin", content));
		manager.download("host-only.bin", sha1, null, "mods", List.of(), content.length, () -> {}, category -> {});

		assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll);
		assertEquals(1L, manager.failed(), "the task must settle instead of staying queued forever");
		manager.finish();
		cache.close();
		fileCache.close();
	}

	@Test
	void aPlatformOnlyTaskWithoutATransportSettlesWhenItsBudgetBurns() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		String sha1 = HashUtils.getHash(writeExpected("no-transport.bin", content));
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + "/missing/no-transport.bin",
						DownloadSource.Provider.MODRINTH));
		manager.download("no-transport.bin", sha1, null, "mods", sources, content.length, () -> {}, category -> {});

		assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll);
		assertEquals(1L, manager.failed(), "a platform-only task with no transport must settle once its budget burns");
		manager.finish();
		cache.close();
		fileCache.close();
	}

	@Test
	void aDeadLinkOnTheLastRoutableDomainRefetchesItsSourcesInsteadOfGivingUp() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		List<DownloadSource> refreshed = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + "/good/one-byte.txt",
						DownloadSource.Provider.MODRINTH));
		AtomicBoolean refetched = new AtomicBoolean();
		FetchManager metadataFetcher = new FetchManager(List.of(), cache) {
			@Override
			public boolean markDeadPlatformLink(String sha1, String murmur, String fileType) {
				return true;
			}

			@Override
			public List<DownloadSource> awaitMetadataRefetch(String sha1) {
				refetched.set(true);
				return refreshed;
			}
		};
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), metadataFetcher, fileCache);
		List<DownloadManager.FailureCategory> failures = new CopyOnWriteArrayList<>();
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + "/dead-on-second",
						DownloadSource.Provider.MODRINTH));
		String sha1 = HashUtils.getHash(writeExpected("last-retry.bin", content));
		manager.download("last-retry.bin", sha1, null, "mods", sources, content.length, () -> {}, failures::add);

		assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll);
		assertTrue(refetched.get(), "the dead link must be refetched before the task is condemned");
		assertEquals(List.of(), failures, "the refetched source must be tried before the task gives up");
		assertArrayEquals(content, Files.readAllBytes(layout.objectFile(sha1)));
		manager.finish();
		cache.close();
		fileCache.close();
	}

	@Test
	void aFailedFlushDoesNotReleaseTheJoinPermitTwice() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + "/good/one-byte.txt",
						DownloadSource.Provider.MODRINTH));
		String sha1 = HashUtils.getHash(writeExpected("flush-fails.bin", content));
		manager.download("flush-fails.bin", sha1, null, "mods", sources, content.length, () -> {}, category -> {});

		awaitPermits(manager, 1);
		int before = manager.availablePermits();
		List<Path> held = PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), sha1));
		assertFalse(held.isEmpty(), "the verified object must be held for the batch before the join");
		// An SSD store forces and seals the held object in the background, so it may already be read-only here.
		for (Path file : held) assertTrue(ImmutableFiles.deleteIfExists(file));

		manager.joinAll();

		assertEquals(1L, manager.failed(), "the lost held object must fail at the flush");
		assertEquals(before, manager.availablePermits(), "a failed flush must not release a second join permit");
		manager.finish();
		cache.close();
		fileCache.close();
	}

	private static void awaitPermits(DownloadManager manager, int permits) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (manager.availablePermits() < permits && System.nanoTime() < deadline) Thread.sleep(10);
		assertEquals(permits, manager.availablePermits(), "the run must settle before the join");
	}

	@Test
	void dispatchesTheLargestQueuedFileFirstRegardlessOfEnqueueOrder() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] smallContent = CONTENTS.get("one-byte.txt");
		byte[] largeContent = CONTENTS.get("multi-chunk.bin");
		byte[] heldContent = CONTENTS.get("held.bin");
		List<String> holderNames = workerHolders();
		long totalBytes = holderNames.size() * (long) heldContent.length + smallContent.length + largeContent.length;
		DownloadManager manager = new DownloadManager(
				totalBytes, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		for (String holder : holderNames) HELD_LATCHES.put(holder, new CountDownLatch(1));
		HELD_LATCHES.put("one-byte.txt", new CountDownLatch(1));
		HELD_LATCHES.put("multi-chunk.bin", new CountDownLatch(1));
		for (String holder : holderNames) {
			enqueuePlatformDownload(manager, holder, CONTENTS.get(holder), "/held/" + holder);
		}
		awaitCount(HELD_REQUESTS, DownloadManager.PLATFORM_WORKERS);
		assertEquals(
				DownloadManager.PLATFORM_WORKERS, HELD_REQUESTS.size(),
				"the held downloads must occupy every worker slot before the pair enqueues: " + HELD_REQUESTS);
		assertTrue(
				HttpFileDownloader.bodiesInFlight() >= DownloadManager.PLATFORM_WORKERS,
				"the trickle floor divides by every parked body: " + HttpFileDownloader.bodiesInFlight());
		enqueuePlatformDownload(manager, "order-small.bin", smallContent, "/held/one-byte.txt");
		enqueuePlatformDownload(manager, "order-large.bin", largeContent, "/held/multi-chunk.bin");
		HELD_LATCHES.get(holderNames.get(0)).countDown();
		awaitHeld("multi-chunk.bin");
		assertFalse(
				HELD_REQUESTS.contains("one-byte.txt"),
				"the small queued file must stay parked; the released slot went to the larger one: " + HELD_REQUESTS);
		HELD_LATCHES.values().forEach(CountDownLatch::countDown);
		awaitCount(HELD_REQUESTS, HELD_LATCHES.size());
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		assertArrayEquals(
				smallContent, Files.readAllBytes(
						layout.objectFile(HashUtils.getHash(writeExpected("order-small.bin", smallContent)))));
		assertArrayEquals(
				largeContent, Files.readAllBytes(
						layout.objectFile(HashUtils.getHash(writeExpected("order-large.bin", largeContent)))));
	}

	@Test
	void aHostServableFileDispatchesWhileThePlatformBlockedHeadWaits() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		byte[] headContent = CONTENTS.get("blocked-head.bin");
		byte[] hostContent = CONTENTS.get("one-byte.txt");
		List<String> holderNames = workerHolders();
		long totalBytes = holderNames.size() * (long) CONTENTS.get("held.bin").length + headContent.length
				+ hostContent.length;
		DownloadManager manager = new DownloadManager(
				totalBytes, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		FakeTransport transport = new FakeTransport(hostContent);
		manager.attachTransport(transport);
		for (String holder : holderNames) HELD_LATCHES.put(holder, new CountDownLatch(1));
		HELD_LATCHES.put("blocked-head.bin", new CountDownLatch(1));
		for (String holder : holderNames) {
			enqueuePlatformDownload(manager, holder, CONTENTS.get(holder), "/held/" + holder);
		}
		awaitCount(HELD_REQUESTS, DownloadManager.PLATFORM_WORKERS);
		assertEquals(
				DownloadManager.PLATFORM_WORKERS, HELD_REQUESTS.size(),
				"every worker slot must be parked before the pair enqueues: " + HELD_REQUESTS);
		enqueuePlatformDownload(manager, "blocked-head.bin", headContent, "/held/blocked-head.bin");
		String hostSha1 = HashUtils.getHash(writeExpected("host-served.bin", hostContent));
		manager.download(
				"host-served.bin", hostSha1, null, "mods", List.of(), hostContent.length, () -> {}, category -> {});
		awaitHostFetch(transport, hostSha1);
		assertFalse(
				HELD_REQUESTS.contains("blocked-head.bin"),
				"the platform head must still be parked; the host file cannot have freed a worker: " + HELD_REQUESTS);
		HELD_LATCHES.values().forEach(CountDownLatch::countDown);
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		assertArrayEquals(hostContent, Files.readAllBytes(layout.objectFile(hostSha1)));
	}

	private static void awaitHostFetch(FakeTransport transport, String sha1) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		while (transport.fetches.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
		assertEquals(
				List.of(sha1), transport.fetches,
				"the host-servable file must dispatch while the platform-blocked head waits");
	}

	private void enqueuePlatformDownload(DownloadManager manager, String name, byte[] content, String heldPath)
			throws IOException {
		String sha1 = HashUtils.getHash(writeExpected(name, content));
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + heldPath,
						DownloadSource.Provider.MODRINTH));
		manager.download(name, sha1, null, "mods", sources, content.length, () -> {}, category -> {});
	}

	/** One parked file per platform worker, so a test fills every slot whatever the worker count. */
	private static List<String> workerHolders() {
		List<String> names = new ArrayList<>();
		for (int i = 0; i < DownloadManager.PLATFORM_WORKERS; i++) {
			String name = "holder-" + i + ".bin";
			CONTENTS.put(name, deterministic(name, CONTENTS.get("held.bin").length));
			names.add(name);
		}
		return names;
	}

	private static void awaitHeld(String name) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		while (!HELD_REQUESTS.contains(name) && System.nanoTime() < deadline) Thread.sleep(10);
		assertTrue(HELD_REQUESTS.contains(name), name + " must have been dispatched, arrivals were " + HELD_REQUESTS);
	}

	private static void awaitCount(List<String> list, int count) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		while (list.size() < count && System.nanoTime() < deadline) Thread.sleep(10);
	}

	private Path downloadViaPlatform(String name, String contentKey, String serverPath, FakeTransport transport)
			throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] content = CONTENTS.get(contentKey);
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(transport);
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + serverPath,
						DownloadSource.Provider.MODRINTH));
		String sha1 = HashUtils.getHash(writeExpected(name, content));
		manager.download(name, sha1, null, "mods", sources, content.length, () -> {}, category -> {});
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		return layout.objectFile(sha1);
	}

	@Test
	void emptyFileMaterializesWithoutAnySourceOrWire() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(
				0, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		String sha1 = HashUtils.getHash(writeExpected("zero.bin", new byte[0]));
		manager.download("zero.bin", sha1, null, "config", List.of(), 0, () -> {}, category -> {});
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		assertArrayEquals(new byte[0], Files.readAllBytes(layout.objectFile(sha1)));
	}

	@Test
	void anInterruptedPlatformDownloadResumesBehindItsPartial() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		Path stored = downloadViaPlatform(
				"resumed.bin", "resume.bin", "/resume-lab/resumable", new FakeTransport(null));
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(2, RESUME_REQUESTS.size());
		assertNull(RESUME_REQUESTS.get(0).range(), "the first attempt has no partial, so no Range header");
		assertResumesBehindThePartial(RESUME_REQUESTS.get(1).range(), expected.length * 8 / 10);
		assertNotNull(RESUME_REQUESTS.get(0).acceptEncoding(), "a whole-object request still offers compression");
		assertEquals(
				"identity", RESUME_REQUESTS.get(1).acceptEncoding(),
				"a ranged request accepts only identity: no header would allow any coding, and a coded range cannot land at its offset");
		for (ServedRequest served : RESUME_REQUESTS) {
			assertEquals(NetUtils.userAgent(), served.userAgent(), "downloads carry the User-Agent too");
		}
	}

	@Test
	void aRedirectingSourceIsFollowedAndTheFileLandsExact() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		Path stored = downloadViaPlatform(
				"redirected.bin", "resume.bin", "/redirect/resume.bin", new FakeTransport(null));
		assertArrayEquals(expected, Files.readAllBytes(stored));
	}

	@Test
	void aRangeIgnoringServerStillYieldsExactBytesFromZero() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		Path stored = downloadViaPlatform(
				"range-ignored.bin", "resume.bin", "/resume-lab/range-ignored", new FakeTransport(null));
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(2, RESUME_REQUESTS.size());
		assertResumesBehindThePartial(RESUME_REQUESTS.get(1).range(), expected.length * 4 / 10);
	}

	@Test
	void aStalePartialIsDeletedAndTheNextAttemptStartsClean() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		FakeTransport transport = new FakeTransport(expected);
		Path stored = downloadViaPlatform("stale.bin", "resume.bin", "/resume-lab/stale", transport);
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(2, RESUME_REQUESTS.size());
		assertResumesBehindThePartial(RESUME_REQUESTS.get(1).range(), expected.length * 4 / 10);
		assertEquals(List.of(0L), transport.resumeOffsets, "a 416 drops the fill, so the host wire sees no prefix");
	}

	private static void assertResumesBehindThePartial(String range, long prefixBytes) {
		assertTrue(
				range != null && range.matches("bytes=\\d+-"),
				"the retry sends a Range header behind its stored partial: " + range);
		long offset = Long.parseLong(range.substring("bytes=".length(), range.length() - 1));
		assertTrue(
				offset > 0 && offset <= prefixBytes,
				"the resume offset (" + range + ") stays inside the sent prefix of " + prefixBytes + " bytes");
	}

	@ParameterizedTest
	@CsvSource({"coded, is coded gzip", "other-object, does not match the expected object size",
			"cut-short, ends at byte"})
	void aPartialAnswerBreakingTheRangeContractIsRefusedBeforeAnyWrite(String scenario, String reason) {
		byte[] expected = CONTENTS.get("resume.bin");
		Path destination = temporaryDirectory.resolve("bad-partial-" + scenario);
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/bad-partial/" + scenario,
				DownloadSource.Provider.MODRINTH);
		long offset = expected.length / 2;
		IOException thrown = assertThrows(
				IOException.class, () -> new HttpFileDownloader()
						.download(source, destination, expected.length, offset, expected.length, null, 0, null));
		assertTrue(thrown.getMessage().contains(reason), thrown.getMessage());
		assertFalse(Files.exists(PartialResume.dataFile(destination)), "a refused range writes nothing");
	}

	@Test
	void anUpdatedJarIsRebuiltFromItsInstalledVersionOverRanges() throws Exception {
		byte[] older = jar(1, 0);
		byte[] newer = jar(1, 20);
		CONTENTS.put("rebuilt-1.1.jar", newer);
		Path stored = downloadWithBase("rebuilt-1.1.jar", "/ranges/rebuilt-1.1.jar", older);
		assertArrayEquals(newer, Files.readAllBytes(stored));
		assertTrue(
				RANGE_SERVED_BYTES.get() < newer.length / 4,
				"20 of 300 entries changed, so the wire carries a fraction: " + RANGE_SERVED_BYTES.get());
		assertTrue(
				RANGE_REQUESTS.stream().filter(range -> range != null).allMatch(range -> range.startsWith("bytes=")),
				RANGE_REQUESTS::toString);
		assertEquals(
				1L, RANGE_REQUESTS.stream().filter(DownloadManagerPlatformTest::isCountedByCdn).count(),
				"one plain GET counts the update, and no fallback or body range counts a second time: "
						+ RANGE_REQUESTS);
		assertTrue(RANGE_REQUESTS.contains(null), "the counted request carries no Range header: " + RANGE_REQUESTS);
		assertTrue(
				RANGE_REQUESTS.stream().filter(range -> range != null).allMatch(range -> !range.startsWith("bytes=0-")),
				"the staged first byte keeps later ranges from starting at byte 0: " + RANGE_REQUESTS);
	}

	@Test
	void aCurseForgeRebuildUsesTheSameOneCountedRequest() throws Exception {
		byte[] newer = jar(3, 20);
		CONTENTS.put("rebuilt-cf-1.1.jar", newer);
		Path stored = downloadWithBase(
				"rebuilt-cf-1.1.jar", "/ranges/rebuilt-cf-1.1.jar", jar(3, 0), DownloadSource.Provider.CURSEFORGE);
		assertArrayEquals(newer, Files.readAllBytes(stored));
		assertEquals(
				1L, RANGE_REQUESTS.stream().filter(DownloadManagerPlatformTest::isCountedByCdn).count(),
				"CurseForge gets the same single counted request as Modrinth: " + RANGE_REQUESTS);
		assertTrue(RANGE_REQUESTS.contains(null), "the counted request carries no Range header: " + RANGE_REQUESTS);
	}

	/** Current Modrinth counts only a plain GET with no Range header. */
	private static boolean isCountedByCdn(String range) {
		return range == null;
	}

	@Test
	void aHostIgnoringRangeStillYieldsTheExactJarWhole() throws Exception {
		byte[] newer = jar(2, 20);
		CONTENTS.put("ignored-1.1.jar", newer);
		Path stored = downloadWithBase("ignored-1.1.jar", "/ranges-ignored/ignored-1.1.jar", jar(2, 0));
		assertArrayEquals(newer, Files.readAllBytes(stored));
		assertEquals(
				3, RANGE_REQUESTS.size(),
				"one counted plain GET, one refused tail probe, then one ranged resume behind byte 0: "
						+ RANGE_REQUESTS);
		assertTrue(RANGE_REQUESTS.contains(null), "the counted request carries no Range header: " + RANGE_REQUESTS);
		assertEquals(
				1L, RANGE_REQUESTS.stream().filter(DownloadManagerPlatformTest::isCountedByCdn).count(),
				"the fallback must not count the author again: " + RANGE_REQUESTS);
		assertTrue(
				RANGE_REQUESTS.stream().filter(range -> range != null).allMatch(range -> !range.startsWith("bytes=0-")),
				"no later request may start a range at byte 0: " + RANGE_REQUESTS);
	}

	@Test
	void concurrentRebuildsNeverOpenMoreThanTheStreamBudget() throws Exception {
		byte[] body = deterministic("budget", 4096);
		AtomicInteger open = new AtomicInteger();
		AtomicInteger peak = new AtomicInteger();
		server.createContext("/budget", exchange -> {
			peak.accumulateAndGet(open.incrementAndGet(), Math::max);
			try {
				Thread.sleep(100);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
			String[] bounds = exchange.getRequestHeaders().getFirst("Range").substring("bytes=".length()).split("-");
			int start = Integer.parseInt(bounds[0]);
			int end = Integer.parseInt(bounds[1]);
			exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + body.length);
			open.decrementAndGet();
			exchange.sendResponseHeaders(206, end - start + 1);
			exchange.getResponseBody().write(body, start, end - start + 1);
			exchange.close();
		});
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/budget", DownloadSource.Provider.MODRINTH);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			// Six rebuilds at full width want 96 streams at once, past the budget.
			List<Future<Path>> rebuilds = new ArrayList<>();
			for (int r = 0; r < 6; r++) {
				Path file = temporaryDirectory.resolve("budget-" + r);
				List<long[]> ranges = new ArrayList<>();
				for (int i = 0; i < HttpFileDownloader.RANGE_PARALLELISM * 2; i++) {
					ranges.add(new long[]{i * 64L, i * 64L + 64});
				}
				rebuilds.add(pool.submit(() -> {
					new HttpFileDownloader().fetchRanges(
							source, file, body.length, ranges, null, null, pool,
							new HttpFileDownloader.RangeState(new AtomicBoolean(true), null));
					return file;
				}));
			}
			for (Future<Path> rebuild : rebuilds) {
				assertArrayEquals(
						Arrays.copyOf(body, HttpFileDownloader.RANGE_PARALLELISM * 2 * 64),
						Files.readAllBytes(rebuild.get()));
			}
		} finally {
			pool.shutdownNow();
			server.removeContext("/budget");
		}
		assertTrue(peak.get() <= HttpFileDownloader.MAX_PLATFORM_STREAMS, "peak streams " + peak.get());
		assertTrue(
				peak.get() > HttpFileDownloader.RANGE_PARALLELISM, "the rebuilds ran in parallel, peak " + peak.get());
	}

	@Test
	void etagDriftFailsRangeFetchAndStrongEtagPopulatesIfRange() throws Exception {
		byte[] body = deterministic("etag-drift", 4096);
		AtomicInteger calls = new AtomicInteger();
		List<String> seenIfRanges = new CopyOnWriteArrayList<>();
		server.createContext("/etag-drift", exchange -> {
			int n = calls.incrementAndGet();
			String ifRange = exchange.getRequestHeaders().getFirst("If-Range");
			if (ifRange != null) seenIfRanges.add(ifRange);
			String[] bounds = exchange.getRequestHeaders().getFirst("Range").substring("bytes=".length()).split("-");
			int start = Integer.parseInt(bounds[0]);
			int end = Integer.parseInt(bounds[1]);
			// Accept uppercase BYTES unit per RFC 9110 §14.1.1 too.
			exchange.getResponseHeaders().set("Content-Range", "BYTES " + start + "-" + end + "/" + body.length);
			exchange.getResponseHeaders().set("ETag", n == 1 ? "\"v1\"" : "\"v2\"");
			exchange.sendResponseHeaders(206, end - start + 1);
			exchange.getResponseBody().write(body, start, end - start + 1);
			exchange.close();
		});
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/etag-drift", DownloadSource.Provider.MODRINTH);
		ExecutorService pool = Executors.newSingleThreadExecutor();
		try {
			HttpFileDownloader downloader = new HttpFileDownloader();
			HttpFileDownloader.RangeState state = new HttpFileDownloader.RangeState(new AtomicBoolean(true), null);
			Path file = temporaryDirectory.resolve("etag-drift.bin");
			downloader.fetchRanges(source, file, body.length, List.of(new long[]{0, 64}), null, null, pool, state);
			IOException drift = assertThrows(
					IOException.class, () -> downloader.fetchRanges(
							source, file, body.length, List.of(new long[]{64, 128}), null, null, pool, state));
			assertTrue(drift.getMessage().contains("ETag drifted"), drift::getMessage);
			assertEquals(
					List.of("\"v1\""), seenIfRanges,
					"second wave must send If-Range with the first wave's strong ETag");
		} finally {
			pool.shutdownNow();
			server.removeContext("/etag-drift");
		}
	}

	@Test
	void throttledPlatformResponseCarriesClampedRetryAfter() throws Exception {
		server.createContext("/throttled-429", exchange -> {
			exchange.getResponseHeaders().set("Retry-After", "99999");
			exchange.sendResponseHeaders(429, -1);
			exchange.close();
		});
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/throttled-429",
				DownloadSource.Provider.MODRINTH);
		try {
			Path staging = temporaryDirectory.resolve("throttled-staging");
			Files.createDirectories(staging);
			HttpStatusException thrown = assertThrows(
					HttpStatusException.class,
					() -> new HttpFileDownloader().download(source, staging, 64, 0, 64, null, 0, null));
			assertEquals(HttpStatusException.Verdict.THROTTLED, thrown.verdict());
			assertEquals(NetworkTimings.NETWORK_TIMEOUT.toMillis(), thrown.retryAfterMillis());
		} finally {
			server.removeContext("/throttled-429");
		}
	}

	@Test
	void rescueCancellationDuringCountOnceThrowsReroutedAttempt() throws Exception {
		CountDownLatch bodyOpen = new CountDownLatch(1);
		CountDownLatch releaseServer = new CountDownLatch(1);
		server.createContext("/slow-count", exchange -> {
			String range = exchange.getRequestHeaders().getFirst("Range");
			if (range == null) {
				exchange.sendResponseHeaders(200, 128);
				exchange.getResponseBody().flush();
				bodyOpen.countDown();
				try {
					releaseServer.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
				exchange.close();
				return;
			}
			byte[] data = deterministic("slow-count", 128);
			String[] bounds = range.substring("bytes=".length()).split("-");
			int start = Integer.parseInt(bounds[0]);
			int end = Integer.parseInt(bounds[1]);
			exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + end + "/" + data.length);
			exchange.sendResponseHeaders(206, end - start + 1);
			exchange.getResponseBody().write(data, start, end - start + 1);
			exchange.close();
		});
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/slow-count", DownloadSource.Provider.MODRINTH);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			HttpFileDownloader downloader = new HttpFileDownloader();
			HttpFileDownloader.AttemptControl control = new HttpFileDownloader.AttemptControl();
			HttpFileDownloader.RangeState state = new HttpFileDownloader.RangeState(new AtomicBoolean(false), null);
			Path file = temporaryDirectory.resolve("slow-count.bin");
			Future<?> run = pool.submit(() -> {
				assertThrows(
						HttpFileDownloader.ReroutedAttemptException.class, () -> downloader.fetchRanges(
								source, file, 128, List.of(new long[]{64, 128}), null, control, pool, state));
				return null;
			});
			assertTrue(bodyOpen.await(5, TimeUnit.SECONDS), "counted GET should have opened");
			control.cancel();
			run.get(5, TimeUnit.SECONDS);
		} finally {
			releaseServer.countDown();
			pool.shutdownNow();
			server.removeContext("/slow-count");
		}
	}

	@Test
	void interruptDuringRangeFetchDrainsWorkersBeforeReturning() throws Exception {
		CountDownLatch rangeOpen = new CountDownLatch(1);
		CountDownLatch releaseServer = new CountDownLatch(1);
		server.createContext("/slow-range", exchange -> {
			exchange.getResponseHeaders().set("Content-Range", "bytes 0-63/128");
			exchange.sendResponseHeaders(206, 64);
			exchange.getResponseBody().write(new byte[16]);
			exchange.getResponseBody().flush();
			rangeOpen.countDown();
			try {
				releaseServer.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/slow-range", DownloadSource.Provider.MODRINTH);
		ExecutorService pool = Executors.newCachedThreadPool();
		try {
			HttpFileDownloader downloader = new HttpFileDownloader();
			HttpFileDownloader.AttemptControl control = new HttpFileDownloader.AttemptControl();
			HttpFileDownloader.RangeState state = new HttpFileDownloader.RangeState(new AtomicBoolean(true), null);
			Path file = temporaryDirectory.resolve("slow-range.bin");
			AtomicBoolean interrupted = new AtomicBoolean();
			Thread caller = new Thread(() -> {
				try {
					downloader.fetchRanges(source, file, 128, List.of(new long[]{0, 64}), null, control, pool, state);
				} catch (InterruptedException e) {
					interrupted.set(true);
				} catch (IOException ignored) {
					// Not expected on interrupt.
				}
			});
			caller.start();
			assertTrue(rangeOpen.await(5, TimeUnit.SECONDS), "range body should have opened");
			caller.interrupt();
			caller.join(5_000);
			assertFalse(caller.isAlive(), "interrupted fetchRanges must cancel bodies and return promptly");
			assertTrue(interrupted.get(), "fetchRanges must propagate InterruptedException");
			assertTrue(control.cancelled(), "control must be cancelled so worker streams close");
			Files.deleteIfExists(file);
		} finally {
			releaseServer.countDown();
			pool.shutdownNow();
			server.removeContext("/slow-range");
		}
	}

	@Test
	void aLargeNonDeltaPlatformObjectStripesOverFourMiBTilesWithOneCountedGet() throws Exception {
		byte[] big = deterministic("striped-16m", (int) PlatformAttempts.PLATFORM_STRIPE_MIN_BYTES);
		CONTENTS.put("striped-16m.bin", big);
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(
				big.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		List<DownloadSource> sources = List.of(
				new DownloadSource(
						"http://127.0.0.1:" + server.getAddress().getPort() + "/ranges/striped-16m.bin",
						DownloadSource.Provider.MODRINTH));
		String sha1 = HashUtils.getHash(writeExpected("striped-16m.bin", big));
		manager.enqueueOnly("striped-16m.bin", sha1, null, "mods", sources, big.length, null, () -> {}, category -> {});
		manager.startQueued();
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		assertArrayEquals(big, Files.readAllBytes(layout.objectFile(sha1)));
		assertEquals(
				1L, RANGE_REQUESTS.stream().filter(DownloadManagerPlatformTest::isCountedByCdn).count(),
				"striping must send exactly one counted plain GET: " + RANGE_REQUESTS);
		assertEquals(
				4L, RANGE_REQUESTS.stream().filter(range -> range != null).count(),
				"16 MiB should stripe across four 4 MiB tiles: " + RANGE_REQUESTS);
		assertTrue(
				RANGE_REQUESTS.stream().filter(range -> range != null).allMatch(range -> !range.startsWith("bytes=0-")),
				"no striped tile may start at byte 0: " + RANGE_REQUESTS);
	}

	@Test
	void aTileResumedInTheMiddleIsFinishedByTheStripeThatResumedIt() throws Exception {
		byte[] big = deterministic("resumed-16m", (int) PlatformAttempts.PLATFORM_STRIPE_MIN_BYTES);
		CONTENTS.put("resumed-16m.bin", big);
		DataRootResolver.Layout layout = layout();
		String sha1 = HashUtils.getHash(writeExpected("resumed-16m.bin", big));
		Path partial = PartialResume.directory(layout.stagingDirectory(), sha1);
		int tile = (int) NetUtils.WIRE_CHUNK_BYTES;
		try (OutputStream out = PartialResume.writer(partial, big.length, tile)) {
			out.write(big, tile, 1000);
		}
		assertEquals(1000, PartialResume.present(partial, tile, big.length));
		try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
				FileCache fileCache = new FileCache(layout.fileCacheFile())) {
			DownloadManager manager = new DownloadManager(
					big.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
			manager.attachTransport(new FakeTransport(null));
			List<DownloadSource> sources = List.of(
					new DownloadSource(
							"http://127.0.0.1:" + server.getAddress().getPort() + "/ranges/resumed-16m.bin",
							DownloadSource.Provider.MODRINTH));
			manager.enqueueOnly("resumed-16m.bin", sha1, null, "mods", sources, big.length, null, () -> {}, c -> {});
			manager.startQueued();
			manager.joinAll();
			manager.finish();
		}
		assertArrayEquals(big, Files.readAllBytes(layout.objectFile(sha1)));
		assertEquals(
				4L, RANGE_REQUESTS.stream().filter(range -> range != null).count(),
				"the resumed tile must not be asked for twice: " + RANGE_REQUESTS);
	}

	@Test
	void aFailedCountedGetLeavesNoHoleAtByteZero() throws Exception {
		byte[] body = deterministic("hole", 4096);
		HttpServer refusing = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		ExecutorService pool = Executors.newFixedThreadPool(4);
		refusing.setExecutor(pool);
		refusing.createContext("/", exchange -> {
			try (exchange) {
				if (exchange.getRequestHeaders().getFirst("Range") == null) {
					exchange.sendResponseHeaders(500, -1);
					return;
				}
				exchange.getResponseHeaders().add("Content-Range", "bytes 1-4095/4096");
				exchange.sendResponseHeaders(206, body.length - 1);
				exchange.getResponseBody().write(body, 1, body.length - 1);
			}
		});
		refusing.start();
		try {
			Path partial = PartialResume.directory(layout().stagingDirectory(), HashUtils.sha1(body));
			Files.createDirectories(partial);
			DownloadSource source = new DownloadSource(
					"http://127.0.0.1:" + refusing.getAddress().getPort() + "/hole", DownloadSource.Provider.MODRINTH);
			var state = new HttpFileDownloader.RangeState(new AtomicBoolean(false), partial);
			assertThrows(
					IOException.class,
					() -> new HttpFileDownloader().fetchRanges(
							source, PartialResume.dataFile(partial), body.length, List.of(new long[]{0, body.length}),
							null, null, pool, state));
			assertEquals(0, PartialResume.nextByte(partial, body.length), "a missing byte 0 must be fetched again");
		} finally {
			refusing.stop(0);
			pool.shutdownNow();
		}
	}

	private Path downloadWithBase(String name, String serverPath, byte[] base) throws Exception {
		return downloadWithBase(name, serverPath, base, DownloadSource.Provider.MODRINTH);
	}

	private Path downloadWithBase(String name, String serverPath, byte[] base, DownloadSource.Provider provider)
			throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] content = CONTENTS.get(name);
		Path baseFile = temporaryDirectory.resolve("base-" + name);
		Files.write(baseFile, base);
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(
				content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		List<DownloadSource> sources = List
				.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + serverPath, provider));
		String sha1 = HashUtils.getHash(writeExpected(name, content));
		manager.enqueueOnly(name, sha1, null, "mods", sources, content.length, baseFile, () -> {}, category -> {});
		manager.startQueued();
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		return layout.objectFile(sha1);
	}

	/** A 300-entry jar of incompressible 8 KiB entries (about 2.4 MiB); {@code changed} entries differ per seed version. */
	private static byte[] jar(int seed, int changed) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (int i = 0; i < 300; i++) {
				zip.putNextEntry(new ZipEntry("pkg/Entry" + i + ".class"));
				byte[] entry = new byte[8192];
				new Random(seed * 1000L + i + (i % 15 == 0 && i / 15 < changed ? 500 : 0)).nextBytes(entry);
				zip.write(entry);
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}

	@Test
	void aBodyRunningPastTheObjectFailsAtItsEnd() throws Exception {
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/endless", DownloadSource.Provider.MODRINTH);
		byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
		IOException thrown = assertTimeoutPreemptively(
				Duration.ofSeconds(10),
				() -> assertThrows(
						IOException.class,
						() -> new HttpFileDownloader().download(
								source, temporaryDirectory.resolve("object-past"), full.length, 0, full.length, null, 0,
								null)));
		assertTrue(thrown.getMessage().contains("ran past"), thrown.getMessage());
	}

	@Test
	void aShorterThanAdvertisedBodyFailsAsARemoteError() throws Exception {
		Path destination = temporaryDirectory.resolve("object-short");
		DownloadSource source = new DownloadSource(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/short", DownloadSource.Provider.MODRINTH);
		byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
		IOException thrown = assertThrows(
				IOException.class, () -> new HttpFileDownloader()
						.download(source, destination, full.length, 0, full.length, null, 0, null));
		assertTrue(thrown.getMessage().contains("ended at"), thrown.getMessage());
		assertFalse(PartialResume.complete(destination, full.length), "the short body must not look complete");
	}

	@Test
	void cancellingTheRunAbortsAnInFlightPlatformBody() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(
				CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		try {
			String path = "/slow/65536/cancel-run";
			List<DownloadSource> sources = List.of(
					new DownloadSource(
							"http://127.0.0.1:" + server.getAddress().getPort() + path,
							DownloadSource.Provider.MODRINTH));
			manager.download(
					"cancel-run.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {},
					category -> {});
			awaitPlatformServed(path);

			manager.cancelAllAndShutdown();

			// The body trickles at 64 KiB/s over 8 MiB, so only closing it can settle the attempt this fast.
			long deadline = System.nanoTime()
					+ TimeUnit.MILLISECONDS.toNanos(NetworkTimings.NETWORK_TIMEOUT_MILLIS / 3L);
			while (manager.failed() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
			assertTrue(
					manager.failed() >= 1,
					"cancel must close the in-flight platform body, not leave it running to its request timeout");
		} finally {
			manager.finish();
			cache.close();
			fileCache.close();
		}
	}

	private static void awaitPlatformServed(String path) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!PLATFORM_SERVED.contains(path) && System.nanoTime() < deadline) Thread.sleep(10);
		assertTrue(
				PLATFORM_SERVED.contains(path),
				"the platform request must be in flight before the cancel, served were " + PLATFORM_SERVED);
	}

	@Test
	void aCrawlingPlatformReachesTheHostWireWithoutBeingToldTo() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		try {
			DownloadManager manager = new DownloadManager(
					CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache,
					FAST_SPEED_SAMPLE_WINDOW_NANOS);
			HostTransport host = new HostTransport();
			manager.attachTransport(host);
			List<DownloadSource> sources = List.of(
					new DownloadSource(
							"http://127.0.0.1:" + server.getAddress().getPort() + "/slow/65536/mod-a",
							DownloadSource.Provider.MODRINTH));
			manager.download(
					"mod-0.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {},
					category -> {});
			awaitRun(manager, "crawl", host);
			assertFalse(
					host.fetches.isEmpty(),
					"a platform crawling at 64 KiB/s must hand the run to the host wire, which only the probe can reach: "
							+ host.fetches);
			assertTrue(Files.exists(layout.objectFile(HashUtils.sha1(CRAWLING))), "the run still finished");
			assertTrue(
					host.tiles.get() > 0,
					"the host's first fact came from a tile of a file the platform was already sending, not from a second source for it");
		} finally {
			cache.close();
			fileCache.close();
		}
	}

	@Test
	void aPlatformAlreadyDeliveringKeepsEveryByteOnTheAuthorChannel() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		try {
			DownloadManager manager = new DownloadManager(
					CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
			HostTransport host = new HostTransport();
			manager.attachTransport(host);
			List<DownloadSource> sources = List.of(
					new DownloadSource(
							"http://127.0.0.1:" + server.getAddress().getPort() + "/slow/67108864/mod-b",
							DownloadSource.Provider.MODRINTH));
			manager.download(
					"mod.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {},
					category -> {});
			awaitRun(manager, "healthy", host);
			assertTrue(Files.exists(layout.objectFile(HashUtils.sha1(CRAWLING))), "the platform served the file");
			assertTrue(
					host.fetches.isEmpty(),
					"a platform above the bar owes the author the whole file, so the host must not be probed at all: "
							+ host.fetches);
		} finally {
			cache.close();
			fileCache.close();
		}
	}

	@Test
	void aFailingPlatformDomainRoutesLaterFilesDirectlyToHost() throws Exception {
		AtomicInteger platformHits = new AtomicInteger();
		HttpServer broken = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		broken.createContext("/fail/", exchange -> {
			platformHits.incrementAndGet();
			exchange.sendResponseHeaders(500, -1);
			exchange.close();
		});
		broken.start();
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = new FileCache(layout.fileCacheFile());
		try {
			int total = 24;
			byte[][] payloads = new byte[total][];
			String[] hashes = new String[total];
			long totalBytes = 0;
			for (int i = 0; i < total; i++) {
				payloads[i] = ("payload-" + i + "-" + "x".repeat(64)).getBytes(StandardCharsets.UTF_8);
				hashes[i] = HashUtils.sha1(payloads[i]);
				totalBytes += payloads[i].length;
			}
			DownloadManager manager = new DownloadManager(
					totalBytes, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
			FakeTransport transport = new FakeTransport(null) {
				@Override
				public CompletableFuture<Path> downloadObject(
						byte[] key,
						Path destination,
						long fileSize,
						IntConsumer progress) {
					String sha1 = new String(key, StandardCharsets.UTF_8);
					fetches.add(sha1);
					for (int i = 0; i < total; i++) {
						if (hashes[i].equals(sha1)) {
							try {
								Files.write(PartialResume.dataFile(destination), payloads[i]);
								progress.accept(payloads[i].length);
								return CompletableFuture.completedFuture(destination);
							} catch (IOException e) {
								return CompletableFuture.failedFuture(e);
							}
						}
					}
					return CompletableFuture.failedFuture(new IOException("unknown " + sha1));
				}
			};
			manager.attachTransport(transport);
			for (int i = 0; i < total; i++) {
				List<DownloadSource> sources = List.of(
						new DownloadSource(
								"http://127.0.0.1:" + broken.getAddress().getPort() + "/fail/" + i,
								DownloadSource.Provider.MODRINTH));
				manager.enqueueOnly(
						"mod-" + i + ".jar", hashes[i], null, "mods", sources, payloads[i].length, () -> {},
						category -> {});
			}
			manager.startQueued();
			assertTimeoutPreemptively(Duration.ofSeconds(15), manager::joinAll);
			manager.finish();
			assertEquals(total, manager.acquired(), "every file must land via the host");
			assertEquals(0L, manager.failed(), "no file should fail once the host takes over");
			assertTrue(
					platformHits.get() < total * DownloadManager.MAX_DOWNLOAD_ATTEMPTS,
					"once the domain trips consecutive failures, remaining files must skip it instead of burning "
							+ (total * DownloadManager.MAX_DOWNLOAD_ATTEMPTS) + " attempts (saw " + platformHits.get()
							+ ")");
		} finally {
			broken.stop(0);
			cache.close();
			fileCache.close();
		}
	}

	private static void awaitRun(DownloadManager manager, String what, HostTransport host) throws Exception {
		CompletableFuture<Void> settled = CompletableFuture.runAsync(() -> {
			try {
				manager.joinAll();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		});
		try {
			settled.get(30, TimeUnit.SECONDS);
		} catch (TimeoutException timeout) {
			fail(
					"the run never settled (" + what + "); host fetches=" + host.fetches + " platform served="
							+ PLATFORM_SERVED.size());
		}
		manager.finish();
	}
}
