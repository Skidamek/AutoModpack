package pl.skidam.automodpack_core.audio;

import java.io.IOException;
import java.util.Objects;

import javax.sound.sampled.AudioFormat;

/**
 * Waiting-music audio format validation and overflow-safe preroll sizing.
 *
 * <p>
 * Receipt: the published OGG is capped at {@code StoragePaths.WAITING_MUSIC_MAX_BYTES} = 5 MiB, and the playback ring
 * holds four 64 KiB direct buffers. The 2.5 s preroll at the largest accepted format (192 kHz stereo 16-bit, 768000
 * bytes/s) is 1,920,000 bytes, so the clamp only guards int overflow while custom tracks decode chunk by chunk.
 */
public final class PcmBudget {
	public static final int MIN_SAMPLE_RATE = 8_000;
	public static final int MAX_SAMPLE_RATE = 192_000;
	public static final int MAX_CHANNELS = 2;
	public static final int SAMPLE_BYTES = 2;

	/** A decoder format that passed {@link #validate(AudioFormat)}. */
	public record ValidatedFormat(int sampleRate, int channels) {
		public int frameSize() {
			return channels * SAMPLE_BYTES;
		}

		public int bytesPerSecond() {
			return sampleRate * frameSize();
		}
	}

	/** Validates the decoded format before any preroll or decoder allocation. */
	public static ValidatedFormat validate(AudioFormat format) throws IOException {
		if (format == null) throw new IOException("Missing waiting music audio format");
		if (!AudioFormat.Encoding.PCM_SIGNED.equals(format.getEncoding())) {
			throw new IOException("Unsupported waiting music encoding: " + format.getEncoding());
		}
		if (format.getSampleSizeInBits() != SAMPLE_BYTES * 8) {
			throw new IOException("Unsupported waiting music sample size: " + format.getSampleSizeInBits() + " bits");
		}
		if (format.isBigEndian()) {
			throw new IOException("Unsupported waiting music byte order: big-endian PCM");
		}
		int channels = format.getChannels();
		if (channels < 1 || channels > MAX_CHANNELS) {
			throw new IOException("Unsupported waiting music channel count: " + channels);
		}
		float sampleRate = format.getSampleRate();
		if (!Float.isFinite(sampleRate)) {
			throw new IOException("Non-finite waiting music sample rate: " + sampleRate);
		}
		if (sampleRate < MIN_SAMPLE_RATE || sampleRate > MAX_SAMPLE_RATE) {
			throw new IOException("Unsupported waiting music sample rate: " + sampleRate + " Hz");
		}
		return new ValidatedFormat(Math.round(sampleRate), channels);
	}

	/**
	 * Overflow-safe preroll byte count clamped to the integer range. Non-positive or NaN durations resolve to zero,
	 * and large or infinite durations clamp to {@link Integer#MAX_VALUE} instead of a negative or wrapped integer.
	 */
	public static int clampedPrerollBytes(ValidatedFormat format, double seconds) {
		Objects.requireNonNull(format, "format");
		if (!(seconds > 0.0)) return 0;
		if (Double.isInfinite(seconds)) return Integer.MAX_VALUE;
		double raw = (double) format.bytesPerSecond() * seconds;
		if (!(raw < Integer.MAX_VALUE)) return Integer.MAX_VALUE;
		long bytes = (long) Math.ceil(raw);
		return (int) Math.max(0, Math.min(Integer.MAX_VALUE, bytes));
	}
}
