package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** The pure source policy and the host probe that feeds it: when a platform source is worth measuring, and what the host may take. */
class RoutePolicyTest extends DownloadManagerFixtures {

	private RoutePolicy policy() {
		return new RoutePolicy();
	}

	private void measure(RoutePolicy policy, String domain, double bytesPerSecond) {
		policy.report(domain, Math.round(bytesPerSecond), SECOND, 1);
	}

	@Test
	void eligibilityIsOneTableOverTheConditionsThatGateTheProbe() {
		RoutePolicy policy = policy();
		QueuedDownload unmeasured = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		assertFalse(
				policy.worthProbing(unmeasured.domains),
				"an unmeasured candidate means the source may still be the fast one");

		QueuedDownload slow = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		measure(policy, "cdn.example.com", 100 * 1024);
		assertTrue(
				policy.worthProbing(slow.domains), "a measured candidate under the bar is the probe's reason to exist");

		measure(policy, "cdn.example.com", 50 * MiB);
		assertFalse(
				policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains),
				"a platform at the bar needs no rescue");

		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload dual = task("mod.jar", 8 * MiB, List.of("cdn.example.com", "other.example.com"));
		assertFalse(
				policy.worthProbing(dual.domains),
				"a second unmeasured candidate on the same file must be tried before moving traffic off the first");

		measure(policy, "other.example.com", 100 * 1024);
		assertTrue(
				policy.worthProbing(dual.domains),
				"every candidate measured and under the bar is the probe's reason to exist");

		measure(policy, RoutePolicy.HOST_DOMAIN, 50 * MiB);
		assertFalse(
				policy.worthProbing(task("mod.jar", 8 * MiB, List.of("cdn.example.com")).domains),
				"a measured host is decided by verdicts, not by another probe");
	}

	@Test
	void theBarJudgesWhatADomainDeliversInAllAndTheRatioWhatOneAttemptGets() {
		RoutePolicy shared = policy();
		shared.report("cdn.example.com", 5 * MiB, SECOND, 12);
		assertEquals(5.0 * MiB, shared.measuredSpeed("cdn.example.com"));
		assertFalse(shared.worthProbing(List.of("cdn.example.com")), "twelve downloads at 5 MiB/s are 60 MiB/s");
		measure(shared, RoutePolicy.HOST_DOMAIN, 100 * MiB);
		assertFalse(shared.hostFarFaster("cdn.example.com"));
		assertEquals(List.of("cdn.example.com"), shared.offer(List.of("cdn.example.com")));

		RoutePolicy slow = policy();
		slow.report("cdn.example.com", MiB / 2, SECOND, 12);
		assertTrue(slow.worthProbing(List.of("cdn.example.com")), "twelve downloads at 0.5 MiB/s stay under the bar");
	}

	@Test
	void hostBytesAreBookedAgainstTheHostAfterTheAttemptStartFlip() {
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		task.activeDomain = "cdn.example.com";
		assertEquals("cdn.example.com", task.bookedDomain(), "a platform attempt books against the platform");
		task.route = QueuedDownload.Route.HOST;
		assertEquals(
				RoutePolicy.HOST_DOMAIN, task.bookedDomain(),
				"an attempt the burned-budget fallback moved to the host must book its bytes against the host, or the platform it stopped using reads as faster than it is");
	}

	@Test
	void aProbeAsksForOneTileAndItsRateRescuesASlowPlatform() throws Exception {
		RoutePolicy policy = policy();
		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload task = task("mod.jar", 8 * MiB, List.of("cdn.example.com"));
		task.route = QueuedDownload.Route.PLATFORM;
		assertEquals(task, HostProbe.candidate(policy, List.of(task)));
		AtomicLong requested = new AtomicLong();
		var settled = new ArrayBlockingQueue<HostProbe.Outcome>(1);
		HostProbe.measure(policy, new StubTransport(new byte[0], requested), task, settled::offer);
		assertEquals(HostProbe.Outcome.MEASURED, settled.poll(5, TimeUnit.SECONDS));
		assertEquals(4 * MiB, requested.get(), "the probe asks for one tile, never the whole file");
		assertEquals(task.fileSize, task.remainingBytes.get(), "a measurement never moves the object's own progress");
		assertEquals(
				List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"), policy.offer(List.of("cdn.example.com")),
				"the measured LAN host rescues a platform running below the adequacy bar");
		assertNull(HostProbe.candidate(policy, List.of(task)), "a measured host is not measured again");
	}

	@Test
	void onlyAFileLargeEnoughForARealSampleIsProbed() {
		RoutePolicy policy = policy();
		measure(policy, "cdn.example.com", 100 * 1024);
		QueuedDownload tiny = task("tiny.jar", RoutePolicy.MIN_SAMPLE_BYTES - 1, List.of("cdn.example.com"));
		tiny.route = QueuedDownload.Route.PLATFORM;
		QueuedDownload enough = task("small.jar", RoutePolicy.MIN_SAMPLE_BYTES, List.of("cdn.example.com"));
		enough.route = QueuedDownload.Route.PLATFORM;
		assertNull(HostProbe.candidate(policy, List.of(tiny)));
		assertEquals(enough, HostProbe.candidate(policy, List.of(tiny, enough)));
	}

	@Test
	void aHostThatWillNotAnswerIsReportedUnreachable() throws Exception {
		QueuedDownload task = task("mod.jar", 5 * MiB, List.of("cdn.example.com"));
		var settled = new ArrayBlockingQueue<HostProbe.Outcome>(1);
		HostProbe.measure(policy(), new StubTransport(null, new AtomicLong()), task, settled::offer);
		assertEquals(HostProbe.Outcome.UNREACHABLE, settled.poll(5, TimeUnit.SECONDS));
	}

	private record RescueCase(
			String name,
			double hostMiB,
			List<String> domains,
			List<Double> speeds,
			List<String> offered,
			Map<String, Boolean> farFaster) {}

	static Stream<RescueCase> rescueCases() {
		return Stream.of(
				new RescueCase(
						"an adequate domain keeps its traffic at any ratio", 1050, List.of("cdn.example.com"),
						List.of(100.0), List.of("cdn.example.com"), Map.of("cdn.example.com", false)),
				new RescueCase(
						"an inadequate domain is rescued at tenfold", 55, List.of("cdn.example.com"), List.of(5.0),
						List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"), Map.of("cdn.example.com", true)),
				new RescueCase(
						"just below tenfold stays platform-first", 40, List.of("cdn.example.com"), List.of(5.0),
						List.of("cdn.example.com"), Map.of("cdn.example.com", false)),
				new RescueCase(
						"a task engages only when the host outruns every candidate", 30,
						List.of("fast-cdn.example.com", "slow-cdn.example.com"), List.of(8.0, 1.0),
						List.of("fast-cdn.example.com", "slow-cdn.example.com"),
						Map.of("fast-cdn.example.com", false, "slow-cdn.example.com", true)),
				new RescueCase(
						"one adequate candidate keeps the platform first while the broken one reroutes", 1500,
						List.of("healthy.example.com", "broken.example.com"), List.of(100.0, 1.0),
						List.of("healthy.example.com", "broken.example.com"),
						Map.of("healthy.example.com", false, "broken.example.com", true)));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rescueCases")
	void rescuePolicy(RescueCase c) {
		RoutePolicy policy = policy();
		measure(policy, RoutePolicy.HOST_DOMAIN, c.hostMiB() * MiB);
		for (int index = 0; index < c.domains().size(); index++) {
			measure(policy, c.domains().get(index), c.speeds().get(index) * MiB);
		}
		assertEquals(c.offered(), policy.offer(c.domains()), c.name());
		for (var expectation : c.farFaster().entrySet()) {
			assertEquals(
					expectation.getValue(), policy.hostFarFaster(expectation.getKey()),
					c.name() + " " + expectation.getKey());
		}
	}

	@Test
	void aTricklingWindowLandsAfterTheFullSampleDurationWithoutWaitingForFortyKiB() {
		RoutePolicy policy = policy();
		assertFalse(
				policy.report("trickle.example.com", 4 * 1024, TimeUnit.MILLISECONDS.toNanos(10), 1),
				"a short micro-burst under 40 KiB stays buffered");
		assertNull(policy.measuredSpeed("trickle.example.com"));

		assertTrue(
				policy.report("trickle.example.com", 4 * 1024, RoutePolicy.MIN_SAMPLE_WINDOW_NANOS, 1),
				"a full 10-second trickle window lands immediately even below 40 KiB");
		Double speed = policy.measuredSpeed("trickle.example.com");
		assertTrue(speed != null && speed > 0 && speed < 1024, "measured rate should reflect the ~800 B/s trickle");
		assertTrue(policy.worthProbing(List.of("trickle.example.com")));
	}

	@Test
	void consecutiveTransportFailuresRouteToHostImmediatelyAndExpireAfterStaleWindow() {
		AtomicLong clock = new AtomicLong(1_000_000_000L);
		RoutePolicy policy = new RoutePolicy(clock::get);

		assertFalse(policy.reportFailure("dead.example.com"));
		assertFalse(policy.reportFailure("dead.example.com"));
		assertNull(policy.measuredSpeed("dead.example.com"), "two failures stay under the tripwire");
		assertEquals(List.of("dead.example.com"), policy.offer(List.of("dead.example.com")));

		assertTrue(policy.reportFailure("dead.example.com"), "the third consecutive failure marks the domain failed");
		assertEquals(0.0, policy.measuredSpeed("dead.example.com"));
		assertEquals(
				List.of(RoutePolicy.HOST_DOMAIN, "dead.example.com"), policy.offer(List.of("dead.example.com")),
				"when every platform candidate has failed, the host is offered immediately without a separate probe");
		assertEquals(
				"dead.example.com",
				policy.chooseDomain(new RoutePolicy.QueuedFile(MiB, List.of("dead.example.com")), Map.of()),
				"chooseDomain never returns null even when every candidate has failed");
		assertEquals(
				"other.example.com",
				policy.chooseDomain(
						new RoutePolicy.QueuedFile(MiB, List.of("dead.example.com", "other.example.com")), Map.of()),
				"a working or unmeasured candidate beats a failed domain");

		measure(policy, RoutePolicy.HOST_DOMAIN, 20 * MiB);
		assertTrue(policy.hostFarFaster("dead.example.com"));
		assertTrue(policy.engaged("dead.example.com"));

		clock.addAndGet(RoutePolicy.SAMPLE_STALE_NANOS + 1);
		assertNull(policy.measuredSpeed("dead.example.com"), "a failed verdict expires with the freshness window");
	}

	@Test
	void deliveredBytesResetTheConsecutiveFailureStreak() {
		RoutePolicy policy = policy();
		assertFalse(policy.reportFailure("flaky.example.com"));
		assertFalse(policy.reportFailure("flaky.example.com"));
		policy.report("flaky.example.com", 1024, SECOND, 1);
		assertFalse(policy.reportFailure("flaky.example.com"));
		assertFalse(policy.reportFailure("flaky.example.com"));
		assertNull(policy.measuredSpeed("flaky.example.com"), "bytes delivered in between reset the streak");
	}
}
