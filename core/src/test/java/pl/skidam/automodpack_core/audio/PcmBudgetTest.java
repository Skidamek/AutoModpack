package pl.skidam.automodpack_core.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;

import javax.sound.sampled.AudioFormat;

import org.junit.jupiter.api.Test;

/** Format validation and overflow-safe preroll sizing. */
class PcmBudgetTest {

	@Test
	void validatesSupportedSignedLittleEndianPcmFormatsAtTheRateBounds() throws IOException {
		assertEquals(
				new PcmBudget.ValidatedFormat(8_000, 1),
				PcmBudget.validate(new AudioFormat(8_000, 16, 1, true, false)));
		assertEquals(
				new PcmBudget.ValidatedFormat(48_000, 2),
				PcmBudget.validate(new AudioFormat(48_000, 16, 2, true, false)));
		assertEquals(
				new PcmBudget.ValidatedFormat(192_000, 2),
				PcmBudget.validate(new AudioFormat(192_000, 16, 2, true, false)));
	}

	@Test
	void rejectsExtremeRatesChannelsNonSignedAndBigEndianFormats() {
		assertInvalid(null);
		assertInvalid(new AudioFormat(Float.NaN, 16, 2, true, false));
		assertInvalid(new AudioFormat(Float.POSITIVE_INFINITY, 16, 2, true, false));
		assertInvalid(new AudioFormat(Float.NEGATIVE_INFINITY, 16, 2, true, false));
		assertInvalid(new AudioFormat(7_999.99f, 16, 2, true, false));
		assertInvalid(new AudioFormat(192_000.01f, 16, 2, true, false));
		assertInvalid(new AudioFormat(Float.MAX_VALUE, 16, 2, true, false));
		assertInvalid(new AudioFormat(-48_000, 16, 2, true, false));
		assertInvalid(new AudioFormat(48_000, 16, 3, true, false));
		assertInvalid(new AudioFormat(48_000, 16, 0, true, false));
		assertInvalid(new AudioFormat(48_000, 16, -1, true, false));
		assertInvalid(new AudioFormat(48_000, 8, 2, true, false));
		assertInvalid(new AudioFormat(48_000, 24, 2, true, false));
		assertInvalid(new AudioFormat(48_000, 16, 2, false, false));
		assertInvalid(new AudioFormat(48_000, 16, 2, true, true));
		assertInvalid(new AudioFormat(AudioFormat.Encoding.ULAW, 48_000, 8, 1, 1, 8_000, false));
	}

	private static void assertInvalid(AudioFormat format) {
		assertThrows(IOException.class, () -> PcmBudget.validate(format));
	}

	@Test
	void prerollSizingIsExactOverflowSafeAndClamped() {
		PcmBudget.ValidatedFormat stereo48k = new PcmBudget.ValidatedFormat(48_000, 2);
		assertEquals(480_000, PcmBudget.clampedPrerollBytes(stereo48k, 2.5));
		PcmBudget.ValidatedFormat maxRate = new PcmBudget.ValidatedFormat(192_000, 2);
		assertEquals(1_920_000, PcmBudget.clampedPrerollBytes(maxRate, 2.5));

		for (double seconds : new double[]{Double.MAX_VALUE, Double.POSITIVE_INFINITY, 1.0e300, 3_000_000.0,
				60.0 * 60.0 * 24.0 * 365.0}) {
			int bytes = PcmBudget.clampedPrerollBytes(maxRate, seconds);
			assertEquals(Integer.MAX_VALUE, bytes, "seconds=" + seconds);
			assertTrue(bytes > 0, "clamped preroll never wraps negative");
		}
		for (double seconds : new double[]{0.0, -0.0, -1.0, Double.NEGATIVE_INFINITY, Double.NaN}) {
			assertEquals(0, PcmBudget.clampedPrerollBytes(maxRate, seconds), "seconds=" + seconds);
		}
		PcmBudget.ValidatedFormat lowRate = new PcmBudget.ValidatedFormat(8_000, 1);
		assertEquals(Integer.MAX_VALUE, PcmBudget.clampedPrerollBytes(lowRate, Double.MAX_VALUE));
	}
}
