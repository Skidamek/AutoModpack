package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

class RetentionPolicyTest {
	private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");
	private static final Duration MONTH = Duration.ofDays(30);

	private record Version(String content, Instant createdAt) {}

	private static Version made(String content, long daysAgo) {
		return new Version(content, NOW.minus(Duration.ofDays(daysAgo)));
	}

	private static int firstKept(RetentionPolicy policy, Version... versions) {
		return policy.firstKept(List.of(versions), Version::content, Version::createdAt);
	}

	@Test
	void aVersionReplacedTodayStaysHoweverLongAgoItWasMade() {
		RetentionPolicy policy = RetentionPolicy.newestOrRecent(2, MONTH, NOW);
		assertEquals(
				1,
				firstKept(
						policy, made("ancient", 90), made("stable", 60), made("fix1", 0), made("fix2", 0),
						made("fix3", 0)));
	}

	@Test
	void theNewestVersionsStayHoweverOldTheyAre() {
		RetentionPolicy policy = RetentionPolicy.newestOrRecent(2, MONTH, NOW);
		assertEquals(1, firstKept(policy, made("a", 400), made("b", 300), made("c", 200)));
		assertEquals(0, firstKept(policy, made("a", 400)));
		assertEquals(0, firstKept(policy));
	}

	@Test
	void goingBackAndForthBetweenTwoVersionsDoesNotPushAThirdOut() {
		assertEquals(
				1,
				firstKept(
						RetentionPolicy.newest(3), made("dropped", 9), made("kept", 8), made("a", 7), made("b", 6),
						made("a", 5), made("b", 4)));
	}

	@Test
	void keepingOnlyTheNewestIgnoresAge() {
		assertEquals(2, firstKept(RetentionPolicy.newest(1), made("a", 0), made("b", 0), made("c", 0)));
	}
}
