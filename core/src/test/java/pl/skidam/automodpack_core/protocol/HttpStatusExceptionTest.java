package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.protocol.HttpStatusException.Verdict;

class HttpStatusExceptionTest {

	private record StatusCase(int status, boolean rangeSent, Verdict verdict) {}

	static Stream<StatusCase> statusRows() {
		return Stream.of(
				new StatusCase(401, false, Verdict.UNAUTHORIZED), new StatusCase(401, true, Verdict.UNAUTHORIZED),
				new StatusCase(404, false, Verdict.MISSING), new StatusCase(410, true, Verdict.MISSING),
				new StatusCase(416, true, Verdict.STALE_RANGE), new StatusCase(416, false, Verdict.TRANSIENT),
				new StatusCase(429, false, Verdict.THROTTLED), new StatusCase(503, true, Verdict.THROTTLED),
				new StatusCase(500, false, Verdict.TRANSIENT), new StatusCase(403, true, Verdict.TRANSIENT),
				new StatusCase(302, false, Verdict.TRANSIENT));
	}

	@ParameterizedTest(name = "{0} ranged={1} is {2}")
	@MethodSource("statusRows")
	void theTableGivesEveryStatusOneVerdict(StatusCase row) {
		assertEquals(row.verdict(), HttpStatusException.of(row.status(), row.rangeSent(), -1).verdict());
	}

	@Test
	void onlyAThrottleCarriesRetryAfter() {
		assertEquals(1500, HttpStatusException.of(503, false, 1500).retryAfterMillis());
		assertTrue(HttpStatusException.of(404, false, 1500).retryAfterMillis() < 0);
	}

	@Test
	void finalVerdictsAreExactlyTheSourcesOwnAnswers() {
		for (Verdict verdict : Verdict.values()) {
			boolean expected = verdict == Verdict.MISSING || verdict == Verdict.UNAUTHORIZED
					|| verdict == Verdict.STALE_RANGE;
			assertEquals(expected, verdict.finalForSource(), verdict.name());
		}
	}
}
