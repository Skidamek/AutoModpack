package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** A store hit credits progress without inflating the displayed rate or the time left. */
class SpeedometerTest {

	private static final long MIB = 1024L * 1024L;

	@Test
	void aStoreHitCountsTowardProgressButNotTowardTheRate() throws InterruptedException {
		Speedometer speedometer = new Speedometer();
		speedometer.setExpectedBytes(200 * MIB);

		speedometer.addBytes(MIB / 2);
		Thread.sleep(100);
		speedometer.addBytes(MIB / 2);

		long normalSpeed = speedometer.getSpeed();
		assertTrue(normalSpeed > 0, "the normal path must register a rate");

		speedometer.addSilentBytes(100 * MIB);

		assertTrue(speedometer.getSpeed() <= normalSpeed * 2, "a store hit must not show up as a burst");
		double percentage = speedometer.getPrecisePercentage();
		assertTrue(
				percentage >= 50.0 && percentage < 51.0, "the store hit must count toward progress, was " + percentage);
	}
}
