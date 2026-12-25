package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/** The activity tracker's ring, counters and span lifecycle. */
class ActivityTrackerTest extends HttpContractFixtures {
	@Test
	void ringStaysBoundedWhileCountersStayExact() {
		ActivityTracker tracker = new ActivityTracker();
		for (int i = 0; i < 300; i++) tracker.complete(span(tracker, "Steve", "head"), 200, 10);
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of());
		assertEquals(300, snapshot.totalRequests());
		assertEquals(3000, snapshot.totalBytes());
		assertEquals(256, snapshot.recent().size());
		assertEquals(1, snapshot.players().size());
		assertEquals(300, snapshot.players().get(0).requests());
	}

	@Test
	void routineChecksCountButNeverRingAndUnauthorizedSpansStampTheTime() {
		ActivityTracker tracker = new ActivityTracker();
		tracker.complete(span(tracker, "Steve", "head"), 304, 0);
		for (String key : List.of("head.sig", "advertise", "advertise.sig")) {
			tracker.complete(span(tracker, null, key), 200, 8_000);
		}
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of());
		assertEquals(4, snapshot.totalRequests());
		assertTrue(snapshot.recent().isEmpty());
		tracker.complete(span(tracker, null, null), 401, 0);
		snapshot = tracker.snapshot(Map.of());
		assertEquals(1, snapshot.unauthorized());
		assertTrue(snapshot.lastUnauthorizedMillis() > 0);
		assertNull(snapshot.recent().get(0).actor());
		tracker.complete(span(tracker, null, "head.sig"), 404, 0);
		assertEquals(404, tracker.snapshot(Map.of()).recent().get(0).status(), "a failed signature is worth showing");
	}

	@Test
	void inFlightSpansShowProgressAndThenComplete() {
		ActivityTracker tracker = new ActivityTracker();
		ActivityTracker.Span span = span(tracker, "Alex", "a".repeat(40));
		tracker.progress(span, 1024);
		ActivityTracker.Snapshot during = tracker.snapshot(Map.of());
		assertEquals(1, during.inFlight().size());
		assertEquals(1024, during.inFlight().get(0).bytes());
		tracker.complete(span, 206, 4096);
		ActivityTracker.Snapshot after = tracker.snapshot(Map.of());
		assertTrue(after.inFlight().isEmpty());
		assertEquals(1, after.recent().size());
		assertEquals(4096, after.recent().get(0).bytes());
		assertEquals("Alex", after.recent().get(0).actor());
	}

	@Test
	void oneSyncIsOneTransferAndAPauseStartsAnother() {
		AtomicLong now = new AtomicLong(1_000_000);
		ActivityTracker tracker = new ActivityTracker(now::get);
		String sha1 = "a".repeat(40);
		tracker.complete(span(tracker, "Alex", "head"), 200, 500);
		ActivityTracker.Span first = span(tracker, "Alex", sha1);
		now.addAndGet(5_000);
		tracker.progress(first, 1_000);
		assertEquals(sha1.substring(0, 10) + "…", player(tracker).file());
		now.addAndGet(5_000);
		tracker.complete(first, 200, 3_000);
		now.addAndGet(20_000);
		tracker.complete(span(tracker, "Alex", sha1), 206, 100);
		now.addAndGet(31_000);
		tracker.complete(span(tracker, "Alex", sha1), 200, 7);

		ActivityTracker.PlayerStats alex = player(tracker);
		assertEquals(
				List.of(
						new ActivityTracker.Transfer(1_005_000, 1_030_000, 3_100),
						new ActivityTracker.Transfer(1_061_000, 1_061_000, 7)),
				alex.transfers());
		assertEquals(3_107, alex.bytes());
		assertEquals(1_000_000, alex.checkedMillis());
		assertNull(alex.file());
	}

	@Test
	void withoutANameOneAddressIsOnePlayerAndARefusalIsNobody() {
		ActivityTracker tracker = new ActivityTracker();
		for (int port = 1; port <= 3; port++) {
			ActivityTracker.Span span = tracker.start("/10.0.0.1:" + port);
			span.routeKey = "a".repeat(40);
			tracker.complete(span, 200, 10);
		}
		ActivityTracker.Span refused = tracker.start("/10.0.0.2:1");
		refused.routeKey = "a".repeat(40);
		tracker.complete(refused, 401, 0);
		assertNull(player(tracker).name());
		assertEquals(30, player(tracker).bytes());
	}

	@Test
	void speedsKeepTheirPlaceInTimeAndAgeOut() {
		AtomicLong now = new AtomicLong(480_000_000);
		ActivityTracker tracker = new ActivityTracker(now::get);
		tracker.complete(span(tracker, "Alex", "a".repeat(40)), 200, 50_000);
		assertEquals(5_000, tracker.snapshot(Map.of()).speed());
		now.addAndGet(60_000);
		assertEquals(0, tracker.snapshot(Map.of()).speed());
		long[] speeds = tracker.snapshot(Map.of()).speeds().get(ActivityTracker.Range.HALF_HOUR);
		assertEquals(5_000, speeds[speeds.length - 7]);
		assertEquals(5_000, Arrays.stream(speeds).sum());

		now.addAndGet(ActivityTracker.Range.HALF_HOUR.millis() * 3);
		Map<ActivityTracker.Range, long[]> later = tracker.snapshot(Map.of()).speeds();
		assertEquals(0, Arrays.stream(later.get(ActivityTracker.Range.HALF_HOUR)).sum());
		assertEquals(5_000, Arrays.stream(later.get(ActivityTracker.Range.DAY)).sum());
	}

	@Test
	void aClockSteppingBackNeverTurnsADownloadAround() {
		AtomicLong now = new AtomicLong(1_000_000);
		ActivityTracker tracker = new ActivityTracker(now::get);
		ActivityTracker.Span span = span(tracker, "Alex", "a".repeat(40));
		tracker.progress(span, 100);
		now.addAndGet(-15_000);
		tracker.progress(span, 200);
		tracker.complete(span, 200, 300);
		assertEquals(List.of(new ActivityTracker.Transfer(1_000_000, 1_000_000, 300)), player(tracker).transfers());
		assertEquals(1_000_000, player(tracker).lastMillis());
		assertTrue(tracker.snapshot(Map.of()).speed() >= 0);
	}

	@Test
	void aFullMapNeverForgetsARunningDownload() {
		ActivityTracker tracker = new ActivityTracker();
		ActivityTracker.Span running = span(tracker, "Alex", "a".repeat(40));
		for (int i = 0; i < 3000; i++) {
			tracker.progress(running, i + 1);
			tracker.complete(span(tracker, "Guest" + i, "head"), 200, 1);
		}
		List<ActivityTracker.PlayerStats> players = tracker.snapshot(Map.of()).players();
		assertEquals(1024, players.size());
		assertEquals(
				3000,
				players.stream().filter(player -> "Alex".equals(player.name())).findFirst().orElseThrow().bytes());
	}

	private static ActivityTracker.PlayerStats player(ActivityTracker tracker) {
		List<ActivityTracker.PlayerStats> players = tracker.snapshot(Map.of()).players();
		assertEquals(1, players.size());
		return players.get(0);
	}

	@Test
	void droppedSpansCompleteOnceAndResolveNamesAgainstTheGeneration() {
		ActivityTracker tracker = new ActivityTracker();
		String sha1 = "a".repeat(40);
		ActivityTracker.Span dropped = span(tracker, "Steve", sha1);
		tracker.progress(dropped, 2048);
		tracker.complete(dropped, ActivityTracker.STATUS_DROPPED, dropped.bytes());
		tracker.complete(dropped, 500, 10);
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of(sha1, "mods/create.jar"));
		assertEquals(1, snapshot.totalRequests());
		assertEquals(1, snapshot.recent().size());
		assertEquals(0, snapshot.recent().get(0).status());
		assertEquals(2048, snapshot.recent().get(0).bytes());
		assertEquals("mods/create.jar", snapshot.recent().get(0).displayName());
		assertEquals(1, snapshot.players().get(0).requests());
	}
}
