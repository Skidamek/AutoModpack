package pl.skidam.automodpack_core.audio;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import pl.skidam.automodpack_core.utils.Assets;

/**
 * Pure-Java note-block bossa nova synthesizer for the bundled waiting-music loop, faithful to the reference renderer
 * ({@code noteblock.py}, {@code HEROES["original"]}). Rendering is deterministic, allocation-light and runs entirely at
 * {@link #OUTPUT_SAMPLE_RATE} without any external audio library.
 *
 * <p>
 * The compact binary score ({@link #SCORE_PATH}) is big-endian:
 *
 * <pre>
 * header (11 bytes):
 *   4 bytes  magic "AMNB"
 *   1 byte   version (1)
 *   2 bytes  tempoBpm (unsigned short, 120)
 *   2 bytes  durationSeconds (unsigned short, 56)
 *   2 bytes  eventCount (unsigned short, 1108)
 * event (5 bytes each):
 *   3 bytes  packed 24-bit integer:
 *              bits  0..8  start tick, in sixteenth notes from loop start (0..511)
 *              bits  9..11 instrument index into {@link #REQUIRED_INSTRUMENTS} (0..7)
 *              bits 12..18 absolute MIDI note (0..127)
 *              bits 19..23 reserved, zero
 *   1 byte   signed humanize offset in sixteenths of a millisecond (+/-128 units);
 *            one unit is exactly two frames at 32 kHz
 *   1 byte   unsigned velocity 0..255 (scaled by 1/255)
 * </pre>
 *
 * <p>
 * Events are rendered by pitch-shifting each instrument sample with cubic Hermite interpolation, placing the notes
 * additively into a circular stereo buffer, convolving with a decaying low-passed stereo noise reverb via radix-2
 * real-FFT overlap-add (wrapped around the loop so the seam is mathematically exact), then applying the reference
 * master biquad chain with a one-second circular warm-up, soft saturation, and peak normalization to 0.89.
 */
public final class NoteBlockSynth {
	public static final int OUTPUT_SAMPLE_RATE = 32_000;
	public static final String SCORE_PATH = "/assets/automodpack/sounds/music/waiting.nb";
	public static final List<String> REQUIRED_INSTRUMENTS = List
			.of("bass", "harp", "pling", "bell", "didgeridoo", "bit", "hat", "snare");

	/** One mono instrument sample and the rate it was decoded at. */
	public static final class Sample {
		public final float[] samples;
		public final int sampleRate;

		public Sample(float[] samples, int sampleRate) {
			this.samples = samples;
			this.sampleRate = sampleRate;
		}
	}

	private static final int SCORE_VERSION = 1;
	private static final int SCORE_HEADER_BYTES = 11;
	private static final int SCORE_EVENT_BYTES = 5;
	private static final int INSTRUMENT_COUNT = 8;

	// Indexed by instrumentOrder = REQUIRED_INSTRUMENTS.
	private static final int[] INSTRUMENT_BASE = {42, 66, 66, 90, 42, 66, 66, 66};
	private static final double[] PART_GAIN = {1.0, 0.85, 0.6, 0.55, 0.55, 0.5, 0.3, 0.4};
	private static final double[] PART_PAN = {0.0, -0.22, 0.28, 0.28, 0.0, 0.28, 0.12, -0.1};
	private static final double[] PAN_SPREAD = {0.0, 0.3, 0.0, 0.0, 0.0, 0.2, 0.0, 0.0};

	private static final double REVERB_SECONDS = 1.4;
	private static final double REVERB_LEVEL = 0.33;
	private static final int REVERB_IR_FRAMES = (int) Math.round(REVERB_SECONDS * OUTPUT_SAMPLE_RATE);
	/** Overlap-add partition length; the reverb tables are render-local and released when the render returns. */
	private static final int REVERB_FFT_SIZE = 1 << 17;
	private static final long REVERB_SEED = 0x414D4E4200000007L;

	private static final int MASTER_WARMUP_FRAMES = OUTPUT_SAMPLE_RATE;
	private static final double SATURATION_DRIVE = 1.15;
	private static final double TANH_DRIVE = Math.tanh(SATURATION_DRIVE);
	private static final double NORMALIZE_PEAK = 0.89;

	private NoteBlockSynth() {}

	/** Renders the bundled {@code waiting.nb} score using the supplied vanilla note-block samples. */
	public static byte[] renderDefault(Map<String, Sample> samples) throws IOException {
		return renderDefault(samples, () -> false);
	}

	/** Cancellable variant; returns null when {@code cancelled} turns true. */
	public static byte[] renderDefault(Map<String, Sample> samples, BooleanSupplier cancelled) throws IOException {
		Objects.requireNonNull(cancelled, "cancelled");
		if (cancelled.getAsBoolean()) return null;
		try (InputStream scoreStream = Assets.stream(SCORE_PATH)) {
			return render(scoreStream, samples, cancelled);
		}
	}

	/**
	 * Renders a score stream into 16-bit signed little-endian stereo PCM at {@link #OUTPUT_SAMPLE_RATE}. The returned
	 * byte array is interleaved left/right and exactly {@code durationSeconds * OUTPUT_SAMPLE_RATE * 4} bytes long.
	 */
	public static byte[] render(InputStream scoreStream, Map<String, Sample> samples) throws IOException {
		return render(scoreStream, samples, () -> false);
	}

	/** Cancellable variant; returns null promptly when {@code cancelled} turns true. */
	public static byte[] render(InputStream scoreStream, Map<String, Sample> samples, BooleanSupplier cancelled)
			throws IOException {
		return render(scoreStream, samples, cancelled, REVERB_FFT_SIZE);
	}

	static byte[] render(
			InputStream scoreStream,
			Map<String, Sample> samples,
			BooleanSupplier cancelled,
			int reverbFftSize) throws IOException {
		Objects.requireNonNull(cancelled, "cancelled");
		if (cancelled.getAsBoolean()) return null;
		Score score = parseScore(scoreStream);
		if (samples == null) throw new IOException("Missing note block sample map");
		int frames = score.durationSeconds * OUTPUT_SAMPLE_RATE;
		if (frames <= 0) throw new IOException("Invalid score duration: " + score.durationSeconds);
		if (reverbFftSize <= REVERB_IR_FRAMES || Integer.bitCount(reverbFftSize) != 1) {
			throw new IllegalArgumentException("Reverb FFT size must be a power of two above the IR length");
		}

		float[][] baseSamples = new float[INSTRUMENT_COUNT][];
		for (int i = 0; i < INSTRUMENT_COUNT; i++) {
			if (cancelled.getAsBoolean()) return null;
			String name = REQUIRED_INSTRUMENTS.get(i);
			Sample sample = samples.get(name);
			if (sample == null || sample.samples == null || sample.samples.length == 0) {
				throw new IOException("Missing note block sample: " + name);
			}
			if (sample.sampleRate <= 0) {
				throw new IOException("Invalid sample rate for " + name + ": " + sample.sampleRate);
			}
			baseSamples[i] = resampleToOutputRate(sample.samples, sample.sampleRate, cancelled);
			if (baseSamples[i] == null) return null;
		}

		float[][] mix = new float[2][frames];
		float[][][] shiftedCache = new float[INSTRUMENT_COUNT][128][];
		double framesPerTick = (60.0 / score.tempoBpm) * OUTPUT_SAMPLE_RATE / 4.0;

		int eventCount = score.eventCount;
		int[] startFrames = new int[eventCount];
		long[] order = new long[eventCount];
		for (int e = 0; e < eventCount; e++) {
			int start = (int) Math.round(score.ticks[e] * framesPerTick) + score.humanize[e] * 2;
			int wrappedStart = start % frames;
			if (wrappedStart < 0) wrappedStart += frames;
			startFrames[e] = wrappedStart;
			order[e] = ((long) wrappedStart << 32) | (e & 0xFFFFFFFFL);
		}
		// Chronological placement keeps overlapping note tails in cache; the index tie-breaker keeps the order fixed.
		Arrays.sort(order);

		for (int k = 0; k < eventCount; k++) {
			if ((k & 63) == 0 && cancelled.getAsBoolean()) return null;
			int e = (int) (order[k] & 0xFFFFFFFFL);
			int instrument = score.instruments[e];
			int midi = score.midis[e];
			float[] shifted = shiftedCache[instrument][midi];
			if (shifted == null) {
				double factor = Math.pow(2.0, (midi - INSTRUMENT_BASE[instrument]) / 12.0);
				shifted = pitchShift(baseSamples[instrument], factor, cancelled);
				if (shifted == null) return null;
				shiftedCache[instrument][midi] = shifted;
			}

			float velocity = score.velocities[e] / 255.0f;
			double clippedVelocity = Math.max(0.1, Math.min(1.0, velocity));
			double gain = PART_GAIN[instrument] * clippedVelocity;
			double pan = PART_PAN[instrument];
			double spread = PAN_SPREAD[instrument];
			if (spread != 0.0) pan += spread * (((midi % 4) / 3.0) * 2.0 - 1.0);
			pan = Math.max(-1.0, Math.min(1.0, pan));
			double theta = (pan + 1.0) * Math.PI / 4.0;
			float gainLeft = (float) (gain * Math.cos(theta));
			float gainRight = (float) (gain * Math.sin(theta));

			addCircularStereo(mix[0], mix[1], frames, shifted, startFrames[e], gainLeft, gainRight);
		}

		if (cancelled.getAsBoolean()) return null;
		ReverbTables tables = ReverbTables.create(reverbFftSize, cancelled);
		if (tables == null) return null;
		if (!tables.addCircularReverb(mix, frames, cancelled)) return null;
		float normalization = masterSteady(mix, frames, cancelled);
		if (cancelled.getAsBoolean()) return null;
		return toPcm16Stereo(mix, frames, normalization, cancelled);
	}

	// ---------------------------------------------------------------- score

	private static final class Score {
		final int tempoBpm;
		final int durationSeconds;
		final int eventCount;
		final int[] ticks;
		final int[] instruments;
		final int[] midis;
		final int[] humanize;
		final int[] velocities;

		Score(int tempoBpm, int durationSeconds, int eventCount) {
			this.tempoBpm = tempoBpm;
			this.durationSeconds = durationSeconds;
			this.eventCount = eventCount;
			this.ticks = new int[eventCount];
			this.instruments = new int[eventCount];
			this.midis = new int[eventCount];
			this.humanize = new int[eventCount];
			this.velocities = new int[eventCount];
		}
	}

	private static Score parseScore(InputStream scoreStream) throws IOException {
		if (scoreStream == null) throw new IOException("Missing score stream");
		byte[] data = scoreStream.readAllBytes();
		if (data.length < SCORE_HEADER_BYTES) {
			throw new IOException("Score is truncated: " + data.length + " bytes");
		}
		if (data[0] != 'A' || data[1] != 'M' || data[2] != 'N' || data[3] != 'B') {
			throw new IOException("Invalid score magic");
		}
		int version = data[4] & 0xFF;
		if (version != SCORE_VERSION) throw new IOException("Unsupported score version: " + version);
		int tempoBpm = readUnsignedShort(data, 5);
		int durationSeconds = readUnsignedShort(data, 7);
		int eventCount = readUnsignedShort(data, 9);
		if (tempoBpm <= 0) throw new IOException("Invalid score tempo: " + tempoBpm);
		if (durationSeconds <= 0) throw new IOException("Invalid score duration: " + durationSeconds);
		long expectedLength = SCORE_HEADER_BYTES + (long) eventCount * SCORE_EVENT_BYTES;
		if (data.length != expectedLength) {
			throw new IOException("Score length mismatch: got " + data.length + " bytes, expected " + expectedLength);
		}

		Score score = new Score(tempoBpm, durationSeconds, eventCount);
		int position = SCORE_HEADER_BYTES;
		for (int e = 0; e < eventCount; e++) {
			int packed = ((data[position] & 0xFF) << 16) | ((data[position + 1] & 0xFF) << 8)
					| (data[position + 2] & 0xFF);
			if ((packed & 0xF80000) != 0) throw new IOException("Reserved score bits set in event " + e);
			score.ticks[e] = packed & 0x1FF;
			score.instruments[e] = (packed >>> 9) & 0x7;
			score.midis[e] = (packed >>> 12) & 0x7F;
			score.humanize[e] = (byte) data[position + 3];
			score.velocities[e] = data[position + 4] & 0xFF;
			position += SCORE_EVENT_BYTES;
		}
		return score;
	}

	private static int readUnsignedShort(byte[] data, int offset) {
		return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
	}

	// ---------------------------------------------------------------- sampling

	private static float[] resampleToOutputRate(float[] input, int sampleRate, BooleanSupplier cancelled) {
		if (sampleRate == OUTPUT_SAMPLE_RATE) return input;
		double step = (double) sampleRate / OUTPUT_SAMPLE_RATE;
		int outputLength = Math.max(1, (int) Math.round(input.length / step));
		float[] output = new float[outputLength];
		for (int i = 0; i < outputLength; i++) {
			if ((i & 4095) == 0 && cancelled.getAsBoolean()) return null;
			output[i] = hermite(input, i * step);
		}
		return output;
	}

	private static float[] pitchShift(float[] input, double factor, BooleanSupplier cancelled) {
		int outputLength = Math.max(1, (int) Math.ceil(input.length / factor));
		float[] output = new float[outputLength];
		for (int i = 0; i < outputLength; i++) {
			if ((i & 4095) == 0 && cancelled.getAsBoolean()) return null;
			output[i] = hermite(input, i * factor);
		}
		return output;
	}

	private static float hermite(float[] samples, double position) {
		int length = samples.length;
		int index = (int) position;
		if (index < 0) index = 0;
		double t = position - index;
		int i0 = index > 0 ? index - 1 : 0;
		int i1 = index < length ? index : length - 1;
		int i2 = index + 1 < length ? index + 1 : length - 1;
		int i3 = index + 2 < length ? index + 2 : length - 1;
		double y0 = samples[i0];
		double y1 = samples[i1];
		double y2 = samples[i2];
		double y3 = samples[i3];
		double c0 = y1;
		double c1 = 0.5 * (y2 - y0);
		double c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
		double c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
		return (float) (((c3 * t + c2) * t + c1) * t + c0);
	}

	private static void addCircularStereo(
			float[] left,
			float[] right,
			int frames,
			float[] note,
			int start,
			float gainLeft,
			float gainRight) {
		int source = 0;
		int remaining = note.length;
		int position = start;
		while (remaining > 0) {
			int chunk = Math.min(remaining, frames - position);
			for (int i = 0; i < chunk; i++) {
				float value = note[source + i];
				left[position + i] += value * gainLeft;
				right[position + i] += value * gainRight;
			}
			source += chunk;
			remaining -= chunk;
			position = 0;
		}
	}

	// ---------------------------------------------------------------- reverb

	/**
	 * Render-local reverb tables and overlap-add convolution. The tables live only for the duration of one render;
	 * nothing is retained in static fields after {@link NoteBlockSynth#render} returns.
	 */
	private static final class ReverbTables {
		private final int fftSize;
		private final int half;
		private final int blockSize;
		private final float[] twiddleRe;
		private final float[] twiddleIm;
		private final float[] cosN;
		private final float[] sinN;
		private final float[] irLeftRe;
		private final float[] irLeftIm;
		private final float[] irRightRe;
		private final float[] irRightIm;

		static ReverbTables create(int fftSize, BooleanSupplier cancelled) {
			if (cancelled.getAsBoolean()) return null;
			ReverbTables tables = new ReverbTables(fftSize);
			return tables.initialize(cancelled) ? tables : null;
		}

		private ReverbTables(int fftSize) {
			this.fftSize = fftSize;
			this.half = fftSize >> 1;
			this.blockSize = fftSize - REVERB_IR_FRAMES + 1;
			this.twiddleRe = new float[half];
			this.twiddleIm = new float[half];
			this.cosN = new float[half + 1];
			this.sinN = new float[half + 1];
			this.irLeftRe = new float[half + 1];
			this.irLeftIm = new float[half + 1];
			this.irRightRe = new float[half + 1];
			this.irRightIm = new float[half + 1];
		}

		private boolean initialize(BooleanSupplier cancelled) {
			int offset = 0;
			for (int length = 2; length <= half; length <<= 1) {
				int step = length >> 1;
				for (int j = 0; j < step; j++) {
					if ((j & 4095) == 0 && cancelled.getAsBoolean()) return false;
					double angle = -2.0 * Math.PI * j / length;
					twiddleRe[offset + j] = (float) StrictMath.cos(angle);
					twiddleIm[offset + j] = (float) StrictMath.sin(angle);
				}
				offset += step;
			}
			for (int k = 0; k <= half; k++) {
				if ((k & 4095) == 0 && cancelled.getAsBoolean()) return false;
				double angle = 2.0 * Math.PI * k / fftSize;
				cosN[k] = (float) StrictMath.cos(angle);
				sinN[k] = (float) StrictMath.sin(angle);
			}

			SplitMix64 random = new SplitMix64(REVERB_SEED);
			float[] scratchRe = new float[half];
			float[] scratchIm = new float[half];
			float[] left = buildImpulseResponse(random, cancelled);
			if (left == null || cancelled.getAsBoolean()) return false;
			forwardRealSpectrum(left, irLeftRe, irLeftIm, scratchRe, scratchIm);
			if (cancelled.getAsBoolean()) return false;
			float[] right = buildImpulseResponse(random, cancelled);
			if (right == null || cancelled.getAsBoolean()) return false;
			forwardRealSpectrum(right, irRightRe, irRightIm, scratchRe, scratchIm);
			return !cancelled.getAsBoolean();
		}

		private float[] buildImpulseResponse(SplitMix64 random, BooleanSupplier cancelled) {
			double decay = 6.9 / (REVERB_SECONDS * 0.45);
			double sampleSeconds = 1.0 / OUTPUT_SAMPLE_RATE;
			Biquad lowpass = Biquad.lowPass(12_500.0);
			double[] filtered = new double[REVERB_IR_FRAMES];
			double energy = 0.0;
			for (int i = 0; i < REVERB_IR_FRAMES; i++) {
				if ((i & 4095) == 0 && cancelled.getAsBoolean()) return null;
				double envelope = StrictMath.exp(-decay * i * sampleSeconds);
				double value = lowpass.process(random.nextGaussian() * envelope);
				filtered[i] = value;
				energy += value * value;
			}
			double normalization = energy > 0.0 ? 1.0 / Math.sqrt(energy) : 1.0;
			float[] padded = new float[fftSize];
			for (int i = 0; i < REVERB_IR_FRAMES; i++) padded[i] = (float) (filtered[i] * normalization);
			return padded;
		}

		private boolean addCircularReverb(float[][] mix, int frames, BooleanSupplier cancelled) {
			float[] zRe = new float[half];
			float[] zIm = new float[half];
			float[] pRe = new float[half + 1];
			float[] pIm = new float[half + 1];
			float[] block = new float[fftSize];
			float[] wet = new float[frames];

			for (int ch = 0; ch < 2; ch++) {
				if (cancelled.getAsBoolean()) return false;
				float[] input = mix[ch];
				float[] irRe = ch == 0 ? irLeftRe : irRightRe;
				float[] irIm = ch == 0 ? irLeftIm : irRightIm;
				for (int blockStart = 0; blockStart < frames; blockStart += blockSize) {
					if (cancelled.getAsBoolean()) return false;
					int blockLength = Math.min(blockSize, frames - blockStart);
					packRealBlock(input, blockStart, blockLength, zRe, zIm);
					fftComplex(zRe, zIm, false, twiddleRe, twiddleIm);

					float z0Re = zRe[0];
					float z0Im = zIm[0];
					float x0 = z0Re + z0Im;
					float xNyquist = z0Re - z0Im;
					pRe[0] = x0 * irRe[0];
					pIm[0] = 0.0f;
					pRe[half] = xNyquist * irRe[half];
					pIm[half] = 0.0f;
					for (int k = 1; k < half; k++) {
						if ((k & 32767) == 0 && cancelled.getAsBoolean()) return false;
						int mirror = half - k;
						float zr = zRe[k];
						float zi = zIm[k];
						float mr = zRe[mirror];
						float mi = zIm[mirror];
						float ar = 0.5f * (zr + mr);
						float ai = 0.5f * (zi - mi);
						float br = 0.5f * (zr - mr);
						float bi = 0.5f * (zi + mi);
						float c = cosN[k];
						float s = sinN[k];
						float tbr = c * br + s * bi;
						float tbi = c * bi - s * br;
						float xr = ar + tbi;
						float xi = ai - tbr;
						float hr = irRe[k];
						float hi = irIm[k];
						pRe[k] = xr * hr - xi * hi;
						pIm[k] = xr * hi + xi * hr;
					}

					reconstructRealSpectrum(pRe, pIm, zRe, zIm, cosN, sinN, half);
					fftComplex(zRe, zIm, true, twiddleRe, twiddleIm);
					for (int j = 0; j < half; j++) {
						block[j << 1] = zRe[j];
						block[(j << 1) + 1] = zIm[j];
					}

					int validLength = blockLength + REVERB_IR_FRAMES - 1;
					int directEnd = Math.min(frames, blockStart + validLength);
					int directLength = directEnd - blockStart;
					for (int i = 0; i < directLength; i++) {
						if ((i & 65535) == 0 && cancelled.getAsBoolean()) return false;
						wet[blockStart + i] += block[i];
					}
					int tailLength = validLength - directLength;
					int source = directLength;
					int destination = 0;
					while (tailLength > 0) {
						int chunk = Math.min(tailLength, frames - destination);
						for (int i = 0; i < chunk; i++) {
							if ((i & 65535) == 0 && cancelled.getAsBoolean()) return false;
							wet[destination + i] += block[source + i];
						}
						source += chunk;
						tailLength -= chunk;
						destination = 0;
					}
				}
				for (int i = 0; i < frames; i++) {
					if ((i & 65535) == 0 && cancelled.getAsBoolean()) return false;
					input[i] += (float) (REVERB_LEVEL * wet[i]);
					wet[i] = 0.0f;
				}
			}
			return true;
		}

		private void packRealBlock(float[] source, int offset, int length, float[] zRe, float[] zIm) {
			int pairs = length >>> 1;
			for (int j = 0; j < pairs; j++) {
				int index = offset + (j << 1);
				zRe[j] = source[index];
				zIm[j] = source[index + 1];
			}
			int used = pairs;
			if ((length & 1) != 0) {
				zRe[pairs] = source[offset + length - 1];
				zIm[pairs] = 0.0f;
				used = pairs + 1;
			}
			Arrays.fill(zRe, used, half, 0.0f);
			Arrays.fill(zIm, used, half, 0.0f);
		}

		private static void reconstructRealSpectrum(
				float[] pRe,
				float[] pIm,
				float[] zRe,
				float[] zIm,
				float[] cosN,
				float[] sinN,
				int half) {
			float p0 = pRe[0];
			float pNyquist = pRe[half];
			zRe[0] = 0.5f * (p0 + pNyquist);
			zIm[0] = 0.5f * (p0 - pNyquist);
			for (int k = 1; k < half; k++) {
				int mirror = half - k;
				float pr = pRe[k];
				float pi = pIm[k];
				float mr = pRe[mirror];
				float mi = pIm[mirror];
				float ar = 0.5f * (pr + mr);
				float ai = 0.5f * (pi - mi);
				float dr = 0.5f * (pr - mr);
				float di = 0.5f * (pi + mi);
				float c = cosN[k];
				float s = sinN[k];
				float tr = c * dr - s * di;
				float ti = c * di + s * dr;
				zRe[k] = ar - ti;
				zIm[k] = ai + tr;
			}
		}

		private void forwardRealSpectrum(float[] source, float[] outRe, float[] outIm, float[] zRe, float[] zIm) {
			for (int j = 0; j < half; j++) {
				zRe[j] = source[j << 1];
				zIm[j] = source[(j << 1) + 1];
			}
			fftComplex(zRe, zIm, false, twiddleRe, twiddleIm);
			float z0Re = zRe[0];
			float z0Im = zIm[0];
			outRe[0] = z0Re + z0Im;
			outIm[0] = 0.0f;
			outRe[half] = z0Re - z0Im;
			outIm[half] = 0.0f;
			for (int k = 1; k < half; k++) {
				int mirror = half - k;
				float zr = zRe[k];
				float zi = zIm[k];
				float mr = zRe[mirror];
				float mi = zIm[mirror];
				float ar = 0.5f * (zr + mr);
				float ai = 0.5f * (zi - mi);
				float br = 0.5f * (zr - mr);
				float bi = 0.5f * (zi + mi);
				float c = cosN[k];
				float s = sinN[k];
				float tbr = c * br + s * bi;
				float tbi = c * bi - s * br;
				outRe[k] = ar + tbi;
				outIm[k] = ai - tbr;
			}
		}
	}

	private static void fftComplex(float[] re, float[] im, boolean inverse, float[] twiddleRe, float[] twiddleIm) {
		int size = re.length;
		for (int i = 1, j = 0; i < size; i++) {
			int bit = size >> 1;
			for (; (j & bit) != 0; bit >>= 1) j ^= bit;
			j ^= bit;
			if (i < j) {
				float tempRe = re[i];
				re[i] = re[j];
				re[j] = tempRe;
				float tempIm = im[i];
				im[i] = im[j];
				im[j] = tempIm;
			}
		}
		int offset = 0;
		for (int length = 2; length <= size; length <<= 1) {
			int half = length >> 1;
			if (!inverse) {
				for (int i = 0; i < size; i += length) {
					for (int j = 0; j < half; j++) {
						float wr = twiddleRe[offset + j];
						float wi = twiddleIm[offset + j];
						int a = i + j;
						int b = a + half;
						float xr = re[b];
						float xi = im[b];
						float tr = wr * xr - wi * xi;
						float ti = wr * xi + wi * xr;
						re[b] = re[a] - tr;
						im[b] = im[a] - ti;
						re[a] += tr;
						im[a] += ti;
					}
				}
			} else {
				for (int i = 0; i < size; i += length) {
					for (int j = 0; j < half; j++) {
						float wr = twiddleRe[offset + j];
						float wi = -twiddleIm[offset + j];
						int a = i + j;
						int b = a + half;
						float xr = re[b];
						float xi = im[b];
						float tr = wr * xr - wi * xi;
						float ti = wr * xi + wi * xr;
						re[b] = re[a] - tr;
						im[b] = im[a] - ti;
						re[a] += tr;
						im[a] += ti;
					}
				}
			}
			offset += half;
		}
		if (inverse) {
			float scale = 1.0f / size;
			for (int i = 0; i < size; i++) {
				re[i] *= scale;
				im[i] *= scale;
			}
		}
	}

	private static final class SplitMix64 {
		private long state;
		private boolean hasSpare;
		private double spare;

		SplitMix64(long seed) {
			this.state = seed;
		}

		private long nextLong() {
			long z = (state += 0x9E3779B97F4A7C15L);
			z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
			z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
			return z ^ (z >>> 31);
		}

		private double nextDouble() {
			return (nextLong() >>> 11) * 0x1.0p-53;
		}

		private double nextGaussian() {
			if (hasSpare) {
				hasSpare = false;
				return spare;
			}
			double u;
			double v;
			double s;
			do {
				u = 2.0 * nextDouble() - 1.0;
				v = 2.0 * nextDouble() - 1.0;
				s = u * u + v * v;
			} while (s >= 1.0 || s == 0.0);
			double multiply = StrictMath.sqrt(-2.0 * StrictMath.log(s) / s);
			spare = v * multiply;
			hasSpare = true;
			return u * multiply;
		}
	}

	// ---------------------------------------------------------------- mastering

	private static float masterSteady(float[][] mix, int frames, BooleanSupplier cancelled) {
		double peak = 0.0;
		for (int ch = 0; ch < 2; ch++) {
			if (cancelled.getAsBoolean()) return 0.0f;
			FilterChain chain = new FilterChain();
			float[] channel = mix[ch];
			int warmupStart = Math.max(0, frames - MASTER_WARMUP_FRAMES);
			for (int i = warmupStart; i < frames; i++) chain.process(channel[i]);
			for (int i = 0; i < frames; i++) {
				if ((i & 65535) == 0 && cancelled.getAsBoolean()) return 0.0f;
				double filtered = chain.process(channel[i]);
				float shaped = (float) (Math.tanh(filtered * SATURATION_DRIVE) / TANH_DRIVE);
				channel[i] = shaped;
				double magnitude = Math.abs(shaped);
				if (magnitude > peak) peak = magnitude;
			}
		}
		if (cancelled.getAsBoolean()) return 0.0f;
		return (float) (peak > 0.0 ? NORMALIZE_PEAK / peak : 1.0);
	}

	private static byte[] toPcm16Stereo(float[][] mix, int frames, float normalization, BooleanSupplier cancelled) {
		byte[] pcm = new byte[frames * 4];
		float[] left = mix[0];
		float[] right = mix[1];
		int position = 0;
		for (int i = 0; i < frames; i++) {
			if ((i & 65535) == 0 && cancelled.getAsBoolean()) return null;
			int sampleLeft = toPcm16(left[i] * normalization);
			int sampleRight = toPcm16(right[i] * normalization);
			pcm[position] = (byte) sampleLeft;
			pcm[position + 1] = (byte) (sampleLeft >> 8);
			pcm[position + 2] = (byte) sampleRight;
			pcm[position + 3] = (byte) (sampleRight >> 8);
			position += 4;
		}
		return pcm;
	}

	private static int toPcm16(float sample) {
		int value = (int) Math.round(sample * 32767.0);
		if (value > 32767) value = 32767;
		if (value < -32768) value = -32768;
		return value;
	}

	private static final class Biquad {
		private final double b0;
		private final double b1;
		private final double b2;
		private final double a1;
		private final double a2;
		private double z1;
		private double z2;

		Biquad(double b0, double b1, double b2, double a1, double a2) {
			this.b0 = b0;
			this.b1 = b1;
			this.b2 = b2;
			this.a1 = a1;
			this.a2 = a2;
		}

		double process(double x) {
			double y = b0 * x + z1;
			z1 = b1 * x - a1 * y + z2;
			z2 = b2 * x - a2 * y;
			return y;
		}

		static Biquad highPass(double frequency) {
			double w0 = 2.0 * Math.PI * frequency / OUTPUT_SAMPLE_RATE;
			double cosine = StrictMath.cos(w0);
			double sine = StrictMath.sin(w0);
			double alpha = sine / (2.0 * (1.0 / Math.sqrt(2.0)));
			double a0 = 1.0 + alpha;
			double b0 = (1.0 + cosine) * 0.5 / a0;
			double b1 = -(1.0 + cosine) / a0;
			double b2 = b0;
			double a1 = -2.0 * cosine / a0;
			double a2 = (1.0 - alpha) / a0;
			return new Biquad(b0, b1, b2, a1, a2);
		}

		static Biquad lowPass(double frequency) {
			double w0 = 2.0 * Math.PI * frequency / OUTPUT_SAMPLE_RATE;
			double cosine = StrictMath.cos(w0);
			double sine = StrictMath.sin(w0);
			double alpha = sine / (2.0 * (1.0 / Math.sqrt(2.0)));
			double a0 = 1.0 + alpha;
			double b0 = (1.0 - cosine) * 0.5 / a0;
			double b1 = (1.0 - cosine) / a0;
			double b2 = b0;
			double a1 = -2.0 * cosine / a0;
			double a2 = (1.0 - alpha) / a0;
			return new Biquad(b0, b1, b2, a1, a2);
		}

		static Biquad peaking(double frequency, double q, double gainDb) {
			double a = StrictMath.pow(10.0, gainDb / 40.0);
			double w0 = 2.0 * Math.PI * frequency / OUTPUT_SAMPLE_RATE;
			double cosine = StrictMath.cos(w0);
			double alpha = StrictMath.sin(w0) / (2.0 * q);
			double b0 = 1.0 + alpha * a;
			double b1 = -2.0 * cosine;
			double b2 = 1.0 - alpha * a;
			double a0 = 1.0 + alpha / a;
			double a1 = -2.0 * cosine;
			double a2 = 1.0 - alpha / a;
			return new Biquad(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0);
		}
	}

	private static final class FilterChain {
		private final Biquad highPass = Biquad.highPass(34.0);
		private final Biquad lowPass = Biquad.lowPass(12_500.0);
		private final Biquad presence = Biquad.peaking(3_200.0, 1.4, -2.5);
		private final Biquad warmth = Biquad.peaking(150.0, 0.7, 1.5);

		double process(double x) {
			return warmth.process(presence.process(lowPass.process(highPass.process(x))));
		}
	}
}
