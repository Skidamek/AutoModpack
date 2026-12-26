package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.client.RoutePolicy.QueuedFile;

class DownloadSchedulerTest {

	private static final long MB = 1024L * 1024L;
	private static final long KB = 1024L;
	private static final long SECOND = 1_000_000_000L;

	@Test
	void sendsTheFileToTheMeasuredFastSource() {
		RoutePolicy policy = new RoutePolicy();
		policy.report("fast.example.com", 10 * MB, SECOND, 1);
		policy.report("slow.example.com", MB, SECOND, 1);
		QueuedFile file = new QueuedFile(100 * MB, List.of("slow.example.com", "fast.example.com"));
		assertEquals("fast.example.com", policy.chooseDomain(file, Map.of()));
	}

	@Test
	void turnsAwayASourceOnceItsBacklogCatchesUp() {
		RoutePolicy policy = new RoutePolicy();
		policy.report("fast.example.com", 10 * MB, SECOND, 1);
		policy.report("slow.example.com", MB, SECOND, 1);
		QueuedFile file = new QueuedFile(10 * MB, List.of("fast.example.com", "slow.example.com"));
		assertEquals("fast.example.com", policy.chooseDomain(file, Map.of()));
		assertEquals("slow.example.com", policy.chooseDomain(file, Map.of("fast.example.com", 500 * MB)));
	}

	@Test
	void seedsUnknownSourcesOptimisticallyAndConvergesOnSamples() {
		RoutePolicy policy = new RoutePolicy();
		QueuedFile file = new QueuedFile(100 * MB, List.of("tortoise.example.com", "hare.example.com"));
		// Both unknown: equal optimistic seeds, so the caller's preference order decides.
		assertEquals("tortoise.example.com", policy.chooseDomain(file, Map.of()));
		// Measurements split them: tortoise converges towards its real slow speed while hare keeps the optimistic seed.
		policy.report("tortoise.example.com", MB, SECOND, 1);
		assertEquals("hare.example.com", policy.chooseDomain(file, Map.of()));
	}

	@Test
	void ignoresAbsurdSamplesInsteadOfRecordingInfiniteSpeed() {
		RoutePolicy policy = new RoutePolicy();
		policy.report("a.example.com", 10 * MB, SECOND, 1);
		policy.report("b.example.com", 20 * MB, SECOND, 1);
		policy.report("c.example.com", MB, 0, 1);
		// If the zero-duration sample were recorded as infinite speed, c would win despite being listed last.
		QueuedFile file = new QueuedFile(100 * MB, List.of("a.example.com", "b.example.com", "c.example.com"));
		assertEquals("b.example.com", policy.chooseDomain(file, Map.of()));
	}

	@Test
	void returnsNullForAFileWithoutCandidateDomains() {
		RoutePolicy policy = new RoutePolicy();
		assertNull(policy.chooseDomain(new QueuedFile(MB, List.of()), Map.of()));
	}

	@Test
	void theFirstMeasurementIsTheEstimateSoARatioIsNeverSeedDecided() {
		RoutePolicy policy = new RoutePolicy();
		policy.report("fast.example.com", 10 * MB, SECOND, 1);
		policy.report("slow.example.com", RoutePolicy.MIN_SAMPLE_BYTES, SECOND, 1);
		assertEquals(10.0 * MB, policy.measuredSpeed("fast.example.com"));
		assertEquals((double) RoutePolicy.MIN_SAMPLE_BYTES, policy.measuredSpeed("slow.example.com"));
		QueuedFile file = new QueuedFile(10 * MB, List.of("fast.example.com", "slow.example.com"));
		assertEquals("fast.example.com", policy.chooseDomain(file, Map.of()));
	}

	@Test
	void blendsLaterSamplesIntoTheEstimate() {
		RoutePolicy policy = new RoutePolicy();
		policy.report("a.example.com", 10 * MB, SECOND, 1);
		assertEquals(10.0 * MB, policy.measuredSpeed("a.example.com"));
		policy.report("a.example.com", MB, SECOND, 1);
		Double blended = policy.measuredSpeed("a.example.com");
		assertEquals(5.5 * MB, blended, "the half-factor blend of the sample over the previous estimate");
		policy.report("a.example.com", MB, SECOND, 1);
		assertEquals(
				3.25 * MB, policy.measuredSpeed("a.example.com"),
				"repeated samples converge the estimate onto reality");
	}

	@Test
	void accumulatesSmallWindowsUntilTheyCrossTheFloor() {
		RoutePolicy policy = new RoutePolicy();
		assertFalse(policy.report("a.example.com", 10 * KB, SECOND, 1));
		assertNull(policy.measuredSpeed("a.example.com"));
		assertFalse(policy.report("a.example.com", 15 * KB, SECOND, 1));
		assertNull(policy.measuredSpeed("a.example.com"));
		assertTrue(policy.report("a.example.com", 20 * KB, SECOND, 1));
		assertEquals(15.0 * KB, policy.measuredSpeed("a.example.com"));
	}

	@Test
	void aStaleMeasurementCountsAsUnmeasuredEverywhere() {
		AtomicLong nanos = new AtomicLong();
		RoutePolicy policy = new RoutePolicy(nanos::get);
		policy.report("a.example.com", 10 * MB, SECOND, 1);
		nanos.set(RoutePolicy.SAMPLE_STALE_NANOS);
		assertNotNull(
				policy.measuredSpeed("a.example.com"), "exactly at the stale threshold the measurement is still fresh");
		nanos.set(RoutePolicy.SAMPLE_STALE_NANOS + 1);
		assertNull(
				policy.measuredSpeed("a.example.com"),
				"one nanosecond past the threshold the measurement is unmeasured");
		// Unmeasured everywhere: the fossil estimate must not win the choice against an unknown domain's optimistic seed.
		QueuedFile file = new QueuedFile(MB, List.of("b.example.com", "a.example.com"));
		assertEquals("b.example.com", policy.chooseDomain(file, Map.of()));
	}

	@Test
	void aSampleAfterAGapReplacesTheFossilInsteadOfBlendingIt() {
		AtomicLong nanos = new AtomicLong();
		RoutePolicy policy = new RoutePolicy(nanos::get);
		policy.report("a.example.com", 16 * MB, SECOND, 1);
		assertEquals(16.0 * MB, policy.measuredSpeed("a.example.com"));
		// A fresh sample past the stale threshold stands on its own. Blending the 16 MiB fossil in would land halfway at
		// 10 MiB, four times the truth, so this fails the moment the previous stamp is not read before it is overwritten.
		nanos.set(2 * RoutePolicy.SAMPLE_STALE_NANOS);
		policy.report("a.example.com", 4 * MB, SECOND, 1);
		assertEquals(4.0 * MB, policy.measuredSpeed("a.example.com"));
	}

	@Test
	void aNeverMeasuredDomainHasNoMeasuredSpeed() {
		RoutePolicy policy = new RoutePolicy();
		assertNull(policy.measuredSpeed("never.example.com"));
	}
}
