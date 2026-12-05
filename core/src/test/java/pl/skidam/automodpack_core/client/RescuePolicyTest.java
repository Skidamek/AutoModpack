package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

class RescuePolicyTest {

	private static final long MiB = 1024L * 1024L;
	private static final long SECOND = 1_000_000_000L;

	@Test
	void aProbeWaitsUntilEveryCandidateOfTheFileIsMeasured() {
		RoutePolicy policy = new RoutePolicy();
		List<String> platforms = List.of("cdn.example.com", "other.example.com");
		assertFalse(policy.worthProbing(platforms));
		policy.report("cdn.example.com", 100 * 1024, SECOND);
		assertFalse(policy.worthProbing(platforms), "the unmeasured sibling may still be the fast one");
		policy.report("other.example.com", 100 * 1024, SECOND);
		assertTrue(policy.worthProbing(platforms));
		policy.report(RoutePolicy.HOST_DOMAIN, 50 * MiB, SECOND);
		assertFalse(policy.worthProbing(platforms), "a measured host is decided by verdicts");
	}

	@Test
	void anAdequatePlatformDomainKeepsItsTrafficAtAnyRatio() {
		RoutePolicy policy = new RoutePolicy();
		policy.report(RoutePolicy.HOST_DOMAIN, 1050 * MiB, SECOND);
		policy.report("cdn.example.com", 100 * MiB, SECOND);
		List<String> platforms = List.of("cdn.example.com");
		assertEquals(platforms, policy.offer(platforms));
		assertFalse(policy.hostFarFaster("cdn.example.com"));

		RoutePolicy atBar = new RoutePolicy();
		atBar.report(RoutePolicy.HOST_DOMAIN, 105 * MiB, SECOND);
		atBar.report("cdn.example.com", 10 * MiB, SECOND);
		assertEquals(platforms, atBar.offer(platforms), "a domain exactly at the bar is adequate");
		assertFalse(atBar.hostFarFaster("cdn.example.com"));
	}

	@Test
	void anInadequateDomainIsRescuedOnlyAtTenfold() {
		RoutePolicy engage = new RoutePolicy();
		engage.report(RoutePolicy.HOST_DOMAIN, 55 * MiB, SECOND);
		engage.report("cdn.example.com", 5 * MiB, SECOND);
		assertEquals(List.of(RoutePolicy.HOST_DOMAIN, "cdn.example.com"), engage.offer(List.of("cdn.example.com")));
		assertTrue(engage.hostFarFaster("cdn.example.com"));

		RoutePolicy belowRatio = new RoutePolicy();
		belowRatio.report(RoutePolicy.HOST_DOMAIN, 40 * MiB, SECOND);
		belowRatio.report("cdn.example.com", 5 * MiB, SECOND);
		assertEquals(List.of("cdn.example.com"), belowRatio.offer(List.of("cdn.example.com")));
		assertFalse(belowRatio.hostFarFaster("cdn.example.com"));
	}

	@Test
	void aTaskEngagesOnlyWhenTheHostOutrunsEveryCandidate() {
		RoutePolicy policy = new RoutePolicy();
		policy.report(RoutePolicy.HOST_DOMAIN, 30 * MiB, SECOND);
		policy.report("fast-cdn.example.com", 8 * MiB, SECOND);
		policy.report("slow-cdn.example.com", 1 * MiB, SECOND);
		List<String> platforms = List.of("fast-cdn.example.com", "slow-cdn.example.com");
		assertEquals(platforms, policy.offer(platforms), "beating the slowest candidate is not outrunning the fastest");
		assertFalse(policy.hostFarFaster("fast-cdn.example.com"));
		assertTrue(policy.hostFarFaster("slow-cdn.example.com"), "the broken source still reroutes per domain");
	}

	@Test
	void oneAdequateCandidateKeepsThePlatformsFirstWhileTheBrokenOneStillReroutes() {
		RoutePolicy policy = new RoutePolicy();
		policy.report(RoutePolicy.HOST_DOMAIN, 1500 * MiB, SECOND);
		policy.report("healthy.example.com", 100 * MiB, SECOND);
		policy.report("broken.example.com", 1 * MiB, SECOND);
		List<String> platforms = List.of("healthy.example.com", "broken.example.com");
		assertEquals(platforms, policy.offer(platforms), "one adequate candidate keeps the platforms ahead at any ratio");
		assertFalse(policy.hostFarFaster("healthy.example.com"));
		assertTrue(policy.hostFarFaster("broken.example.com"), "the broken domain still reroutes per domain");
	}
}
