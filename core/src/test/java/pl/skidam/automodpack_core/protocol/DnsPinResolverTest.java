package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

/** The resolvers' DoH fan-out: a deadline bounds a blackholed answer without early completion hiding a dissenter. */
class DnsPinResolverTest {
	private static final String FP_A = "a".repeat(64);
	private static final String FP_B = "b".repeat(64);

	private static DnsPinResolver.Attempt pin(String fingerprint) {
		return new DnsPinResolver.Attempt(new DnsPinResolver.Authoritative(fingerprint, null, false), 300);
	}

	private static DnsPinResolver.Attempt unavailable() {
		return new DnsPinResolver.Attempt(new DnsPinResolver.NoPolicy(DnsPinResolver.NoPolicyReason.UNAVAILABLE), 0);
	}

	@Test
	void aSlowDissentingFourthResolverAnsweringBeforeTheDeadlineStillFailsClosed() {
		CompletableFuture<DnsPinResolver.Attempt> dissenting = new CompletableFuture<>();
		DnsPinResolver.Resolver resolver = new DnsPinResolver.Resolver(
				List.of("r1", "r2", "r3", "r4"), (resolverUrl, name, deadline, cancel) -> switch (resolverUrl) {
					case "r1", "r2", "r3" -> CompletableFuture.completedFuture(pin(FP_A));
					case "r4" -> dissenting;
					default -> throw new AssertionError(resolverUrl);
				}, System::currentTimeMillis, Duration.ofSeconds(5));

		CompletableFuture<DnsPinResolver.LookupResult> result = resolver.resolvePinAsync("play.example.com");
		assertFalse(result.isDone(), "three agreeing answers must not complete early while the fourth is unanswered");

		dissenting.complete(pin(FP_B));

		DnsPinResolver.LookupResult combined = result.join();
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, combined).reason(),
				"the fourth answer was inside the deadline, so its disagreement fails closed");
	}

	@Test
	void unansweredResolversMapToUnavailableAtTheShortDeadlineAndCancelTheirBodies() {
		CompletableFuture<DnsPinResolver.Attempt> never = new CompletableFuture<>();
		AtomicReference<HttpClientPool.CancelHandle> cancelled = new AtomicReference<>();
		DnsPinResolver.Resolver resolver = new DnsPinResolver.Resolver(
				List.of("r1", "r2", "r3", "r4"), (resolverUrl, name, deadline, cancel) -> {
					if (resolverUrl.equals("r4")) {
						cancelled.set(cancel);
						return never;
					}
					return CompletableFuture.completedFuture(pin(FP_A));
				}, System::currentTimeMillis, Duration.ofMillis(150));

		long start = System.nanoTime();
		DnsPinResolver.LookupResult answer = resolver.resolvePinAsync("play.example.com").join();
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

		assertEquals(FP_A, assertInstanceOf(DnsPinResolver.Authoritative.class, answer).fingerprint());
		assertTrue(elapsedMillis >= 100, "the fan-out waits for the fourth resolver up to the deadline");
		assertTrue(
				elapsedMillis < 2_000, "a blackholed fourth resolver returns at the short deadline: " + elapsedMillis);
		assertTrue(cancelled.get().cancelled(), "the deadline cancels the still-unanswered resolver transport");
	}

	@Test
	void noAnswerBeforeTheDeadlineFailsClosedWithUnavailableFast() {
		DnsPinResolver.Resolver resolver = new DnsPinResolver.Resolver(
				List.of("r1", "r2", "r3", "r4"), (resolverUrl, name, deadline, cancel) -> new CompletableFuture<>(),
				System::currentTimeMillis, Duration.ofMillis(150));
		long start = System.nanoTime();
		DnsPinResolver.LookupResult answer = resolver.resolvePinAsync("silent.example.com").join();
		long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertEquals(
				DnsPinResolver.NoPolicyReason.UNAVAILABLE,
				assertInstanceOf(DnsPinResolver.NoPolicy.class, answer).reason());
		assertTrue(elapsedMillis >= 100 && elapsedMillis < 2_000, "elapsed " + elapsedMillis + " ms");
	}

	@Test
	void cancellingTheCallerHandleClosesATricklingDohBodyImmediately() throws Exception {
		CountDownLatch firstByte = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "doh-cancel-test");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/slow-doh", exchange -> {
			exchange.getResponseHeaders().set("Content-Type", "application/dns-message");
			exchange.sendResponseHeaders(200, 0);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(0);
				out.flush();
				firstByte.countDown();
				for (int index = 0; index < 200; index++) {
					Thread.sleep(100);
					out.write(0);
					out.flush();
				}
			} catch (IOException | InterruptedException closed) {
				// The cancelled client closes the body, which is the observed outcome.
			} finally {
				exchange.close();
			}
		});
		server.start();
		try {
			HttpClientPool.CancelHandle cancel = new HttpClientPool.CancelHandle();
			CompletableFuture<String> outcome = CompletableFuture.supplyAsync(() -> {
				try {
					HttpClientPool.request(
							"http://127.0.0.1:" + server.getAddress().getPort() + "/slow-doh",
							Map.of("Accept", "application/dns-message"), null, false, Duration.ofSeconds(10), cancel);
					return "completed";
				} catch (IOException failed) {
					return failed.getMessage();
				}
			});
			assertTrue(firstByte.await(5, TimeUnit.SECONDS), "the server must be streaming the body first");
			long start = System.nanoTime();
			cancel.cancel();
			String message = outcome.get(2, TimeUnit.SECONDS);
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertTrue(
					message != null && message.contains("cancelled"),
					"cancelling the handle closes the body and reports a cancelled exchange: " + message);
			assertTrue(elapsedMillis < 2_000, "cancel must not wait out the 10 s exchange deadline: " + elapsedMillis);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void aDoHQueryHonorsTheDeadlineWithoutRetryingForever() throws Exception {
		CountDownLatch held = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "doh-deadline-test");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/blackhole-doh", exchange -> {
			held.countDown();
			try {
				Thread.sleep(10_000);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		server.start();
		try {
			CompletableFuture<DnsPinResolver.Attempt> attempt = DohQuery.http()
					.query(
							"http://127.0.0.1:" + server.getAddress().getPort() + "/blackhole-doh",
							"_automodpack.play.example.com", Duration.ofMillis(200), new HttpClientPool.CancelHandle());
			assertTrue(held.await(5, TimeUnit.SECONDS), "the blackholed resolver received the query");
			long start = System.nanoTime();
			DnsPinResolver.Attempt result = attempt.get(3, TimeUnit.SECONDS);
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertEquals(
					DnsPinResolver.NoPolicyReason.UNAVAILABLE,
					assertInstanceOf(DnsPinResolver.NoPolicy.class, result.result()).reason());
			assertTrue(elapsedMillis < 2_000, "the query deadline cut the blackhole: " + elapsedMillis);
		} finally {
			server.stop(0);
		}
	}
}
