package pl.skidam.automodpack_core.audio;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.ToIntFunction;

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
	public record Sample(float[] samples, int sampleRate) {}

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

	/**
	 * Renders the bundled {@code waiting.nb} score using the supplied vanilla note-block samples; returns null when
	 * {@code cancelled} turns true.
	 */
	public static byte[] renderDefault(Map<String, Sample> samples, BooleanSupplier cancelled) throws IOException {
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
		try {
			return render(scoreStream, samples, new Poll(cancelled), reverbFftSize);
		} catch (RenderCancelled stopped) {
			return null;
		}
	}

	private static byte[] render(InputStream scoreStream, Map<String, Sample> samples, Poll poll, int reverbFftSize)
			throws IOException {
		poll.now();
		Score score = parseScore(scoreStream);
		if (samples == null) throw new IOException("Missing note block sample map");
		int frames = score.durationSeconds() * OUTPUT_SAMPLE_RATE;
		if (reverbFftSize <= REVERB_IR_FRAMES || Integer.bitCount(reverbFftSize) != 1) {
			throw new IllegalArgumentException("Reverb FFT size must be a power of two above the IR length");
		}

		float[][] baseSamples = new float[INSTRUMENT_COUNT][];
		for (int i = 0; i < INSTRUMENT_COUNT; i++) {
			String name = REQUIRED_INSTRUMENTS.get(i);
			Sample sample = samples.get(name);
			if (sample == null || sample.samples() == null || sample.samples().length == 0) {
				throw new IOException("Missing note block sample: " + name);
			}
			if (sample.sampleRate() <= 0) {
				throw new IOException("Invalid sample rate for " + name + ": " + sample.sampleRate());
			}
			baseSamples[i] = resampleToOutputRate(sample.samples(), sample.sampleRate(), poll);
		}

		float[][] mix = new float[2][frames];
		float[][][] shiftedCache = new float[INSTRUMENT_COUNT][128][];
		double framesPerTick = (60.0 / score.tempoBpm()) * OUTPUT_SAMPLE_RATE / 4.0;
		ToIntFunction<Event> start = event -> Math
				.floorMod((int) Math.round(event.tick() * framesPerTick) + event.humanize() * 2, frames);
		// Chronological placement keeps overlapping note tails in cache; the stable sort keeps the order fixed.
		for (Event event : score.events().stream().sorted(Comparator.comparingInt(start)).toList()) {
			poll.now();
			int instrument = event.instrument();
			int midi = event.midi();
			float[] shifted = shiftedCache[instrument][midi];
			if (shifted == null) {
				double factor = Math.pow(2.0, (midi - INSTRUMENT_BASE[instrument]) / 12.0);
				shifted = pitchShift(baseSamples[instrument], factor, poll);
				shiftedCache[instrument][midi] = shifted;
			}

			double clippedVelocity = Math.max(0.1, Math.min(1.0, event.velocity() / 255.0f));
			double gain = PART_GAIN[instrument] * clippedVelocity;
			double pan = PART_PAN[instrument];
			double spread = PAN_SPREAD[instrument];
			if (spread != 0.0) pan += spread * (((midi % 4) / 3.0) * 2.0 - 1.0);
			pan = Math.max(-1.0, Math.min(1.0, pan));
			double theta = (pan + 1.0) * Math.PI / 4.0;
			addCircular(mix[0], shifted, shifted.length, start.applyAsInt(event), (float) (gain * Math.cos(theta)));
			addCircular(mix[1], shifted, shifted.length, start.applyAsInt(event), (float) (gain * Math.sin(theta)));
		}

		new Reverb(reverbFftSize, poll).addTo(mix);
		return toPcm16Stereo(mix, frames, masterSteady(mix, frames, poll), poll);
	}

	/** Thrown out of a render whose player went away. */
	private static final class RenderCancelled extends RuntimeException {
		private RenderCancelled() {
			super(null, null, false, false);
		}
	}

	/** Asks now and then whether anybody still wants the render. */
	private record Poll(BooleanSupplier cancelled) {
		void now() {
			if (cancelled.getAsBoolean()) throw new RenderCancelled();
		}

		/** For a loop: asks once per 4096 steps. */
		void at(int step) {
			if ((step & 4095) == 0) now();
		}
	}

	// ---------------------------------------------------------------- score

	private record Score(int tempoBpm, int durationSeconds, List<Event> events) {}

	private record Event(int tick, int instrument, int midi, int humanize, int velocity) {}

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

		List<Event> events = new ArrayList<>(eventCount);
		int position = SCORE_HEADER_BYTES;
		for (int e = 0; e < eventCount; e++) {
			int packed = ((data[position] & 0xFF) << 16) | ((data[position + 1] & 0xFF) << 8)
					| (data[position + 2] & 0xFF);
			if ((packed & 0xF80000) != 0) throw new IOException("Reserved score bits set in event " + e);
			events.add(
					new Event(
							packed & 0x1FF, (packed >>> 9) & 0x7, (packed >>> 12) & 0x7F, data[position + 3],
							data[position + 4] & 0xFF));
			position += SCORE_EVENT_BYTES;
		}
		return new Score(tempoBpm, durationSeconds, events);
	}

	private static int readUnsignedShort(byte[] data, int offset) {
		return ((data[offset] & 0xFF) << 8) | (data[offset + 1] & 0xFF);
	}

	// ---------------------------------------------------------------- sampling

	private static float[] resampleToOutputRate(float[] input, int sampleRate, Poll poll) {
		if (sampleRate == OUTPUT_SAMPLE_RATE) return input;
		double step = (double) sampleRate / OUTPUT_SAMPLE_RATE;
		return resample(input, step, (int) Math.round(input.length / step), poll);
	}

	private static float[] pitchShift(float[] input, double factor, Poll poll) {
		return resample(input, factor, (int) Math.ceil(input.length / factor), poll);
	}

	private static float[] resample(float[] input, double step, int length, Poll poll) {
		float[] output = new float[Math.max(1, length)];
		for (int i = 0; i < output.length; i++) {
			poll.at(i);
			output[i] = hermite(input, i * step);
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

	/** Adds the first {@code length} samples to {@code target} from {@code start} on, going round its end. */
	private static void addCircular(float[] target, float[] source, int length, int start, float gain) {
		int position = start;
		for (int done = 0; done < length; position = 0) {
			int chunk = Math.min(length - done, target.length - position);
			for (int i = 0; i < chunk; i++) target[position + i] += source[done + i] * gain;
			done += chunk;
		}
	}

	// ---------------------------------------------------------------- reverb

	/** The reverb's tables and overlap-add convolution, which live only as long as one render. */
	private static final class Reverb {
		private final int fftSize;
		private final int half;
		private final Poll poll;
		private final float[] twiddleRe;
		private final float[] twiddleIm;
		private final float[] cosN;
		private final float[] sinN;
		private final Spectrum[] impulses;
		/** Scratch: a real block packed into half as many complex values. */
		private final float[] zRe;
		private final float[] zIm;

		/** The bins of a real signal, from 0 to the Nyquist frequency. */
		private record Spectrum(float[] re, float[] im) {}

		private Reverb(int fftSize, Poll poll) {
			this.fftSize = fftSize;
			this.half = fftSize >> 1;
			this.poll = poll;
			this.twiddleRe = new float[half];
			this.twiddleIm = new float[half];
			this.cosN = new float[half + 1];
			this.sinN = new float[half + 1];
			this.zRe = new float[half];
			this.zIm = new float[half];
			int offset = 0;
			for (int length = 2; length <= half; length <<= 1) {
				int step = length >> 1;
				for (int j = 0; j < step; j++) {
					poll.at(j);
					double angle = -2.0 * Math.PI * j / length;
					twiddleRe[offset + j] = (float) StrictMath.cos(angle);
					twiddleIm[offset + j] = (float) StrictMath.sin(angle);
				}
				offset += step;
			}
			for (int k = 0; k <= half; k++) {
				poll.at(k);
				double angle = 2.0 * Math.PI * k / fftSize;
				cosN[k] = (float) StrictMath.cos(angle);
				sinN[k] = (float) StrictMath.sin(angle);
			}
			SplitMix64 random = new SplitMix64(REVERB_SEED);
			this.impulses = new Spectrum[2];
			for (int ch = 0; ch < 2; ch++) {
				impulses[ch] = new Spectrum(new float[half + 1], new float[half + 1]);
				forward(buildImpulseResponse(random), 0, REVERB_IR_FRAMES, impulses[ch]);
			}
		}

		private float[] buildImpulseResponse(SplitMix64 random) {
			double decay = 6.9 / (REVERB_SECONDS * 0.45);
			double sampleSeconds = 1.0 / OUTPUT_SAMPLE_RATE;
			Biquad lowpass = Biquad.lowPass(12_500.0);
			double[] filtered = new double[REVERB_IR_FRAMES];
			double energy = 0.0;
			for (int i = 0; i < REVERB_IR_FRAMES; i++) {
				poll.at(i);
				double envelope = StrictMath.exp(-decay * i * sampleSeconds);
				double value = lowpass.process(random.nextGaussian() * envelope);
				filtered[i] = value;
				energy += value * value;
			}
			double normalization = energy > 0.0 ? 1.0 / Math.sqrt(energy) : 1.0;
			float[] response = new float[REVERB_IR_FRAMES];
			for (int i = 0; i < REVERB_IR_FRAMES; i++) response[i] = (float) (filtered[i] * normalization);
			return response;
		}

		private void addTo(float[][] mix) {
			int frames = mix[0].length;
			int blockSize = fftSize - REVERB_IR_FRAMES + 1;
			float[] block = new float[fftSize];
			Spectrum spectrum = new Spectrum(new float[half + 1], new float[half + 1]);
			for (int ch = 0; ch < 2; ch++) {
				float[] input = mix[ch];
				float[] wet = new float[frames];
				for (int blockStart = 0; blockStart < frames; blockStart += blockSize) {
					int blockLength = Math.min(blockSize, frames - blockStart);
					forward(input, blockStart, blockLength, spectrum);
					multiply(spectrum, impulses[ch]);
					inverse(spectrum, block);
					poll.now();
					addCircular(wet, block, blockLength + REVERB_IR_FRAMES - 1, blockStart, 1.0f);
				}
				for (int i = 0; i < frames; i++) input[i] += (float) (REVERB_LEVEL * wet[i]);
			}
		}

		private void multiply(Spectrum target, Spectrum by) {
			for (int k = 0; k <= half; k++) {
				float re = target.re[k];
				float im = target.im[k];
				target.re[k] = re * by.re[k] - im * by.im[k];
				target.im[k] = re * by.im[k] + im * by.re[k];
			}
		}

		/** The spectrum of {@code length} samples, padded with silence to the transform's size. */
		private void forward(float[] source, int offset, int length, Spectrum out) {
			int pairs = length >>> 1;
			for (int j = 0; j < pairs; j++) {
				zRe[j] = source[offset + (j << 1)];
				zIm[j] = source[offset + (j << 1) + 1];
			}
			Arrays.fill(zRe, pairs, half, 0.0f);
			Arrays.fill(zIm, pairs, half, 0.0f);
			if ((length & 1) != 0) zRe[pairs] = source[offset + length - 1];
			fftComplex(zRe, zIm, false);
			out.re[0] = zRe[0] + zIm[0];
			out.im[0] = 0.0f;
			out.re[half] = zRe[0] - zIm[0];
			out.im[half] = 0.0f;
			for (int k = 1; k < half; k++) {
				poll.at(k);
				int mirror = half - k;
				float ar = 0.5f * (zRe[k] + zRe[mirror]);
				float ai = 0.5f * (zIm[k] - zIm[mirror]);
				float br = 0.5f * (zRe[k] - zRe[mirror]);
				float bi = 0.5f * (zIm[k] + zIm[mirror]);
				float tbr = cosN[k] * br + sinN[k] * bi;
				float tbi = cosN[k] * bi - sinN[k] * br;
				out.re[k] = ar + tbi;
				out.im[k] = ai - tbr;
			}
		}

		private void inverse(Spectrum spectrum, float[] out) {
			float[] re = spectrum.re;
			float[] im = spectrum.im;
			zRe[0] = 0.5f * (re[0] + re[half]);
			zIm[0] = 0.5f * (re[0] - re[half]);
			for (int k = 1; k < half; k++) {
				int mirror = half - k;
				float ar = 0.5f * (re[k] + re[mirror]);
				float ai = 0.5f * (im[k] - im[mirror]);
				float dr = 0.5f * (re[k] - re[mirror]);
				float di = 0.5f * (im[k] + im[mirror]);
				float tr = cosN[k] * dr - sinN[k] * di;
				float ti = cosN[k] * di + sinN[k] * dr;
				zRe[k] = ar - ti;
				zIm[k] = ai + tr;
			}
			fftComplex(zRe, zIm, true);
			for (int j = 0; j < half; j++) {
				out[j << 1] = zRe[j];
				out[(j << 1) + 1] = zIm[j];
			}
		}

		private void fftComplex(float[] re, float[] im, boolean inverse) {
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
			float direction = inverse ? -1.0f : 1.0f;
			int offset = 0;
			for (int length = 2; length <= size; length <<= 1) {
				int step = length >> 1;
				for (int i = 0; i < size; i += length) {
					for (int j = 0; j < step; j++) {
						float wr = twiddleRe[offset + j];
						float wi = direction * twiddleIm[offset + j];
						int a = i + j;
						int b = a + step;
						float tr = wr * re[b] - wi * im[b];
						float ti = wr * im[b] + wi * re[b];
						re[b] = re[a] - tr;
						im[b] = im[a] - ti;
						re[a] += tr;
						im[a] += ti;
					}
				}
				offset += step;
			}
			if (!inverse) return;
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

	private static float masterSteady(float[][] mix, int frames, Poll poll) {
		double peak = 0.0;
		for (float[] channel : mix) {
			FilterChain chain = new FilterChain();
			for (int i = Math.max(0, frames - MASTER_WARMUP_FRAMES); i < frames; i++) chain.process(channel[i]);
			for (int i = 0; i < frames; i++) {
				poll.at(i);
				channel[i] = (float) (Math.tanh(chain.process(channel[i]) * SATURATION_DRIVE) / TANH_DRIVE);
				peak = Math.max(peak, Math.abs(channel[i]));
			}
		}
		return (float) (peak > 0.0 ? NORMALIZE_PEAK / peak : 1.0);
	}

	private static byte[] toPcm16Stereo(float[][] mix, int frames, float normalization, Poll poll) {
		ByteBuffer pcm = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < frames; i++) {
			poll.at(i);
			for (float[] channel : mix) pcm.putShort(toPcm16(channel[i] * normalization));
		}
		return pcm.array();
	}

	private static short toPcm16(float sample) {
		return (short) Math.max(-32768, Math.min(32767, Math.round(sample * 32767.0)));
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
			return pass(frequency, true);
		}

		static Biquad lowPass(double frequency) {
			return pass(frequency, false);
		}

		private static Biquad pass(double frequency, boolean high) {
			double w0 = 2.0 * Math.PI * frequency / OUTPUT_SAMPLE_RATE;
			double cosine = StrictMath.cos(w0);
			double alpha = StrictMath.sin(w0) / (2.0 * (1.0 / Math.sqrt(2.0)));
			double a0 = 1.0 + alpha;
			double edge = high ? 1.0 + cosine : 1.0 - cosine;
			double b0 = edge * 0.5 / a0;
			return new Biquad(b0, (high ? -edge : edge) / a0, b0, -2.0 * cosine / a0, (1.0 - alpha) / a0);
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
