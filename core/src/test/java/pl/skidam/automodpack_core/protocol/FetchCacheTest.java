package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

class FetchCacheTest {

	private static final Function<byte[], String> TEXT = body -> {
		String text = new String(body, StandardCharsets.UTF_8);
		return text.startsWith("ok:") ? text : null;
	};

	private static final Duration WAIT = Duration.ofSeconds(10);

	private HttpServer server;
	private final AtomicInteger requests = new AtomicInteger();
	private final AtomicReference<String> answer = new AtomicReference<>("ok:first");
	private final AtomicInteger trickled = new AtomicInteger();
	private final AtomicBoolean trickling = new AtomicBoolean(true);
	private final CountDownLatch hungUp = new CountDownLatch(1);
	private final AtomicReference<CountDownLatch> gate = new AtomicReference<>(new CountDownLatch(0));

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/feed", exchange -> {
			requests.incrementAndGet();
			try {
				gate.get().await(10, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			String text = answer.get();
			byte[] body = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(text == null ? 404 : 200, body.length == 0 ? -1 : body.length);
			if (body.length > 0) {
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
			}
			exchange.close();
		});
		server.createContext("/trickle", exchange -> {
			trickled.incrementAndGet();
			if (!trickling.get()) {
				byte[] body = "ok:whole".getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(200, body.length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
				return;
			}
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write("ok:".getBytes(StandardCharsets.UTF_8));
				while (true) {
					out.write('o');
					out.flush();
					Thread.sleep(50);
				}
			} catch (IOException | InterruptedException closedByTheClient) {
				hungUp.countDown();
			}
		});
		server.setExecutor(Executors.newCachedThreadPool());
		server.start();
	}

	@AfterEach
	void stopServer() {
		server.stop(0);
	}

	private List<String> urls() {
		return List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/feed");
	}

	@Test
	void aFreshCopyIsServedFromDiskAndAStaleOneIsRefetched(@TempDir Path directory) throws Exception {
		FetchCache cache = new FetchCache(directory);
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		answer.set("ok:second");
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		assertEquals(1, requests.get());

		age(directory);
		assertEquals("ok:second", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		assertEquals(2, requests.get());
	}

	@Test
	void aFailedOrUnusableRefetchKeepsTheOldCopy(@TempDir Path directory) throws Exception {
		FetchCache cache = new FetchCache(directory);
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		age(directory);
		answer.set("garbage");
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		answer.set(null);
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		assertNull(
				new FetchCache(null).get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS),
				"with no copy at all a failure is null");
	}

	@Test
	void aRefetchStillRunningAfterTheWaitYieldsTheOldCopy(@TempDir Path directory) throws Exception {
		FetchCache cache = new FetchCache(directory);
		assertEquals("ok:first", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS));
		age(directory);
		gate.set(new CountDownLatch(1));
		answer.set("ok:second");
		assertEquals("ok:first", cache.get(urls(), TEXT, Duration.ofMillis(200)).get(10, TimeUnit.SECONDS));
		assertNull(new FetchCache(null).get(urls(), TEXT, Duration.ofMillis(200)).get(10, TimeUnit.SECONDS));
		gate.get().countDown();
		assertEquals(
				"ok:second", cache.get(urls(), TEXT, WAIT).get(10, TimeUnit.SECONDS), "the late refetch still lands");
	}

	@Test
	void concurrentRequestsForOneUrlShareOneFetch() throws Exception {
		FetchCache cache = new FetchCache(null);
		gate.set(new CountDownLatch(1));
		CompletableFuture<String> first = cache.get(urls(), TEXT, WAIT);
		CompletableFuture<String> second = cache.get(urls(), TEXT, WAIT);
		gate.get().countDown();
		assertEquals("ok:first", first.get(10, TimeUnit.SECONDS));
		assertEquals("ok:first", second.get(10, TimeUnit.SECONDS));
		assertEquals(1, requests.get());
	}

	@Test
	void concurrentColdCallersParseTheFetchedBodyOnce() throws Exception {
		FetchCache cache = new FetchCache(null);
		AtomicInteger parses = new AtomicInteger();
		CountDownLatch parsing = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Function<byte[], String> counting = body -> {
			parses.incrementAndGet();
			parsing.countDown();
			try {
				release.await(10, TimeUnit.SECONDS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
				return null;
			}
			return TEXT.apply(body);
		};
		CompletableFuture<String> first = cache.get(urls(), counting, WAIT);
		assertTrue(parsing.await(10, TimeUnit.SECONDS), "the one fetch must be the caller that parses");
		List<CompletableFuture<String>> waiters = new ArrayList<>();
		for (int i = 0; i < 7; i++) waiters.add(cache.get(urls(), counting, WAIT));
		release.countDown();
		assertEquals("ok:first", first.get(10, TimeUnit.SECONDS));
		for (CompletableFuture<String> waiter : waiters) assertEquals("ok:first", waiter.get(10, TimeUnit.SECONDS));
		assertEquals(
				1, parses.get(), "waiters return the winner's parsed value instead of parsing the same bytes again");
		assertEquals(1, requests.get());
	}

	/** A body that drips forever ends at the exchange deadline as a refusal, never as the cut body it looks like, unretried, and the next request for the URL starts a fetch of its own. */
	@Test
	void aTricklingBodyEndsAtTheDeadlineAndFreesTheSharedFetch() throws Exception {
		FetchCache cache = new FetchCache(null, Duration.ofMillis(400));
		List<String> trickle = List.of("http://127.0.0.1:" + server.getAddress().getPort() + "/trickle");
		long start = System.nanoTime();
		assertNull(cache.get(trickle, TEXT, Duration.ofMillis(200)).get(10, TimeUnit.SECONDS));
		trickling.set(false);
		String answer = null;
		while (answer == null && System.nanoTime() - start < Duration.ofSeconds(5).toNanos()) {
			answer = cache.get(trickle, TEXT, Duration.ofSeconds(1)).get(10, TimeUnit.SECONDS);
		}
		assertEquals("ok:whole", answer);
		assertEquals(2, trickled.get(), "the dripping body is a verdict, not a retry");
	}

	@Test
	void theFirstUsableAnswerHangsUpOnTheSlowerServer() throws Exception {
		gate.set(new CountDownLatch(1));
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		CompletableFuture<String> answer = new FetchCache(null, Duration.ofMinutes(5))
				.get(List.of(base + "/trickle", base + "/feed"), TEXT, WAIT);
		while (trickled.get() == 0) Thread.sleep(5);
		gate.get().countDown();
		assertEquals("ok:first", answer.get(10, TimeUnit.SECONDS));
		assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the slower download must not run on until its deadline");
	}

	private static void age(Path directory) throws IOException {
		try (var files = Files.list(directory)) {
			for (Path file : files.toList()) {
				Files.setLastModifiedTime(
						file, FileTime.from(Instant.now().minus(NetworkTimings.FETCH_CACHE_MAX_AGE).minusSeconds(60)));
			}
		}
	}
}
