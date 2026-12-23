package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class SecondClickTest {
	private long now;
	private final SecondClick button = new SecondClick(() -> now);

	private void pass(Duration time) {
		now += time.toNanos();
	}

	@Test
	void aDeliberateSecondClickConfirmsOnce() {
		assertFalse(button.click());
		assertTrue(button.waiting());
		pass(Duration.ofSeconds(1));
		assertTrue(button.click());
		assertFalse(button.waiting());
		pass(Duration.ofSeconds(1));
		assertFalse(button.click(), "the next use starts over");
	}

	@Test
	void aDoubleClickOrAHeldKeyNeverConfirms() {
		assertFalse(button.click());
		for (int repeat = 0; repeat < 100; repeat++) {
			pass(Duration.ofMillis(30));
			assertFalse(button.click());
		}
		pass(SecondClick.TOO_SOON);
		assertTrue(button.click());
	}

	@Test
	void aForgottenFirstClickRunsOut() {
		button.click();
		pass(SecondClick.WINDOW);
		assertFalse(button.waiting());
		assertFalse(button.click());
		assertTrue(button.waiting());
	}

	@Test
	void cancellingStartsOver() {
		button.click();
		button.cancel();
		pass(Duration.ofSeconds(1));
		assertFalse(button.waiting());
		assertFalse(button.click());
	}
}
