package pl.skidam.automodpack_core.audio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** The bundled waiting score parses cleanly and the pure-Java synth renders a seamless, deterministic loop. */
class NoteBlockSynthTest {
	private static final int[] INSTRUMENT_BASE = {42, 66, 66, 90, 42, 66, 66, 66};
	private static final int EXPECTED_FRAMES = 56 * NoteBlockSynth.OUTPUT_SAMPLE_RATE;
	private static final int EXPECTED_EVENTS = 1108;

	@Test
	void bundledScoreIsWellFormed() throws IOException {
		byte[] data = Files.readAllBytes(scorePath());
		assertTrue(data.length >= 11, "score header");
		assertEquals('A', data[0]);
		assertEquals('M', data[1]);
		assertEquals('N', data[2]);
		assertEquals('B', data[3]);
		assertEquals(1, data[4] & 0xFF);
		int tempoBpm = ((data[5] & 0xFF) << 8) | (data[6] & 0xFF);
		int durationSeconds = ((data[7] & 0xFF) << 8) | (data[8] & 0xFF);
		int eventCount = ((data[9] & 0xFF) << 8) | (data[10] & 0xFF);
		assertEquals(120, tempoBpm);
		assertEquals(56, durationSeconds);
		assertEquals(EXPECTED_EVENTS, eventCount);
		assertEquals(11 + eventCount * 5, data.length);

		boolean[] seen = new boolean[NoteBlockSynth.REQUIRED_INSTRUMENTS.size()];
		int position = 11;
		for (int event = 0; event < eventCount; event++) {
			int packed = ((data[position] & 0xFF) << 16) | ((data[position + 1] & 0xFF) << 8)
					| (data[position + 2] & 0xFF);
			assertEquals(0, packed & 0xF80000, "reserved bits clear in event " + event);
			int tick = packed & 0x1FF;
			int instrument = (packed >>> 9) & 0x7;
			int midi = (packed >>> 12) & 0x7F;
			assertTrue(tick < 56 * 4 * 4, "tick inside loop in event " + event);
			assertTrue(instrument >= 0 && instrument < seen.length);
			seen[instrument] = true;
			int base = INSTRUMENT_BASE[instrument];
			assertTrue(
					Math.abs(midi - base) <= 12, () -> "MIDI " + midi + " outside "
							+ NoteBlockSynth.REQUIRED_INSTRUMENTS.get(instrument) + " base " + base);
			int velocity = data[position + 4] & 0xFF;
			assertTrue(velocity > 0, "velocity present in event " + event);
			position += 5;
		}
		for (boolean present : seen) assertTrue(present, "every required instrument appears in the score");
	}

	@Test
	void rendersDeterministicSeamlessLoopWithinBudget() throws IOException {
		Map<String, NoteBlockSynth.Sample> samples = syntheticSamples();
		Path score = scorePath();
		byte[] first;
		long firstMillis;
		try (InputStream input = Files.newInputStream(score)) {
			long started = System.nanoTime();
			first = NoteBlockSynth.render(input, samples);
			firstMillis = (System.nanoTime() - started) / 1_000_000L;
		}
		byte[] second;
		long secondMillis;
		try (InputStream input = Files.newInputStream(score)) {
			long started = System.nanoTime();
			second = NoteBlockSynth.render(input, samples);
			secondMillis = (System.nanoTime() - started) / 1_000_000L;
		}
		System.out.printf(Locale.ROOT, "NoteBlockSynth render: first=%d ms, second=%d ms%n", firstMillis, secondMillis);

		assertEquals(EXPECTED_FRAMES * 4, first.length);
		assertArrayEquals(first, second, "render must be byte-for-byte deterministic");
		// Receipt: 620 to 760 ms per render on a loaded 2026-12-17 dev box; 2 s flaked at 2008 ms under parallel builds.
		assertTrue(firstMillis < 10_000L, "first render exceeded 10 seconds: " + firstMillis + " ms");
		assertTrue(secondMillis < 10_000L, "second render exceeded 10 seconds: " + secondMillis + " ms");

		double sumSquares = 0.0;
		double peak = 0.0;
		double maxSeam = 0.0;
		int frames = first.length / 4;
		float firstLeft = 0.0f;
		float firstRight = 0.0f;
		float lastLeft = 0.0f;
		float lastRight = 0.0f;
		for (int frame = 0; frame < frames; frame++) {
			int offset = frame * 4;
			short left = (short) ((first[offset] & 0xFF) | (first[offset + 1] << 8));
			short right = (short) ((first[offset + 2] & 0xFF) | (first[offset + 3] << 8));
			float leftFloat = left / 32767.0f;
			float rightFloat = right / 32767.0f;
			sumSquares += leftFloat * leftFloat + rightFloat * rightFloat;
			peak = Math.max(peak, Math.max(Math.abs(leftFloat), Math.abs(rightFloat)));
			if (frame == 0) {
				firstLeft = leftFloat;
				firstRight = rightFloat;
			}
			if (frame == frames - 1) {
				lastLeft = leftFloat;
				lastRight = rightFloat;
			}
		}
		maxSeam = Math.max(Math.abs(lastLeft - firstLeft), Math.abs(lastRight - firstRight));
		double rms = Math.sqrt(sumSquares / (frames * 2.0));
		System.out.printf(Locale.ROOT, "NoteBlockSynth levels: peak=%.5f rms=%.5f seam=%.5f%n", peak, rms, maxSeam);

		assertTrue(rms > 0.02, "render is audible: rms=" + rms);
		assertTrue(peak >= 0.85 && peak <= 0.90, "peak normalized near 0.89: " + peak);
		assertTrue(maxSeam < 0.05, "loop seam is near zero: " + maxSeam);
	}

	@Test
	void cancellationStopsRenderPromptly() throws IOException {
		Map<String, NoteBlockSynth.Sample> samples = syntheticSamples();
		AtomicInteger checks = new AtomicInteger();
		long started = System.nanoTime();
		byte[] cancelled;
		try (InputStream input = Files.newInputStream(scorePath())) {
			cancelled = NoteBlockSynth.render(input, samples, () -> checks.incrementAndGet() >= 25);
		}
		long millis = (System.nanoTime() - started) / 1_000_000L;
		System.out.printf(Locale.ROOT, "NoteBlockSynth cancel: %d ms, %d checks%n", millis, checks.get());
		assertNull(cancelled, "a cancelled render returns no PCM");
		assertTrue(checks.get() >= 25, "render polls the stop flag during synthesis");
		assertTrue(millis < 1_000L, "cancelled render must stop promptly: " + millis + " ms");

		long preCancelledStart = System.nanoTime();
		try (InputStream input = Files.newInputStream(scorePath())) {
			assertNull(NoteBlockSynth.render(input, samples, () -> true));
		}
		assertTrue((System.nanoTime() - preCancelledStart) / 1_000_000L < 100L, "pre-cancelled render does no work");
	}

	@Test
	void fftPartitionSizeKeepsTheSameConvolutionAcrossBlocks() throws IOException {
		Map<String, NoteBlockSynth.Sample> samples = syntheticSamples();
		// 4 s = 128000 frames, longer than the 1<<17 partition's 86273-frame block, so overlap-add spans blocks.
		byte[] score = multiBlockScore();
		byte[] baseline;
		try (InputStream input = new ByteArrayInputStream(score)) {
			baseline = NoteBlockSynth.render(input, samples, () -> false, 1 << 17);
		}
		assertEquals(4 * NoteBlockSynth.OUTPUT_SAMPLE_RATE * 4, baseline.length);
		for (int fftSize : new int[]{1 << 16, 1 << 18, 1 << 19}) {
			byte[] other;
			try (InputStream input = new ByteArrayInputStream(score)) {
				other = NoteBlockSynth.render(input, samples, () -> false, fftSize);
			}
			assertEquals(baseline.length, other.length);
			double maxDifference = 0.0;
			for (int i = 0; i < baseline.length; i += 2) {
				int base = (short) ((baseline[i] & 0xFF) | (baseline[i + 1] << 8));
				int compared = (short) ((other[i] & 0xFF) | (other[i + 1] << 8));
				maxDifference = Math.max(maxDifference, Math.abs(base - compared));
			}
			System.out.printf(
					Locale.ROOT, "NoteBlockSynth FFT equivalence 1<<17 vs %d: max LSB delta=%.0f%n", fftSize,
					maxDifference);
			assertTrue(maxDifference <= 4.0, "linear convolution equivalence: max LSB delta=" + maxDifference);
		}
	}

	private static byte[] multiBlockScore() {
		byte[] score = new byte[11 + 5];
		score[0] = 'A';
		score[1] = 'M';
		score[2] = 'N';
		score[3] = 'B';
		score[4] = 1;
		score[5] = 0;
		score[6] = 120;
		score[7] = 0;
		score[8] = 4;
		score[9] = 0;
		score[10] = 1;
		int packed = (1 << 9) | (66 << 12);
		score[11] = (byte) (packed >>> 16);
		score[12] = (byte) (packed >>> 8);
		score[13] = (byte) packed;
		score[14] = 0;
		score[15] = (byte) 255;
		return score;
	}

	private static Map<String, NoteBlockSynth.Sample> syntheticSamples() {
		Map<String, NoteBlockSynth.Sample> samples = new LinkedHashMap<>();
		int[] rates = {44_100, 48_000, 32_000, 44_100, 48_000, 32_000, 44_100, 48_000};
		for (int instrument = 0; instrument < NoteBlockSynth.REQUIRED_INSTRUMENTS.size(); instrument++) {
			int sampleRate = rates[instrument];
			int length = (int) (sampleRate * 0.45);
			float[] data = new float[length];
			double frequency = 180.0 + instrument * 47.0;
			for (int i = 0; i < length; i++) {
				double t = i / (double) sampleRate;
				double envelope = Math.exp(-7.0 * t);
				data[i] = (float) (envelope * (0.55 * Math.sin(2.0 * Math.PI * frequency * t)
						+ 0.2 * Math.sin(4.0 * Math.PI * frequency * t)));
			}
			samples.put(
					NoteBlockSynth.REQUIRED_INSTRUMENTS.get(instrument), new NoteBlockSynth.Sample(data, sampleRate));
		}
		return samples;
	}

	private static Path scorePath() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = root.getParent();
		assertTrue(root != null, "run from the checkout");
		return root.resolve("src/main/resources/assets/automodpack/sounds/music/waiting.nb");
	}
}
