package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.stream.Stream;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.DownloadSource;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The download seam: the routing policy and its probe, the queue's two orders, the platform and host paths against a real
 * HTTP server, resume and fallback behaviour, object admission and promotion, and the body-length guard. Real bytes,
 * real stores, no mock re-implements a decision.
 */
class DownloadManagerTest {
	private static final long MiB = 1024L * 1024L;
	private static final long SECOND = 1_000_000_000L;

	@TempDir
	Path temporaryDirectory;

	private int layouts;
	private int expected;

	// --- the source policy and its probe ---

	private RoutePolicy policy() {
		return new RoutePolicy();
	}

	private void measure(RoutePolicy policy, String domain, double bytesPerSecond) {
		policy.report(domain, Math.round(bytesPerSecond), SECOND);
	}

	private static QueuedDownload task(String name, long size, List<String> domains) {
		List<DownloadSource> sources = domains.stream().map(domain -> new DownloadSource("https://" + domain + "/file", DownloadSource.Provider.MODRINTH)).toList();
		return new QueuedDownload("a".repeat(40), name, sources, null, null, size, 0, () -> {}, ignored -> {});
	}

	@Test
	void eligibilityIsOneTableOverTheConditionsThatGateTheProbe() {
		RoutePolicy policy = policy();
		QueuedDownload unmeasured = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		assertFalse(policy.worthProbing(unmeasured.domains), "an unmeasured candidate means the source may still be the fast one");

		QueuedDownload slow = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		measure(policy, "cdn.example.com", 100 * 1024);
		assertTrue(policy.worthProbing(slow.domains), "a measured candidate under the bar is the probe's reason to exist");

		measure(policy, "cdn.example.com", 50 * MiB);
		assertFalse(policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains), "a platform at the bar needs no rescue");

		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload dual = task("mod.jar", 8 * MiB, List.of("cdn.example.com", "other.example.com"));
		assertFalse(policy.worthProbing(dual.domains), "a second unmeasured candidate on the same file must be tried before moving traffic off the first");

		measure(policy, "other.example.com", 100 * 1024);
		assertTrue(policy.worthProbing(dual.domains), "every candidate measured and under the bar is the probe's reason to exist");

		measure(policy, RoutePolicy.HOST_DOMAIN, 50 * MiB);
		assertFalse(policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains), "a measured host is decided by verdicts, not by another probe");
	}

	@Test
	void hostBytesAreBookedAgainstTheHostAfterTheAttemptStartFlip() {
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		task.activeDomain = "cdn.example.com";
		assertEquals("cdn.example.com", task.bookedDomain(), "a platform attempt books against the platform");
		task.route = QueuedDownload.Route.HOST;
		assertEquals(RoutePolicy.HOST_DOMAIN, task.bookedDomain(),
				"an attempt the burned-budget fallback moved to the host must book its bytes against the host, or the platform it stopped using reads as faster than it is");
	}

	@Test
	void aProbeFillsTheFarEndAndLeavesThePrefixAlone() throws Exception {
		RoutePolicy policy = policy();
		DataRootResolver.Layout layout = layout();
		QueuedDownload task = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout.stagingDirectory(), task.sha1);
		byte[] served = new byte[(int) NetUtils.WIRE_CHUNK_BYTES];
		AtomicLong requested = new AtomicLong();
		long tileStart = RoutePolicy.takeableTile(directory, task.fileSize);
		assertEquals(4 * MiB, tileStart, "the far end is where the platform has not reached, so neither side sends the same bytes");
		assertEquals(0, PartialResume.nextByte(directory, task.fileSize), "the platform is still at the front of the file");
		var settled = new ArrayBlockingQueue<RoutePolicy.Outcome>(1);
		policy.probe(new StubTransport(served, requested), directory, task, tileStart, settled::offer);
		assertEquals(RoutePolicy.Outcome.MEASURED, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(4 * MiB, requested.get(), "the probe asks for one tile, never the whole file");

		assertEquals(0, PartialResume.nextByte(directory, task.fileSize), "the far end is not a prefix, so the platform still resumes from zero and never sees the probe's bytes");
		assertEquals(served.length, Files.size(PartialResume.sliceFile(directory, tileStart)), "a filled tile takes its real name");
		assertEquals(1, countTiles(directory, task.fileSize), "one tile is whole, the rest are untouched");
		assertEquals(0, RoutePolicy.takeableTile(directory, task.fileSize),
				"the far end is now whole, so the only thing left to take is the last tile the platform has not reached, and it is not in reach of the same probe");
	}

	@Test
	void aHostThatWillNotAnswerEndsProbingWithoutBurningAPlatformAttempt() throws Exception {
		RoutePolicy policy = policy();
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout().stagingDirectory(), task.sha1);
		Files.createDirectories(directory);
		var settled = new ArrayBlockingQueue<RoutePolicy.Outcome>(1);
		policy.probe(new StubTransport(null, new AtomicLong()), directory, task, RoutePolicy.takeableTile(directory, task.fileSize), settled::offer);
		assertEquals(RoutePolicy.Outcome.UNREACHABLE, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(task.fileSize, task.remainingBytes.get(), "a probe is not a download attempt, so the object's own progress never moves and the platform is not charged for host bytes");
	}

	@Test
	void aProbeThatOutranItsObjectIsNotAFaultOfTheHost() throws Exception {
		RoutePolicy policy = policy();
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		Path directory = PartialResume.directory(layout().stagingDirectory(), task.sha1);
		Files.createDirectories(directory);
		Files.delete(directory);
		var settled = new ArrayBlockingQueue<RoutePolicy.Outcome>(1);
		policy.probe(new StubTransport(null, new AtomicLong()), directory, task, 4 * MiB, settled::offer);
		assertEquals(RoutePolicy.Outcome.OBJECT_FINISHED, settled.poll(5, TimeUnit.SECONDS), "a take the object finished under is not the host failing, so probing must continue");
	}

	private record RescueCase(String name, double hostMiB, List<String> domains, List<Double> speeds, List<String> offered, Map<String, Boolean> farFaster) {}

	static Stream<RescueCase> rescueCases() {
		return Stream.of(
				new RescueCase("an adequate domain keeps its traffic at any ratio", 1050, List.of("cdn.example.com"), List.of(100.0), List.of("cdn.example.com"),
						Map.of("cdn.example.com", false)),
				new RescueCase("an inadequate domain is rescued at tenfold", 55, List.of("cdn.example.com"), List.of(5.0), List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"),
						Map.of("cdn.example.com", true)),
				new RescueCase("just below tenfold stays platform-first", 40, List.of("cdn.example.com"), List.of(5.0), List.of("cdn.example.com"), Map.of("cdn.example.com", false)),
				new RescueCase("a task engages only when the host outruns every candidate", 30, List.of("fast-cdn.example.com", "slow-cdn.example.com"), List.of(8.0, 1.0),
						List.of("fast-cdn.example.com", "slow-cdn.example.com"), Map.of("fast-cdn.example.com", false, "slow-cdn.example.com", true)),
				new RescueCase("one adequate candidate keeps the platform first while the broken one reroutes", 1500, List.of("healthy.example.com", "broken.example.com"), List.of(100.0, 1.0),
						List.of("healthy.example.com", "broken.example.com"), Map.of("healthy.example.com", false, "broken.example.com", true)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rescueCases")
	void rescuePolicy(RescueCase c) {
		RoutePolicy policy = policy();
		measure(policy, RoutePolicy.HOST_DOMAIN, c.hostMiB() * MiB);
		for (int index = 0; index < c.domains().size(); index++) measure(policy, c.domains().get(index), c.speeds().get(index) * MiB);
		assertEquals(c.offered(), policy.offer(c.domains()), c.name());
		for (var expectation : c.farFaster().entrySet()) assertEquals(expectation.getValue(), policy.hostFarFaster(expectation.getKey()), c.name() + " " + expectation.getKey());
	}

	// --- the queue's two orders ---

	@Test
	void hostOrderSkipsPlatformOnlyTasksAndDoesNotRedispatchStaleEntries() {
		DownloadQueue queue = new DownloadQueue();
		QueuedDownload platform = queueTask("a".repeat(40), 10, "platform.jar", List.of(new DownloadSource("https://cdn.example/platform.jar", DownloadSource.Provider.MODRINTH)));
		QueuedDownload hostOnly = queueTask("b".repeat(40), 5, "host.jar", List.of());
		queue.enqueue(platform);
		queue.enqueue(hostOnly);

		assertNull(queue.pollHostDispatchable(false));
		assertEquals(hostOnly.sha1, queue.pollHostDispatchable(true).sha1);
		assertNull(queue.pollHostDispatchable(true), "a platform-only task is never handed to the host order");
		assertEquals(platform.sha1, queue.pollDispatchable(task -> true).sha1, "the host-dispatched task's stale main-order entry is skipped");
		assertNull(queue.pollDispatchable(task -> true));
	}

	@Test
	void hostOrderHonoursTheHostAttemptBudget() {
		DownloadQueue queue = new DownloadQueue();
		QueuedDownload task = queueTask("c".repeat(40), 5, "host.jar", List.of());
		task.domainFailures.put(RoutePolicy.HOST_DOMAIN, DownloadManager.MAX_DOWNLOAD_ATTEMPTS);
		queue.enqueue(task);

		assertNull(queue.pollHostDispatchable(true));
		assertNull(queue.pollDispatchable(candidate -> candidate.platformRouteAvailable()));
	}

	private static QueuedDownload queueTask(String hash, long size, String fileName, List<DownloadSource> sources) {
		return new QueuedDownload(hash, fileName, sources, null, "mods", size, 0, () -> {}, category -> {});
	}

	// --- the platform path against the real server ---

	private static HttpServer server;
	private static final byte[] CRAWLING = new byte[8 * 1024 * 1024];
	private static final Map<String, byte[]> CONTENTS = new HashMap<>();
	private static final List<ServedRequest> RESUME_REQUESTS = new CopyOnWriteArrayList<>();
	private static final List<String> HELD_REQUESTS = new CopyOnWriteArrayList<>();
	private static final Map<String, CountDownLatch> HELD_LATCHES = new ConcurrentHashMap<>();
	private static final List<String> PLATFORM_SERVED = new CopyOnWriteArrayList<>();

	private record ServedRequest(String scenario, String range, String userAgent) {}

	@BeforeAll
	static void startServer() throws IOException {
		CONTENTS.put("empty.bin", new byte[0]);
		CONTENTS.put("one-byte.txt", new byte[]{'x'});
		CONTENTS.put("chunk-under.bin", deterministic("chunk-under", 4_194_303));
		CONTENTS.put("chunk-exact.bin", deterministic("chunk-exact", 4_194_304));
		CONTENTS.put("chunk-over.bin", deterministic("chunk-over", 4_194_305));
		CONTENTS.put("multi-chunk.bin", deterministic("multi-chunk", 12_582_912));
		CONTENTS.put("validates-ünïcode.jar", deterministic("unicode", 4096));
		CONTENTS.put("resume.bin", deterministic("resume", 1_048_576));
		CONTENTS.put("held.bin", deterministic("held", 8192));
		CONTENTS.put("blocked-head.bin", deterministic("blocked-head", 16_384));
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "download-test-http");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/good", exchange -> {
			byte[] body = CONTENTS.get(exchange.getRequestURI().getPath().substring("/good/".length()));
			if (body == null) exchange.sendResponseHeaders(404, -1);
			else {
				exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
				if (body.length > 0) try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
			}
			exchange.close();
		});
		server.createContext("/gzipped", exchange -> {
			byte[] body = CONTENTS.get(exchange.getRequestURI().getPath().substring("/gzipped/".length()));
			exchange.getResponseHeaders().set("Content-Encoding", "gzip");
			exchange.sendResponseHeaders(200, 0);
			try (GZIPOutputStream gzip = new GZIPOutputStream(exchange.getResponseBody())) {
				gzip.write(body);
			}
			exchange.close();
		});
		server.createContext("/resume-lab", DownloadManagerTest::serveResumeLab);
		server.createContext("/held", exchange -> {
			String name = exchange.getRequestURI().getPath().substring("/held/".length());
			HELD_REQUESTS.add(name);
			CountDownLatch latch = HELD_LATCHES.get(name);
			if (latch != null) try {
				latch.await();
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
			byte[] body = CONTENTS.get(name);
			exchange.sendResponseHeaders(200, body.length == 0 ? -1 : body.length);
			if (body.length > 0) try (OutputStream out = exchange.getResponseBody()) {
				out.write(body);
			}
			exchange.close();
		});
		server.createContext("/redirect", exchange -> {
			exchange.getResponseHeaders().set("Location", "/good/" + exchange.getRequestURI().getPath().substring("/redirect/".length()));
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		server.createContext("/slow", exchange -> {
			String[] parts = exchange.getRequestURI().getPath().substring("/slow/".length()).split("/");
			PLATFORM_SERVED.add(exchange.getRequestURI().getPath());
			try {
				double speed = Double.parseDouble(parts[0]);
				exchange.sendResponseHeaders(200, CRAWLING.length);
				long perChunk = Math.max(1, (long) (speed / 20));
				long pauseNanos = Math.round(perChunk / speed * 1_000_000_000L);
				try (OutputStream out = exchange.getResponseBody()) {
					for (int written = 0; written < CRAWLING.length; written += perChunk) {
						out.write(CRAWLING, written, (int) Math.min(perChunk, CRAWLING.length - written));
						out.flush();
						if (pauseNanos > 0) Thread.sleep(pauseNanos / 1_000_000L, (int) (pauseNanos % 1_000_000L));
					}
				}
			} catch (IOException | InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		server.createContext("/short", exchange -> {
			byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
			byte[] prefix = new byte[full.length / 2];
			System.arraycopy(full, 0, prefix, 0, prefix.length);
			exchange.sendResponseHeaders(200, prefix.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(prefix);
			}
			exchange.close();
		});
		server.createContext("/endless", exchange -> {
			byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(full);
				while (true) out.write(new byte[8192]);
			} catch (IOException closedByTheClient) {
			}
			exchange.close();
		});
		server.start();
	}

	@AfterAll
	static void stopServer() {
		server.stop(0);
	}

	@BeforeEach
	void clearWireRecords() {
		RESUME_REQUESTS.clear();
		HELD_REQUESTS.clear();
		HELD_LATCHES.clear();
		PLATFORM_SERVED.clear();
	}

	private static void serveResumeLab(HttpExchange exchange) throws IOException {
		byte[] body = CONTENTS.get("resume.bin");
		String range = exchange.getRequestHeaders().getFirst("Range");
		String scenario = exchange.getRequestURI().getPath().substring("/resume-lab/".length());
		RESUME_REQUESTS.add(new ServedRequest(scenario, range, exchange.getRequestHeaders().getFirst("User-Agent")));
		if (range == null) {
			int prefix = "resumable".equals(scenario) ? body.length * 8 / 10 : body.length * 4 / 10;
			exchange.sendResponseHeaders(200, body.length);
			OutputStream out = exchange.getResponseBody();
			out.write(body, 0, prefix);
			out.flush();
			exchange.close();
			return;
		}
		long start = Long.parseLong(range.replace("bytes=", "").replace("-", ""));
		switch (scenario) {
			case "resumable" -> {
				exchange.getResponseHeaders().set("Content-Range", "bytes " + start + "-" + (body.length - 1) + "/" + body.length);
				exchange.sendResponseHeaders(206, body.length - start);
				exchange.getResponseBody().write(body, (int) start, body.length - (int) start);
			}
			case "range-ignored" -> {
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			}
			case "stale" -> exchange.sendResponseHeaders(416, -1);
			default -> throw new IOException("Unknown resume-lab scenario: " + scenario);
		}
		exchange.close();
	}

	private static byte[] deterministic(String seed, int size) {
		byte[] bytes = new byte[size];
		for (int index = 0; index < size; index++) bytes[index] = (byte) (seed.charAt(index % seed.length()) + index);
		return bytes;
	}

	private DataRootResolver.Layout layout() throws IOException {
		return new DataRootResolver.Layout(temporaryDirectory.resolve("data-" + (layouts++)));
	}

	static List<String> platformServedFiles() {
		return List.of("empty.bin", "one-byte.txt", "chunk-under.bin", "chunk-exact.bin", "chunk-over.bin", "multi-chunk.bin", "validates-ünïcode.jar");
	}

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
		List<DownloadSource> original = List.of(new DownloadSource("https://dead.example/old.jar", DownloadSource.Provider.MODRINTH));
		DownloadSource refreshed = new DownloadSource("https://cdn.example/new.jar", DownloadSource.Provider.CURSEFORGE);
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
		QueuedDownload task = new QueuedDownload("a".repeat(40), "mod.jar", original, null, "mods", 1, 0, () -> {}, category -> {});
		task.needsMetadataRefetch = true;

		assertDoesNotThrow(() -> DownloadManager.refreshDeadLinkSources(metadataFetcher, "a".repeat(40), task));
		assertEquals(List.of(refreshed), task.sources);
		assertEquals(List.of("cdn.example"), task.domains);
	}

	@Test
	void gzippedPlatformBodiesDecodeToTheSameBytes() throws Exception {
		Path stored = downloadViaPlatform("gzipped.bin", "chunk-over.bin", "/gzipped/chunk-over.bin", new FakeTransport(null));
		assertArrayEquals(CONTENTS.get("chunk-over.bin"), Files.readAllBytes(stored));
	}

	@Test
	void platformMissFallsBackToTheHostWire() throws Exception {
		byte[] expected = CONTENTS.get("multi-chunk.bin");
		FakeTransport transport = new FakeTransport(expected);
		Path stored = downloadViaPlatform("fallback.bin", "multi-chunk.bin", "/missing/fallback.bin", transport);
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(1, transport.fetches.size(), "the burned budget falls through to exactly one host transfer, whose tiling is the transport's business");
	}

	@Test
	void aHostOnlyTaskSettlesAfterItsHostBudgetBurns() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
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
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		String sha1 = HashUtils.getHash(writeExpected("no-transport.bin", content));
		List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/missing/no-transport.bin", DownloadSource.Provider.MODRINTH));
		manager.download("no-transport.bin", sha1, null, "mods", sources, content.length, () -> {}, category -> {});

		assertTimeoutPreemptively(Duration.ofSeconds(10), manager::joinAll);
		assertEquals(1L, manager.failed(), "a platform-only task with no transport must settle once its budget burns");
		manager.finish();
		cache.close();
		fileCache.close();
	}

	@Test
	void aFailedFlushDoesNotReleaseTheJoinPermitTwice() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		byte[] content = CONTENTS.get("one-byte.txt");
		DownloadManager manager = new DownloadManager(content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/good/one-byte.txt", DownloadSource.Provider.MODRINTH));
		String sha1 = HashUtils.getHash(writeExpected("flush-fails.bin", content));
		manager.download("flush-fails.bin", sha1, null, "mods", sources, content.length, () -> {}, category -> {});

		awaitPermits(manager, 1);
		int before = manager.availablePermits();
		List<Path> held = PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), sha1));
		assertFalse(held.isEmpty(), "the verified object must be held for the batch before the join");
		for (Path file : held) Files.delete(file);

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
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		byte[] smallContent = CONTENTS.get("one-byte.txt");
		byte[] largeContent = CONTENTS.get("multi-chunk.bin");
		byte[] heldContent = CONTENTS.get("held.bin");
		List<String> holderNames = List.of("chunk-under.bin", "chunk-exact.bin", "chunk-over.bin", "held.bin", "resume.bin");
		long totalBytes = holderNames.size() * (long) heldContent.length + smallContent.length + largeContent.length;
		DownloadManager manager = new DownloadManager(totalBytes, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(new FakeTransport(null));
		for (String holder : holderNames) HELD_LATCHES.put(holder, new CountDownLatch(1));
		HELD_LATCHES.put("one-byte.txt", new CountDownLatch(1));
		HELD_LATCHES.put("multi-chunk.bin", new CountDownLatch(1));
		for (String holder : holderNames) enqueuePlatformDownload(manager, holder, CONTENTS.get(holder), "/held/" + holder);
		awaitCount(HELD_REQUESTS, DownloadManager.PLATFORM_WORKERS);
		assertEquals(DownloadManager.PLATFORM_WORKERS, HELD_REQUESTS.size(), "the held downloads must occupy every worker slot before the pair enqueues: " + HELD_REQUESTS);
		enqueuePlatformDownload(manager, "order-small.bin", smallContent, "/held/one-byte.txt");
		enqueuePlatformDownload(manager, "order-large.bin", largeContent, "/held/multi-chunk.bin");
		HELD_LATCHES.get(holderNames.get(0)).countDown();
		awaitHeld("multi-chunk.bin");
		assertFalse(HELD_REQUESTS.contains("one-byte.txt"), "the small queued file must stay parked; the released slot went to the larger one: " + HELD_REQUESTS);
		HELD_LATCHES.values().forEach(CountDownLatch::countDown);
		awaitCount(HELD_REQUESTS, HELD_LATCHES.size());
		manager.joinAll();
		manager.finish();
		cache.close();
		fileCache.close();
		assertArrayEquals(smallContent, Files.readAllBytes(layout.objectFile(HashUtils.getHash(writeExpected("order-small.bin", smallContent)))));
		assertArrayEquals(largeContent, Files.readAllBytes(layout.objectFile(HashUtils.getHash(writeExpected("order-large.bin", largeContent)))));
	}

	@Test
	void aHostServableFileDispatchesWhileThePlatformBlockedHeadWaits() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		byte[] headContent = CONTENTS.get("blocked-head.bin");
		byte[] hostContent = CONTENTS.get("one-byte.txt");
		List<String> holderNames = List.of("chunk-under.bin", "chunk-exact.bin", "chunk-over.bin", "held.bin", "resume.bin");
		long totalBytes = holderNames.size() * (long) CONTENTS.get("held.bin").length + headContent.length + hostContent.length;
		DownloadManager manager = new DownloadManager(totalBytes, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		FakeTransport transport = new FakeTransport(hostContent);
		manager.attachTransport(transport);
		for (String holder : holderNames) HELD_LATCHES.put(holder, new CountDownLatch(1));
		HELD_LATCHES.put("blocked-head.bin", new CountDownLatch(1));
		for (String holder : holderNames) enqueuePlatformDownload(manager, holder, CONTENTS.get(holder), "/held/" + holder);
		awaitCount(HELD_REQUESTS, DownloadManager.PLATFORM_WORKERS);
		assertEquals(DownloadManager.PLATFORM_WORKERS, HELD_REQUESTS.size(), "every worker slot must be parked before the pair enqueues: " + HELD_REQUESTS);
		enqueuePlatformDownload(manager, "blocked-head.bin", headContent, "/held/blocked-head.bin");
		String hostSha1 = HashUtils.getHash(writeExpected("host-served.bin", hostContent));
		manager.download("host-served.bin", hostSha1, null, "mods", List.of(), hostContent.length, () -> {}, category -> {});
		awaitHostFetch(transport, hostSha1);
		assertFalse(HELD_REQUESTS.contains("blocked-head.bin"), "the platform head must still be parked; the host file cannot have freed a worker: " + HELD_REQUESTS);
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
		assertEquals(List.of(sha1), transport.fetches, "the host-servable file must dispatch while the platform-blocked head waits");
	}

	private void enqueuePlatformDownload(DownloadManager manager, String name, byte[] content, String heldPath) throws IOException {
		String sha1 = HashUtils.getHash(writeExpected(name, content));
		List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + heldPath, DownloadSource.Provider.MODRINTH));
		manager.download(name, sha1, null, "mods", sources, content.length, () -> {}, category -> {});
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

	private Path downloadViaPlatform(String name, String contentKey, String serverPath, FakeTransport transport) throws Exception {
		DataRootResolver.Layout layout = layout();
		byte[] content = CONTENTS.get(contentKey);
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(content.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		manager.attachTransport(transport);
		List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + serverPath, DownloadSource.Provider.MODRINTH));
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
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(0, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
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
		Path stored = downloadViaPlatform("resumed.bin", "resume.bin", "/resume-lab/resumable", new FakeTransport(null));
		assertArrayEquals(expected, Files.readAllBytes(stored));
		assertEquals(2, RESUME_REQUESTS.size());
		assertNull(RESUME_REQUESTS.get(0).range(), "the first attempt has no partial, so no Range header");
		assertResumesBehindThePartial(RESUME_REQUESTS.get(1).range(), expected.length * 8 / 10);
		for (ServedRequest served : RESUME_REQUESTS) assertEquals(NetUtils.userAgent(), served.userAgent(), "downloads carry the User-Agent too");
	}

	@Test
	void aRedirectingSourceIsFollowedAndTheFileLandsExact() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		Path stored = downloadViaPlatform("redirected.bin", "resume.bin", "/redirect/resume.bin", new FakeTransport(null));
		assertArrayEquals(expected, Files.readAllBytes(stored));
	}

	@Test
	void aRangeIgnoringServerStillYieldsExactBytesFromZero() throws Exception {
		byte[] expected = CONTENTS.get("resume.bin");
		Path stored = downloadViaPlatform("range-ignored.bin", "resume.bin", "/resume-lab/range-ignored", new FakeTransport(null));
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
		assertTrue(range != null && range.matches("bytes=\\d+-"), "the retry sends a Range header behind its stored partial: " + range);
		long offset = Long.parseLong(range.substring("bytes=".length(), range.length() - 1));
		assertTrue(offset > 0 && offset <= prefixBytes, "the resume offset (" + range + ") stays inside the sent prefix of " + prefixBytes + " bytes");
	}

	@Test
	void aBodyRunningPastTheObjectFailsAtItsEnd() throws Exception {
		DownloadSource source = new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/endless", DownloadSource.Provider.MODRINTH);
		byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
		IOException thrown = assertTimeoutPreemptively(Duration.ofSeconds(10),
				() -> assertThrows(IOException.class, () -> new HttpFileDownloader().download(source, temporaryDirectory.resolve("object-past"), full.length, 0, null, 0, null)));
		assertTrue(thrown.getMessage().contains("ran past"), thrown.getMessage());
	}

	@Test
	void aShorterThanAdvertisedBodyFailsAsARemoteError() throws Exception {
		Path destination = temporaryDirectory.resolve("object-short");
		DownloadSource source = new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/short", DownloadSource.Provider.MODRINTH);
		byte[] full = "the-advertised-object-bytes".getBytes(StandardCharsets.UTF_8);
		IOException thrown = assertThrows(IOException.class, () -> new HttpFileDownloader().download(source, destination, full.length, 0, null, 0, null));
		assertTrue(thrown.getMessage().contains("ended at"), thrown.getMessage());
		assertFalse(PartialResume.complete(destination, full.length), "the short body must not look complete");
	}

	@Test
	void cancellingTheRunAbortsAnInFlightPlatformBody() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		DownloadManager manager = new DownloadManager(CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
		try {
			String path = "/slow/65536/cancel-run";
			List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + path, DownloadSource.Provider.MODRINTH));
			manager.download("cancel-run.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {}, category -> {});
			awaitPlatformServed(path);

			manager.cancelAllAndShutdown();

			// The body trickles at 64 KiB/s over 8 MiB, so only closing it can settle the attempt this fast.
			long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(NetUtils.NETWORK_TIMEOUT_MILLIS / 3L);
			while (manager.failed() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
			assertTrue(manager.failed() >= 1, "cancel must close the in-flight platform body, not leave it running to its request timeout");
		} finally {
			manager.finish();
			cache.close();
			fileCache.close();
		}
	}

	private static void awaitPlatformServed(String path) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!PLATFORM_SERVED.contains(path) && System.nanoTime() < deadline) Thread.sleep(10);
		assertTrue(PLATFORM_SERVED.contains(path), "the platform request must be in flight before the cancel, served were " + PLATFORM_SERVED);
	}

	@Test
	void aCrawlingPlatformReachesTheHostWireWithoutBeingToldTo() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		try {
			DownloadManager manager = new DownloadManager(CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
			HostTransport host = new HostTransport();
			manager.attachTransport(host);
			List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/slow/65536/mod-a", DownloadSource.Provider.MODRINTH));
			manager.download("mod-0.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {}, category -> {});
			awaitRun(manager, "crawl", host);
			assertFalse(host.fetches.isEmpty(), "a platform crawling at 64 KiB/s must hand the run to the host wire, which only the probe can reach: " + host.fetches);
			assertTrue(Files.exists(layout.objectFile(HashUtils.sha1(CRAWLING))), "the run still finished");
			assertTrue(host.tiles.get() > 0, "the host's first fact came from a tile of a file the platform was already sending, not from a second source for it");
		} finally {
			cache.close();
			fileCache.close();
		}
	}

	@Test
	void aPlatformAlreadyDeliveringKeepsEveryByteOnTheAuthorChannel() throws Exception {
		DataRootResolver.Layout layout = layout();
		PlatformCache cache = PlatformCache.open(temporaryDirectory.resolve("platform-cache-" + layouts));
		FileCache fileCache = FileCache.open(layout.fileCacheFile());
		try {
			DownloadManager manager = new DownloadManager(CRAWLING.length, layout, layout.stagingDirectory(), new FetchManager(List.of(), cache), fileCache);
			HostTransport host = new HostTransport();
			manager.attachTransport(host);
			List<DownloadSource> sources = List.of(new DownloadSource("http://127.0.0.1:" + server.getAddress().getPort() + "/slow/67108864/mod-b", DownloadSource.Provider.MODRINTH));
			manager.download("mod.jar", HashUtils.sha1(CRAWLING), null, "mods", sources, CRAWLING.length, () -> {}, category -> {});
			awaitRun(manager, "healthy", host);
			assertTrue(Files.exists(layout.objectFile(HashUtils.sha1(CRAWLING))), "the platform served the file");
			assertTrue(host.fetches.isEmpty(), "a platform above the bar owes the author the whole file, so the host must not be probed at all: " + host.fetches);
		} finally {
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
			fail("the run never settled (" + what + "); host fetches=" + host.fetches + " platform served=" + PLATFORM_SERVED.size());
		}
		manager.finish();
	}

	// --- object admission and promotion ---

	private static byte[] bytes(int size, long seed) {
		byte[] data = new byte[size];
		new Random(seed).nextBytes(data);
		return data;
	}

	private static QueuedDownload objectTask(String sha1, long size) {
		return new QueuedDownload(sha1, sha1 + ".jar", List.of(), null, "mods", size, 0, () -> {}, category -> {});
	}

	private static QueuedDownload objectTask(byte[] data) {
		return objectTask(HashUtils.sha1(data), data.length);
	}

	private static QueuedDownload stage(ObjectBatch batch, byte[] data) throws Exception {
		QueuedDownload task = objectTask(data);
		Path partial = batch.preparePartial(task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data);
		}
		assertTrue(batch.promote(task, partial));
		return task;
	}

	private static List<Path> staged(DataRootResolver.Layout layout) throws Exception {
		if (!Files.isDirectory(layout.stagingDirectory())) return List.of();
		try (Stream<Path> files = Files.walk(layout.stagingDirectory())) {
			return files.filter(Files::isRegularFile).toList();
		}
	}

	@Test
	void heldObjectsStayOutOfTheStoreUntilTheBatchSyncPublishesThem() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		List<byte[]> objects = List.of(bytes(10_000, 1), bytes(NetUtils.WIRE_CHUNK_BYTES, 2), bytes(NetUtils.WIRE_CHUNK_BYTES * 2 + 9, 3), new byte[0]);
		for (byte[] data : objects) {
			QueuedDownload task = stage(batch, data);
			assertNull(task.partialFile, "the batch owns the slice directory once the object is held");
		}
		assertEquals(objects.size(), batch.size());
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
			for (byte[] data : objects) {
				String sha1 = HashUtils.sha1(data);
				assertFalse(Files.exists(layout.objectFile(sha1)), "nothing that reads the store can see an object before its sync");
				assertNull(cache.getHashOrNull(layout.objectFile(sha1)), "no cache record names an object before its sync");
			}
		}

		assertEquals(List.of(), batch.flush());

		assertEquals(0, batch.size());
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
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
		Path tornHeld = PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(torn))).get(0);
		Files.write(tornHeld, new byte[torn.length]);

		ObjectBatch next = new ObjectBatch(layout);
		String tornSha1 = HashUtils.sha1(torn);
		assertFalse(next.adoptHeld(objectTask(tornSha1, torn.length)), "torn held bytes fail their hash and are downloaded again");
		assertFalse(Files.exists(layout.objectFile(tornSha1)), "a torn object never reaches the store");
		assertEquals(List.of(), PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), tornSha1)), "the torn copy is dropped");

		String intactSha1 = HashUtils.sha1(intact);
		assertTrue(next.adoptHeld(objectTask(intactSha1, intact.length)), "intact held bytes still pass their hash and need no download");
		assertFalse(Files.exists(layout.objectFile(intactSha1)), "adoption holds for this run's batch instead of publishing on its own");
		assertEquals(1, next.size());
		assertEquals(List.of(), next.flush());
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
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
		for (byte[] data : List.of(won, lost))
			for (Path held : PartialResume.heldFiles(PartialResume.directory(layout.stagingDirectory(), HashUtils.sha1(data)))) Files.delete(held);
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
		assumeTrue(Runtime.getRuntime().availableProcessors() > 1, "the join fan-out needs a second worker to deliver the interrupt");
		DataRootResolver.Layout layout = layout();
		Thread testThread = Thread.currentThread();
		Map<Path, Integer> attempts = new ConcurrentHashMap<>();
		ObjectBatch batch = new ObjectBatch(layout, layout.stagingDirectory(), (step, path) -> {
			if (step == ObjectBatch.Step.BEFORE_FORCE) attempts.merge(path, 1, Integer::sum);
			if (step == ObjectBatch.Step.FORCED && Thread.currentThread() != testThread) testThread.interrupt();
		}, true);
		Field overlap = ObjectBatch.class.getDeclaredField("overlapForces");
		overlap.setAccessible(true);
		overlap.set(batch, Boolean.TRUE);
		batch.close();
		List<byte[]> objects = List.of(bytes(70_000, 31), bytes(80_000, 32), bytes(90_000, 33), bytes(100_000, 34), bytes(110_000, 35), bytes(120_000, 36));
		for (byte[] data : objects) stage(batch, data);

		try {
			batch.flush();
		} finally {
			Thread.interrupted();
		}

		assertEquals(objects.size(), attempts.size(), "every held object reaches the join force");
		for (Map.Entry<Path, Integer> attempt : attempts.entrySet()) assertEquals(1, attempt.getValue(), "an interrupted fan-out forced " + attempt.getKey() + " again");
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
		}
		assertEquals(0, batch.size(), "nothing unverified is held for the store");
		assertEquals(List.of(), staged(layout));
		assertEquals(List.of(), stagingLeftovers(layout));
	}

	@Test
	void failedForceOrPublicationNeverSeedsAHashRecord() throws Exception {
		for (ObjectBatch.Step failAt : List.of(ObjectBatch.Step.BEFORE_FORCE, ObjectBatch.Step.BEFORE_PUBLISH)) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(temporaryDirectory.resolve("object-fail-" + failAt.name()));
			ObjectBatch batch = new ObjectBatch(layout, (step, path) -> {
				if (step == failAt) {
					try {
						ImmutableFiles.deleteIfExists(path);
					} catch (Exception e) {
						throw new AssertionError(e);
					}
				}
			});
			byte[] content = "one verified object".getBytes(StandardCharsets.UTF_8);
			stage(batch, content);
			assertEquals(1, batch.flush().size());
			assertFalse(Files.exists(layout.objectFile(HashUtils.sha1(content))));
			if (Files.exists(layout.fileCacheFile())) {
				try (var files = Files.walk(layout.fileCacheFile())) {
					assertTrue(files.noneMatch(file -> file.toString().endsWith(".json")), "failed objects have no trusted cache record");
				}
			}
		}
	}

	@Test
	void crashAtEveryBarrierCanOnlyExposeWholeObjects() throws Exception {
		List<byte[]> contents = List.of("one verified object".getBytes(StandardCharsets.UTF_8), "another verified object".getBytes(StandardCharsets.UTF_8));
		List<ObjectBatch.Step> trace = new ArrayList<>();
		DataRootResolver.Layout countLayout = new DataRootResolver.Layout(temporaryDirectory.resolve("object-count"));
		ObjectBatch counted = new ObjectBatch(countLayout, (step, path) -> trace.add(step));
		for (byte[] bytes : contents) stage(counted, bytes);
		assertTrue(counted.flush().isEmpty());
		assertFalse(trace.isEmpty());
		for (int crashAt = 0; crashAt < trace.size(); crashAt++) {
			DataRootResolver.Layout layout = new DataRootResolver.Layout(temporaryDirectory.resolve("object-crash-" + crashAt));
			int stop = crashAt;
			int[] position = {0};
			Set<Path> forced = new HashSet<>();
			Set<Path> directories = new HashSet<>();
			ObjectBatch batch = new ObjectBatch(layout, (step, path) -> {
				if (step == ObjectBatch.Step.FORCED) forced.add(path);
				if (step == ObjectBatch.Step.BEFORE_PUBLISH) assertTrue(forced.contains(path), "no namespace publication before its content barrier");
				if (step == ObjectBatch.Step.DIRECTORY_FORCED) directories.add(path);
				if (step == ObjectBatch.Step.BEFORE_RECORD) assertTrue(directories.contains(path.getParent()), "no trusted record before the namespace barrier");
				if (position[0]++ == stop) throw new Crash();
			});
			for (byte[] bytes : contents) stage(batch, bytes);
			assertThrows(Crash.class, batch::flush, "crash point " + crashAt);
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
			try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
				for (byte[] bytes : contents) {
					assertFalse(restarted.adoptHeld(objectTask(bytes)), "torn held bytes cannot become a trusted object");
					stage(restarted, bytes);
				}
				assertTrue(restarted.flush().isEmpty());
				for (byte[] bytes : contents) assertArrayEquals(bytes, Files.readAllBytes(layout.objectFile(HashUtils.sha1(bytes))));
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
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
			assertTrue(restartedBatch.adoptHeld(objectTask(sha1, data.length)), "durable held bytes need no redownload");
			assertEquals(List.of(), restartedBatch.flush(), "the adopted object reached the store");
			assertPublished(layout, sha1, data, cache);
		}
	}

	private record PromotionCase(int size, long seed, boolean movedTile) {}

	static Stream<PromotionCase> promotionCases() {
		return Stream.of(new PromotionCase(300_000, 1, true), new PromotionCase(NetUtils.WIRE_CHUNK_BYTES, 2, false), new PromotionCase(NetUtils.WIRE_CHUNK_BYTES * 2 + 12_345, 3, false));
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
		Object tileKey = c.movedTile() ? Files.readAttributes(PartialResume.sliceFile(partial, 0), "basic:fileKey").get("fileKey") : null;

		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
			assertTrue(batch.promote(task, partial));
			assertEquals(List.of(), batch.flush(), "the held object reached the store");
			assertPublished(layout, sha1, data, cache);
		}
		if (tileKey != null) assertEquals(tileKey, Files.readAttributes(layout.objectFile(sha1), "basic:fileKey").get("fileKey"), "the store object is the downloaded tile itself, not a second copy of its bytes");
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
			try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
				assertTrue(batch.promote(task, partial), "size " + size);
				assertEquals(List.of(), batch.flush(), "the held object reached the store");
				assertPublished(layout, sha1, data, cache);
			}
		}
	}

	@Test
	void mismatchedBytesAreNeverPublishedAndLeaveNothingBehind() throws Exception {
		DataRootResolver.Layout layout = layout();
		ObjectBatch batch = new ObjectBatch(layout);
		for (int size : new int[]{4096, NetUtils.WIRE_CHUNK_BYTES * 2 + 1}) {
			byte[] advertised = bytes(size, 10 + size);
			byte[] received = advertised.clone();
			received[size - 1] ^= 1;
			String sha1 = HashUtils.sha1(advertised);
			QueuedDownload task = objectTask(sha1, size);
			Path partial = stagePartial(batch, task, received);
			assertFalse(batch.promote(task, partial), "size " + size);
			assertEquals(0, batch.size(), "nothing unverified is held for the store");
			assertEquals(DownloadManager.FailureCategory.REMOTE_SOURCE, task.lastFailureCategory);
			assertFalse(Files.exists(layout.objectFile(sha1)), "unverified bytes never appear under a hash name");
			assertNull(task.partialFile, "a mismatched partial is dropped so the retry starts from zero");
			assertEquals(List.of(), stagingLeftovers(layout));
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
		return Stream.of(new StoreCase(64_000, 20 + 64_000, StoreState.MATCHING), new StoreCase(NetUtils.WIRE_CHUNK_BYTES + 5, 20 + NetUtils.WIRE_CHUNK_BYTES + 5, StoreState.MATCHING),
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
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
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
		try (FileCache cache = FileCache.open(layout.fileCacheFile())) {
			assertTrue(batch.promote(task, partial));
			assertEquals(List.of(), batch.flush(), "the held object reached the store");
			assertPublished(layout, sha1, new byte[0], cache);
		}
	}

	private static Path stagePartial(ObjectBatch batch, QueuedDownload task, byte[] data) throws Exception {
		Path partial = batch.preparePartial(task);
		try (OutputStream out = PartialResume.writer(partial, data.length, 0)) {
			out.write(data);
		}
		assertTrue(PartialResume.complete(partial, data.length));
		return partial;
	}

	private static List<Path> stagingLeftovers(DataRootResolver.Layout layout) throws Exception {
		if (!Files.isDirectory(layout.stagingDirectory())) return List.of();
		try (Stream<Path> files = Files.list(layout.stagingDirectory())) {
			return files.toList();
		}
	}

	private static void assertPublished(DataRootResolver.Layout layout, String sha1, byte[] data, FileCache cache) throws Exception {
		Path object = layout.objectFile(sha1);
		assertArrayEquals(data, Files.readAllBytes(object));
		assertTrue(cache.matchesImmutable(object, data.length, sha1), "the store object carries a cache record for its advertised hash");
		assertEquals(List.of(), stagingLeftovers(layout), "promotion leaves neither the slice directory nor a private temporary behind");
	}

	// --- shared plumbing ---

	private Path writeExpected(String name, byte[] content) throws IOException {
		Path file = temporaryDirectory.resolve("expected-" + (expected++) + "-" + name);
		Files.createDirectories(file.getParent());
		return Files.write(file, content);
	}

	private static long countTiles(Path directory, long fileSize) throws IOException {
		long tiles = 0;
		for (long start = 0; start < fileSize; start += NetUtils.WIRE_CHUNK_BYTES)
			if (Files.isRegularFile(PartialResume.sliceFile(directory, start))) tiles++;
		return tiles;
	}

	/** Answers a bounded take from memory and records how much it was asked for. */
	private static final class StubTransport implements HostTiles {
		private final byte[] served;
		private final AtomicLong requested;

		StubTransport(byte[] served, AtomicLong requested) {
			this.served = served;
			this.requested = requested;
		}

		@Override
		public CompletableFuture<Path> downloadTile(byte[] sha1Hex, Path sliceDirectory, long fileSize, long tileStart, IntConsumer progress) {
			if (served == null) return CompletableFuture.failedFuture(new IOException("no host wire in this test"));
			long length = PartialResume.sliceLength(tileStart, fileSize);
			requested.set(length);
			try {
				Files.createDirectories(sliceDirectory);
				try (OutputStream out = Files.newOutputStream(PartialResume.sliceHostTemp(sliceDirectory, tileStart))) {
					out.write(served, 0, (int) length);
				}
				PartialResume.promoteSlice(sliceDirectory, tileStart, fileSize);
				progress.accept((int) length);
				return CompletableFuture.completedFuture(sliceDirectory);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}
	}

	/** A transport that only records what it was asked for, optionally serving one file's bytes as the host would. */
	private static final class FakeTransport implements PackTransport {
		private final byte[] servedBytes;
		private final List<String> fetches = Collections.synchronizedList(new ArrayList<>());
		private final List<Long> resumeOffsets = Collections.synchronizedList(new ArrayList<>());

		FakeTransport(byte[] servedBytes) {
			this.servedBytes = servedBytes;
		}

		@Override
		public CompletableFuture<Path> downloadObject(byte[] key, Path destination, long fileSize, IntConsumer progress) {
			String fetched = new String(key, StandardCharsets.UTF_8);
			fetches.add(fetched);
			if (servedBytes == null) return CompletableFuture.failedFuture(new IOException("no host wire in this test"));
			try {
				Files.createDirectories(destination);
				long offset = PartialResume.nextByte(destination, fileSize);
				resumeOffsets.add(offset);
				if (offset >= servedBytes.length) return CompletableFuture.completedFuture(destination);
				try (OutputStream out = PartialResume.writer(destination, fileSize, offset)) {
					out.write(servedBytes, (int) offset, servedBytes.length - (int) offset);
				}
				progress.accept(servedBytes.length - (int) offset);
				return CompletableFuture.completedFuture(destination);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(byte[] key, Path destination, long maxBytes, OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("small objects are not part of this test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, PackTransport.DocumentConditional conditional, IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("documents are not part of this test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, PackTransport.DocumentConditional conditional, OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("documents are not part of this test"));
		}

		@Override
		public String windowSummary() {
			return "no window";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {}
	}

	/** Serves objects and tiles out of memory and records both, so a host fetch cannot be guessed rather than observed. */
	private static final class HostTransport implements PackTransport, HostTiles {
		private final List<String> fetches = Collections.synchronizedList(new ArrayList<>());
		private final AtomicInteger tiles = new AtomicInteger();

		@Override
		public CompletableFuture<Path> downloadObject(byte[] key, Path destination, long fileSize, IntConsumer progress) {
			fetches.add(new String(key, StandardCharsets.UTF_8));
			try {
				Files.createDirectories(destination);
				long offset = PartialResume.nextByte(destination, fileSize);
				long total = Math.min(fileSize, CRAWLING.length);
				if (offset >= total) return CompletableFuture.completedFuture(destination);
				try (OutputStream out = PartialResume.writer(destination, fileSize, offset)) {
					out.write(CRAWLING, (int) offset, (int) (total - offset));
				}
				progress.accept((int) (total - offset));
				return CompletableFuture.completedFuture(destination);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<Path> downloadTile(byte[] sha1Hex, Path sliceDirectory, long fileSize, long tileStart, IntConsumer progress) {
			fetches.add(new String(sha1Hex, StandardCharsets.UTF_8));
			tiles.incrementAndGet();
			long length = PartialResume.sliceLength(tileStart, fileSize);
			try {
				Files.createDirectories(sliceDirectory);
				long total = Math.min(fileSize, CRAWLING.length);
				if (tileStart >= total) return CompletableFuture.completedFuture(sliceDirectory);
				try (OutputStream out = Files.newOutputStream(PartialResume.sliceHostTemp(sliceDirectory, tileStart))) {
					out.write(CRAWLING, (int) tileStart, (int) Math.min(length, total - tileStart));
				}
				progress.accept((int) Math.min(length, total - tileStart));
				PartialResume.promoteSlice(sliceDirectory, tileStart, fileSize);
				return CompletableFuture.completedFuture(sliceDirectory);
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(byte[] sha1Hex, Path destination, long maxBytes, OutputStream tap) {
			return downloadObject(sha1Hex, destination, maxBytes, ignored -> {});
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, DocumentConditional conditional, IntConsumer chunkCallback) {
			throw new UnsupportedOperationException();
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(byte[] key, Path destination, DocumentConditional conditional, OutputStream tap) {
			throw new UnsupportedOperationException();
		}

		@Override
		public String windowSummary() {
			return "recording";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {}
	}
}
