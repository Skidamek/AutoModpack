package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/** The lifetime follows a monotonic clock, so a wall-clock jump cannot change it. */

class TimedSetTest {

	@Test
	void anEntryLivesItsLifetimeAndRemovalIsImmediate() throws InterruptedException {
		TimedSet<String> set = new TimedSet<>(50);
		set.add("secret");
		assertTrue(set.contains("secret"));
		TimeUnit.MILLISECONDS.sleep(150);
		assertFalse(set.contains("secret"));
		set.add("removed");
		set.remove("removed");
		assertFalse(set.contains("removed"));
	}

	@Test
	void aZeroLifetimeExpiresAtOnce() {
		TimedSet<String> set = new TimedSet<>(0);
		set.add("secret");
		assertFalse(set.contains("secret"));
	}
}
