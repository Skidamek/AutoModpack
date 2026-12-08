package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.screen.ScreenshotSettler;

/** Two-clean-frame settling and target-gone detection for screenshots. */

class ScreenshotSettlerTest {

	@Test
	void screenshotSettlerNeedsTwoCleanFramesAndReportsAGoneTargetAfterTwoForeignOnes() {
		Object target = new Object();
		Object other = new Object();
		ScreenshotSettler settler = new ScreenshotSettler(target);
		assertEquals(ScreenshotSettler.Observation.WAIT, settler.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(
				ScreenshotSettler.Observation.SETTLED, settler.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(
				ScreenshotSettler.Observation.SETTLED, settler.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler overlay = new ScreenshotSettler(target);
		overlay.observe(new ScreenshotSettler.Frame(target, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, overlay.observe(new ScreenshotSettler.Frame(target, true)));
		assertEquals(ScreenshotSettler.Observation.WAIT, overlay.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(
				ScreenshotSettler.Observation.SETTLED, overlay.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler changed = new ScreenshotSettler(target);
		changed.observe(new ScreenshotSettler.Frame(target, false));
		changed.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, changed.observe(new ScreenshotSettler.Frame(target, false)));
		assertEquals(
				ScreenshotSettler.Observation.SETTLED, changed.observe(new ScreenshotSettler.Frame(target, false)));
		ScreenshotSettler gone = new ScreenshotSettler(target);
		gone.observe(new ScreenshotSettler.Frame(target, false));
		gone.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(
				ScreenshotSettler.Observation.TARGET_GONE, gone.observe(new ScreenshotSettler.Frame(other, false)));
		ScreenshotSettler returning = new ScreenshotSettler(target);
		returning.observe(new ScreenshotSettler.Frame(other, false));
		assertEquals(ScreenshotSettler.Observation.WAIT, returning.observe(new ScreenshotSettler.Frame(target, false)));
	}
}
