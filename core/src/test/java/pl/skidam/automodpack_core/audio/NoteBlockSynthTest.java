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
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** The bundled waiting score parses cleanly and the pure-Java synth renders a seamless, deterministic loop. */
class NoteBlockSynthTest {
	private static final int EXPECTED_FRAMES = 56 * NoteBlockSynth.OUTPUT_SAMPLE_RATE;

	@Test
	void rendersDeterministicSeamlessLoopWithinBudget() throws IOException {
		Map<String, NoteBlockSynth.Sample> samples = syntheticSamples();
		Path score = scorePath();
		byte[] first = render(score, samples);
		byte[] second = render(score, samples);

		assertEquals(EXPECTED_FRAMES * 4, first.length);
		assertArrayEquals(first, second, "render must be byte-for-byte deterministic");
		double sumSquares = 0.0;
		double peak = 0.0;
		int frames = first.length / 4;
		for (int offset = 0; offset < first.length; offset += 2) {
			double level = sample(first, offset);
			sumSquares += level * level;
			peak = Math.max(peak, Math.abs(level));
		}
		int last = first.length - 4;
		double maxSeam = Math.max(
				Math.abs(sample(first, last) - sample(first, 0)), Math.abs(sample(first, last + 2) - sample(first, 2)));
		double rms = Math.sqrt(sumSquares / (frames * 2.0));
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
				maxDifference = Math.max(maxDifference, Math.abs(sample(baseline, i) - sample(other, i)) * 32767.0);
			}
			assertTrue(maxDifference < 4.5, "linear convolution equivalence: max LSB delta=" + maxDifference);
		}
	}

	private static byte[] render(Path score, Map<String, NoteBlockSynth.Sample> samples) throws IOException {
		try (InputStream input = Files.newInputStream(score)) {
			return NoteBlockSynth.render(input, samples);
		}
	}

	private static double sample(byte[] pcm, int offset) {
		return (short) ((pcm[offset] & 0xFF) | (pcm[offset + 1] << 8)) / 32767.0;
	}

	private static byte[] multiBlockScore() {
		int packed = (1 << 9) | (66 << 12);
		// Version 1, 120 BPM, 4 seconds, one event at tick 0 with full velocity.
		return new byte[]{'A', 'M', 'N', 'B', 1, 0, 120, 0, 4, 0, 1, (byte) (packed >>> 16), (byte) (packed >>> 8),
				(byte) packed, 0, (byte) 255};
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
