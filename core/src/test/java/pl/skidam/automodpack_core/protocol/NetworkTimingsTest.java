package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.utils.Throwables;

class NetworkTimingsTest {

	@Test
	void budgetsStayInTheirDerivedEnvelope() {
		assertTrue(NetworkTimings.TRANSFER_WRITE_STALL_TIMEOUT.compareTo(NetworkTimings.TRANSFER_IDLE_TIMEOUT) > 0);
		Duration directPhases = NetworkTimings.DIRECT_DNS_TIMEOUT.plus(NetworkTimings.CONNECT_TIMEOUT)
				.plus(NetworkTimings.HANDSHAKE_TIMEOUT)
				.plus(NetworkTimings.DOH_DEADLINE);
		assertEquals(directPhases.plus(NetworkTimings.HEAD_SIGNATURE_TIMEOUT), NetworkTimings.PRETRUST_OPEN_TIMEOUT);
		Duration floorHead = Duration
				.ofSeconds(DownloadClient.MAX_SIGNATURE_BYTES / NetworkTimings.TAKE_RATE_FLOOR_BYTES_PER_SECOND);
		assertTrue(
				NetworkTimings.HEAD_SIGNATURE_TIMEOUT.compareTo(floorHead) >= 0,
				"head budget must cover the 64 KiB control document at the slowest supported rate");
		Duration holepunchPhases = NetworkTimings.DIRECT_DNS_TIMEOUT.plus(NetworkTimings.HOLEPUNCH_CONNECT_TIMEOUT)
				.plus(NetworkTimings.HANDSHAKE_TIMEOUT)
				.plus(NetworkTimings.DOH_DEADLINE);
		assertEquals(
				holepunchPhases.plus(NetworkTimings.HEAD_SIGNATURE_TIMEOUT),
				NetworkTimings.HOLEPUNCH_PRETRUST_OPEN_TIMEOUT);
	}

	@Test
	void deadlineTracksMonotonicBudgetElapsedAndPhaseCaps() {
		AtomicLong clock = new AtomicLong(1_000_000_000L);
		Deadline deadline = Deadline.after(Duration.ofSeconds(10), clock::get);
		assertEquals(Duration.ofSeconds(10), deadline.budget());
		assertEquals(Duration.ZERO, deadline.elapsed());
		assertEquals(Duration.ofSeconds(10), deadline.remaining());
		assertFalse(deadline.expired());
		assertEquals(10_000, deadline.remainingMillisClamped());

		clock.addAndGet(TimeUnit.SECONDS.toNanos(4));
		assertEquals(Duration.ofSeconds(6), deadline.remaining());
		assertEquals(Duration.ofSeconds(4), deadline.elapsed());

		Deadline phase = deadline.phase(Duration.ofSeconds(2));
		assertEquals(Duration.ofSeconds(2), phase.budget());
		clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1500));
		assertEquals(500, phase.remainingMillisClamped());
		clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
		assertTrue(phase.expired());
		assertEquals(0L, phase.remainingNanos());
		assertEquals(1, phase.remainingMillisClamped(), "socket timeout must never become zero/infinite");

		Deadline outer = Deadline.after(Duration.ofSeconds(1), clock::get);
		clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(800));
		Deadline capped = outer.phase(Duration.ofSeconds(20));
		assertEquals(Duration.ofMillis(200), capped.budget());
		assertEquals(Duration.ofMillis(200), capped.remaining());
	}

	@Test
	void deadlineRejectsZeroNegativeAndClampsOverflow() {
		AtomicLong clock = new AtomicLong(10L);
		Deadline zero = Deadline.after(Duration.ZERO, clock::get);
		assertTrue(zero.expired());
		assertEquals(0L, zero.remainingNanos());
		assertEquals(1, zero.remainingMillisClamped());
		Deadline negative = Deadline.after(Duration.ofSeconds(-5), clock::get);
		assertTrue(negative.expired());
		assertEquals(0L, negative.remainingNanos());

		Deadline huge = Deadline.after(Duration.ofDays(200_000), clock::get);
		assertEquals(Long.MAX_VALUE, huge.remainingNanos());
		assertFalse(huge.expired());
		assertEquals(Integer.MAX_VALUE, huge.remainingMillisClamped());
	}

	@Test
	void timeoutStillCompletesWhenAbortThrows() throws Exception {
		CompletableFuture<String> never = new CompletableFuture<>();
		CompletableFuture<String> guarded = NetworkDeadlines
				.within(never, Deadline.after(Duration.ZERO), NetworkTimeoutException.Phase.DNS, "peer", () -> {
					throw new IllegalStateException("close failed");
				});
		ExecutionException failure = assertThrows(ExecutionException.class, () -> guarded.get(1, TimeUnit.SECONDS));
		NetworkTimeoutException timeout = assertInstanceOf(NetworkTimeoutException.class, Throwables.unwrap(failure));
		assertEquals(NetworkTimeoutException.Phase.DNS, timeout.phase());
		assertEquals(1, timeout.getSuppressed().length);
		assertEquals("close failed", timeout.getSuppressed()[0].getMessage());
	}

	@Test
	void timeoutExceptionCarriesContextAndKeepsUnreachableClassification() {
		AtomicLong clock = new AtomicLong(50L);
		Deadline deadline = Deadline.after(Duration.ofSeconds(5), clock::get);
		clock.addAndGet(TimeUnit.SECONDS.toNanos(6));
		NetworkTimeoutException timeout = NetworkTimeoutException
				.expired(NetworkTimeoutException.Phase.HEAD_SIGNATURE, "example.test:25565", deadline);
		assertInstanceOf(SocketTimeoutException.class, timeout);
		assertEquals(NetworkTimeoutException.Phase.HEAD_SIGNATURE, timeout.phase());
		assertEquals(Duration.ofSeconds(5), timeout.budget());
		assertEquals(Duration.ofSeconds(6), timeout.elapsed());
		assertEquals("example.test:25565", timeout.peer());
		assertTrue(timeout.getMessage().contains("head signature"));
		assertTrue(timeout.getMessage().contains("5 s"));
		assertTrue(timeout.getMessage().contains("6 s"));
		assertTrue(ManifestFetcher.classify(timeout).serverUnreachable());
	}

	@Test
	void deadlineGuardCompletesOnTimeAndAbortsOnlyOnTimeoutOrCancellation() throws Exception {
		CompletableFuture<String> done = CompletableFuture.completedFuture("ok");
		AtomicBoolean completedAbort = new AtomicBoolean();
		CompletableFuture<String> completed = NetworkDeadlines.within(
				done, Deadline.after(Duration.ofSeconds(1)), NetworkTimeoutException.Phase.DNS, "host",
				() -> completedAbort.set(true));
		assertEquals("ok", completed.get(1, TimeUnit.SECONDS));
		assertFalse(completedAbort.get());

		CompletableFuture<String> never = new CompletableFuture<>();
		AtomicBoolean timedOutAbort = new AtomicBoolean();
		CompletableFuture<String> guarded = NetworkDeadlines.within(
				never, Deadline.after(Duration.ofMillis(80)), NetworkTimeoutException.Phase.DNS, "silent.test",
				() -> timedOutAbort.set(true));
		CompletableFuture<Boolean> abortBeforeVisible = guarded.handle((value, error) -> timedOutAbort.get());
		ExecutionException failure = assertThrows(ExecutionException.class, () -> guarded.get(2, TimeUnit.SECONDS));
		NetworkTimeoutException timeout = assertInstanceOf(NetworkTimeoutException.class, Throwables.unwrap(failure));
		assertEquals(NetworkTimeoutException.Phase.DNS, timeout.phase());
		assertEquals("silent.test", timeout.peer());
		assertTrue(
				timeout.elapsed().toMillis() >= 40,
				"elapsed time must be measured at timeout expiry, not entry: " + timeout.getMessage());
		assertTrue(abortBeforeVisible.get(1, TimeUnit.SECONDS), "abort must run before the timeout is visible");
		never.complete("late");
		assertTrue(guarded.isCompletedExceptionally(), "a late result must not replace the timeout verdict");

		CompletableFuture<String> cancelledWork = new CompletableFuture<>();
		AtomicBoolean cancelAbort = new AtomicBoolean();
		CompletableFuture<String> cancelled = NetworkDeadlines.within(
				cancelledWork, Deadline.after(Duration.ofSeconds(10)), NetworkTimeoutException.Phase.HANDSHAKE, "peer",
				() -> cancelAbort.set(true));
		assertTrue(cancelled.cancel(true));
		assertTrue(cancelAbort.get(), "cancelling the managed future must close the underlying I/O");
	}

	@Test
	void retryAfterTakesSecondsAndEveryHttpDateForm() {
		assertEquals(2000, NetworkTimings.parseRetryAfterMillis("2"));
		assertEquals(15_000, NetworkTimings.parseRetryAfterMillis("3600"));
		assertEquals(-1, NetworkTimings.parseRetryAfterMillis("-1"));
		assertEquals(-1, NetworkTimings.parseRetryAfterMillis("soon"));
		// The three examples of RFC 9110 §5.6.7 name one past instant.
		for (String past : List
				.of("Sun, 06 Nov 1994 08:49:37 GMT", "Sunday, 06-Nov-94 08:49:37 GMT", "Sun Nov  6 08:49:37 1994")) {
			assertEquals(0, NetworkTimings.parseRetryAfterMillis(past), past);
		}
		String soon = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.ENGLISH)
				.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(8));
		long wait = NetworkTimings.parseRetryAfterMillis(soon);
		assertTrue(wait >= 5000 && wait <= 8000, soon + " -> " + wait);
	}
}
