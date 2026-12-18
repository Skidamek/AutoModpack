package pl.skidam.automodpack_core.delta;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Rebuilds archives the JDK's ZipOutputStream writes - the writer behind most real mod jars, with its signed data
 * descriptors - plus STORED entries and extended-timestamp extras, from an older version of themselves.
 */
class ZipDeltaTest {
	@TempDir
	Path directory;

	@Test
	void aRebuildIsSkippedOnlyWhereTheGridMeasuredItLosing() {
		// The netem grid over live Modrinth: per-file rate and minimum round trip as the client measured them.
		long ms250 = 261_000_000L;
		long ms100 = 111_000_000L;
		double fast = 11_000_000;
		assertFalse(ZipDelta.pays(1_136_818, fast, ms250), "cloth-config: 570 ms rebuilt, 367 whole");
		assertFalse(ZipDelta.pays(3_216_635, fast, ms250), "iris: 857 ms rebuilt, 544 whole");
		assertTrue(ZipDelta.pays(7_149_619, fast, ms250), "jei: a tie, 882 against 874");
		assertTrue(ZipDelta.pays(32_189_889, fast, ms250), "create: 1006 ms rebuilt, 2979 whole");
		assertFalse(ZipDelta.pays(1_136_818, fast, ms100), "cloth-config: 271 ms rebuilt, 223 whole");
		assertTrue(ZipDelta.pays(1_136_818, 2_400_000, ms250), "at 20 Mbit cloth-config rebuilt in 649 ms, 750 whole");
		assertTrue(ZipDelta.pays(1_136_818, 240_000, ms250), "at 2 Mbit every pair rebuilt faster");
		assertTrue(ZipDelta.pays(1_136_818, 0, ms250), "an unmeasured rate tries the rebuild");
		assertTrue(ZipDelta.pays(1_136_818, fast, -1), "an unmeasured round trip tries the rebuild");
	}

	@Test
	void aVersionBumpRebuildsExactlyFromTheOldArchiveForEveryWriterShape() throws Exception {
		for (long seed = 0; seed < 40; seed++) {
			Random random = new Random(seed);
			boolean timestamps = random.nextBoolean();
			Map<String, byte[]> files = randomFiles(random, 60 + random.nextInt(200));
			Map<String, byte[]> bumped = bump(random, files, 0.15);
			byte[] base = archive(files, timestamps, random.nextBoolean() ? "build " + seed : null);
			byte[] target = archive(bumped, timestamps, random.nextBoolean() ? "build " + (seed + 1) : null);

			Rebuild rebuild = rebuild(base, target);

			assertTrue(rebuild.reused > 0, "seed " + seed + ": an archive with 85% of its entries unchanged rebuilds");
			assertArrayEquals(target, rebuild.output, "seed " + seed);
			assertEquals(
					target.length - rebuild.reused, rebuild.fetched.get(), "seed " + seed + ": reused + wire = size");
		}
	}

	@Test
	void anUnrelatedArchiveIsRefusedBeforeAnyBodyRangeIsFetched() throws Exception {
		Random random = new Random(7);
		byte[] base = archive(randomFiles(random, 200), false, null);
		byte[] target = archive(randomFiles(random, 200), false, null);

		Rebuild rebuild = rebuild(base, target);

		assertEquals(-1, rebuild.reused);
		assertEquals(1, rebuild.requests.size(), "only the tail request ran: " + rebuild.requests.size());
	}

	@Test
	void aTargetThatIsNoArchiveFailsInsteadOfGuessing() throws Exception {
		Random random = new Random(3);
		byte[] base = archive(randomFiles(random, 50), false, null);
		byte[] target = new byte[2 * 1024 * 1024];
		random.nextBytes(target);
		assertThrows(IOException.class, () -> rebuild(base, target));
	}

	@Test
	void aZip64DirectoryParsesAndRebuilds() throws Exception {
		// Past 65_535 entries the JDK writes the Zip64 end records, the layout of the largest resource packs.
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (int i = 0; i < 70_000; i++) files.put("e/" + i, ("entry " + i).getBytes(StandardCharsets.UTF_8));
		Map<String, byte[]> bumped = new LinkedHashMap<>(files);
		bumped.put("e/12345", "changed".getBytes(StandardCharsets.UTF_8));
		byte[] target = archive(bumped, false, null);

		Rebuild rebuild = rebuild(archive(files, false, null), target);

		assertTrue(rebuild.reused > 0);
		assertArrayEquals(target, rebuild.output);
	}

	@Test
	void capKeepsTheWidestGapsAndCoversEveryRange() {
		Random random = new Random(11);
		for (int round = 0; round < 200; round++) {
			List<long[]> ranges = new ArrayList<>();
			long at = random.nextInt(1000);
			for (int i = 0, count = 1 + random.nextInt(60); i < count; i++) {
				long end = at + 1 + random.nextInt(5000);
				ranges.add(new long[]{at, end});
				at = end + 1 + random.nextInt(200_000);
			}
			List<long[]> capped = ZipDeltaPlan.cap(ranges);
			assertTrue(capped.size() <= ZipDeltaPlan.MAX_RANGES);
			for (long[] range : ranges) {
				assertTrue(
						capped.stream().anyMatch(c -> c[0] <= range[0] && range[1] <= c[1]),
						"every requested byte stays requested");
			}
			// Merging may only bridge gaps no wider than the narrowest gap the cap kept.
			long narrowestKept = Long.MAX_VALUE;
			for (int i = 0; i + 1 < capped.size(); i++) {
				narrowestKept = Math.min(narrowestKept, capped.get(i + 1)[0] - capped.get(i)[1]);
			}
			for (int i = 0; i + 1 < ranges.size(); i++) {
				long gap = ranges.get(i + 1)[0] - ranges.get(i)[1];
				int index = i;
				boolean bridged = capped.stream()
						.anyMatch(c -> c[0] <= ranges.get(index)[0] && ranges.get(index + 1)[1] <= c[1]);
				if (bridged) assertTrue(gap <= narrowestKept, "a bridged gap is never wider than a kept one");
			}
		}
	}

	private record Rebuild(long reused, byte[] output, AtomicLong fetched, List<long[]> requests) {}

	private Rebuild rebuild(byte[] base, byte[] target) throws Exception {
		Path baseFile = directory.resolve("base-" + System.nanoTime());
		Files.write(baseFile, base);
		Path output = directory.resolve("out-" + System.nanoTime()).resolve("rebuild");
		Files.createDirectories(output.getParent());
		AtomicLong fetched = new AtomicLong();
		List<long[]> requests = new ArrayList<>();
		long reused = ZipDelta.build(baseFile, output, target.length, HashUtils.sha1(target), ranges -> {
			long previousEnd = -1;
			for (long[] range : ranges) {
				assertTrue(
						range[0] > previousEnd && range[0] < range[1] && range[1] <= target.length,
						"sorted, disjoint, inside");
				previousEnd = range[1];
				requests.add(range);
				fetched.addAndGet(range[1] - range[0]);
				try (FileChannel channel = FileChannel
						.open(output, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
					channel.write(ByteBuffer.wrap(target, (int) range[0], (int) (range[1] - range[0])), range[0]);
				}
			}
		});
		return new Rebuild(reused, reused >= 0 ? Files.readAllBytes(output) : null, fetched, requests);
	}

	/** Compressible files the size of real class entries: a few KiB compressed. */
	private static Map<String, byte[]> randomFiles(Random random, int count) {
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (int i = 0; i < count; i++) {
			files.put("pkg/" + Long.toHexString(random.nextLong()) + ".class", content(random));
		}
		return files;
	}

	private static byte[] content(Random random) {
		StringBuilder text = new StringBuilder();
		for (int i = 0, words = 10 + random.nextInt(1500); i < words; i++) {
			text.append("token").append(random.nextInt(random.nextBoolean() ? 50 : 100_000)).append(' ');
		}
		return text.toString().getBytes(StandardCharsets.UTF_8);
	}

	/** A release's worth of change: edited, added, removed and reordered entries. */
	private static Map<String, byte[]> bump(Random random, Map<String, byte[]> files, double churn) {
		List<Map.Entry<String, byte[]>> entries = new ArrayList<>(files.entrySet());
		Map<String, byte[]> bumped = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> entry : entries) {
			double roll = random.nextDouble();
			if (roll < churn / 3) continue;
			bumped.put(entry.getKey(), roll < churn ? content(random) : entry.getValue());
		}
		for (int i = 0; i < entries.size() * churn / 3; i++) bumped.put("new/" + i + ".class", content(random));
		if (random.nextBoolean()) {
			List<Map.Entry<String, byte[]>> shuffled = new ArrayList<>(bumped.entrySet());
			Collections.shuffle(shuffled, random);
			bumped = new LinkedHashMap<>();
			for (Map.Entry<String, byte[]> entry : shuffled) bumped.put(entry.getKey(), entry.getValue());
		}
		return bumped;
	}

	/** About a fifth of the files STORED (no data descriptor), chosen by name as a real build does, the rest DEFLATED with ZipOutputStream's signed descriptor. */
	private static byte[] archive(Map<String, byte[]> files, boolean timestamps, String comment) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			if (comment != null) zip.setComment(comment);
			for (Map.Entry<String, byte[]> file : files.entrySet()) {
				ZipEntry entry = new ZipEntry(file.getKey());
				entry.setTime(1_700_000_000_000L);
				if (timestamps) entry.setLastModifiedTime(FileTime.fromMillis(1_700_000_000_000L));
				if (Math.floorMod(file.getKey().hashCode(), 5) == 0) {
					CRC32 crc = new CRC32();
					crc.update(file.getValue());
					entry.setMethod(ZipEntry.STORED);
					entry.setSize(file.getValue().length);
					entry.setCrc(crc.getValue());
				}
				zip.putNextEntry(entry);
				zip.write(file.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
