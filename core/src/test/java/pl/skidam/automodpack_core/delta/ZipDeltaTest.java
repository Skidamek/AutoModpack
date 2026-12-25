package pl.skidam.automodpack_core.delta;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
import java.util.concurrent.atomic.AtomicInteger;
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
	void theOldDirectorySizesTheOneRequestThatCarriesALargeNewDirectory() throws Exception {
		Random random = new Random(17);
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (int i = 0; i < 6000; i++) {
			byte[] asset = new byte[512];
			random.nextBytes(asset);
			files.put("assets/minecraft/textures/block/generated/" + i + ".png", asset);
		}
		Map<String, byte[]> bumped = new LinkedHashMap<>(files);
		bumped.put("assets/minecraft/textures/block/generated/0.png", new byte[]{1});
		byte[] target = archive(bumped, false, null);
		assertTrue(target.length - directoryOffset(target) > 512 * 1024, "past any small fixed tail");

		Rebuild rebuild = rebuild(archive(files, false, null), target);

		assertArrayEquals(target, rebuild.output);
		assertEquals(2, rebuild.requests.size(), "one tail request, then the one changed entry");
		assertTrue(rebuild.requests.get(0)[0] <= directoryOffset(target));
	}

	@Test
	void aDirectoryThatOutgrewTheOldOneIsFetchedInASecondTailRequest() throws Exception {
		Random random = new Random(23);
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (int i = 0; i < 40; i++) {
			byte[] asset = new byte[64 * 1024];
			random.nextBytes(asset);
			files.put("assets/" + i + ".ogg", asset);
		}
		Map<String, byte[]> bumped = new LinkedHashMap<>(files);
		for (int i = 0; i < 2000; i++) bumped.put("data/" + i + ".json", new byte[]{(byte) i, (byte) (i >> 8)});
		byte[] target = archive(bumped, false, null);

		Rebuild rebuild = rebuild(archive(files, false, null), target);

		assertTrue(rebuild.reused > target.length / 2);
		assertArrayEquals(target, rebuild.output);
		assertTrue(rebuild.requests.get(0)[0] > directoryOffset(target), "the first request missed the grown part");
		assertEquals(directoryOffset(target), rebuild.requests.get(1)[0], "the second request starts at the directory");
		assertEquals(rebuild.requests.get(0)[0], rebuild.requests.get(1)[1], "and fetches no byte twice");
	}

	@Test
	void aFarLargerOldDirectoryNeverAsksForMoreThanAThirdOfTheTarget() {
		assertEquals(1_000_000, ZipDelta.tailProbe(50_000_000, 3_000_000));
		assertEquals(80_000 + 10_000 + ZipDelta.TAIL_HEADROOM_BYTES, ZipDelta.tailProbe(80_000, 3_000_000));
		assertEquals(
				4_600_000 + ZipDelta.MAX_TAIL_GROWTH_BYTES + ZipDelta.TAIL_HEADROOM_BYTES,
				ZipDelta.tailProbe(4_600_000, 140_000_000), "cobblemon's directory");
	}

	@Test
	void anOldFileThatIsNoArchiveSendsNoRequest() throws Exception {
		Path base = directory.resolve("not-an-archive.jar");
		Files.write(base, new byte[2 * 1024 * 1024]);
		assertThrows(
				IOException.class,
				() -> ZipDelta.build(base, directory.resolve("never-built"), 2 * 1024 * 1024, "", ranges -> {
					throw new AssertionError("nothing can be reused, so nothing may be fetched for it");
				}));
	}

	@Test
	void onlyAPayloadCopiedWithoutItsHeaderAsksWhereItStarts() throws Exception {
		Map<String, byte[]> files = randomFiles(new Random(29), 50);
		Map<String, byte[]> renamed = new LinkedHashMap<>();
		files.forEach((name, content) -> {
			// The fixture picks the method by name, so a rename that keeps the payload keeps that pick.
			String moved = "moved/" + name;
			while (stored(moved) != stored(name)) moved += "_";
			renamed.put(renamed.size() < 3 ? moved : name, content);
		});

		assertEquals(0, payloadStartsAsked(archive(files, false, null), archive(files, false, "rebuilt")));
		assertEquals(3, payloadStartsAsked(archive(files, false, null), archive(renamed, false, null)));
	}

	/** How many old local headers planning {@code target} from {@code base} reads. */
	private int payloadStartsAsked(byte[] base, byte[] target) throws IOException {
		List<ZipDirectory.Entry> old = entries(base);
		List<ZipDirectory.Entry> entries = entries(target);
		AtomicInteger asked = new AtomicInteger();
		long offset = directoryOffset(target);
		ZipDeltaPlan.plan(entries, offset, offset, ZipDelta.baseData(old, directoryOffset(base), entries), entry -> {
			asked.incrementAndGet();
			return entry.localOffset() + ZipDirectory.LOCAL_HEADER_BYTES + entry.name().length;
		});
		return asked.get();
	}

	private List<ZipDirectory.Entry> entries(byte[] archive) throws IOException {
		try (FileChannel channel = FileChannel.open(written(archive), StandardOpenOption.READ)) {
			return ZipDirectory.entries(channel, ZipDirectory.locate(channel, archive.length, 0));
		}
	}

	private long directoryOffset(byte[] archive) throws IOException {
		try (FileChannel channel = FileChannel.open(written(archive), StandardOpenOption.READ)) {
			return ZipDirectory.locate(channel, archive.length, 0).offset();
		}
	}

	private Path written(byte[] archive) throws IOException {
		return Files.write(directory.resolve("archive-" + System.nanoTime()), archive);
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

	@Test
	void eligibleAcceptsJarZipMrpackAndLitemod() {
		assertTrue(ZipDelta.eligible("mods/a.jar", ZipDelta.MIN_BYTES));
		assertTrue(ZipDelta.eligible("resourcepacks/a.zip", ZipDelta.MIN_BYTES));
		assertTrue(ZipDelta.eligible("packs/a.mrpack", ZipDelta.MIN_BYTES));
		assertTrue(ZipDelta.eligible("mods/a.litemod", ZipDelta.MIN_BYTES));
		assertFalse(ZipDelta.eligible("config/a.toml", ZipDelta.MIN_BYTES));
		assertFalse(ZipDelta.eligible("mods/a.jar", ZipDelta.MIN_BYTES - 1));
	}

	@Test
	void differingLfhAndCdExtraFieldsRebuildByteExactViaLocalBlockReuse() throws Exception {
		// Simulate Info-ZIP 0x5455 where LFH carries 9-byte extra and CD carries 5-byte extra: Case B local-block reuse
		// must copy the exact local entry without synthesizing a mismatched LFH.
		byte[] base = archiveWithMismatchedExtra(120, 0);
		byte[] target = archiveWithMismatchedExtra(120, 5);
		Rebuild rebuild = rebuild(base, target);
		assertTrue(
				rebuild.reused > target.length / 2,
				"expected high reuse on mismatched LFH/CD extras: " + rebuild.reused);
		assertArrayEquals(target, rebuild.output);
	}

	@Test
	void encryptedArchiveEntryIsRefusedUpFront() throws Exception {
		byte[] archive = archive(randomFiles(new Random(19), 40), false, null);
		// Flip general purpose bit 0 (encrypted) on the first central directory header.
		int cdSig = findSignature(archive, 0x02014b50);
		archive[cdSig + 8] |= 1;
		Path file = directory.resolve("encrypted.zip");
		Files.write(file, archive);
		try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
			ZipDirectory.Location loc = ZipDirectory.locate(ch, archive.length, 0);
			IOException thrown = assertThrows(IOException.class, () -> ZipDirectory.entries(ch, loc));
			assertTrue(thrown.getMessage().contains("Encrypted"), thrown::getMessage);
		}
	}

	private static int findSignature(byte[] data, int sig) {
		for (int i = 0; i <= data.length - 4; i++) {
			int value = (data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8) | ((data[i + 2] & 0xFF) << 16)
					| ((data[i + 3] & 0xFF) << 24);
			if (value == sig) return i;
		}
		throw new IllegalStateException("Signature not found");
	}

	private static byte[] archiveWithMismatchedExtra(int count, int changed) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ByteArrayOutputStream cd = new ByteArrayOutputStream();
		byte[] lfhExtra = new byte[]{0x55, 0x54, 5, 0, 1, 1, 2, 3, 4}; // 9-byte Info-ZIP LFH extra
		byte[] cdExtra = new byte[]{0x55, 0x54, 1, 0, 1}; // 5-byte Info-ZIP CD extra
		CRC32 crc = new CRC32();
		for (int i = 0; i < count; i++) {
			byte[] name = ("assets/file_" + i + ".bin").getBytes(StandardCharsets.UTF_8);
			byte[] payload = new byte[4096];
			new Random(i < changed ? 9999L + i : 100L + i).nextBytes(payload);
			crc.reset();
			crc.update(payload);
			int offset = out.size();
			ByteBuffer lfh = ByteBuffer.allocate(30 + name.length + lfhExtra.length).order(ByteOrder.LITTLE_ENDIAN);
			lfh.putInt(0x04034b50)
					.putShort((short) 20)
					.putShort((short) 0)
					.putShort((short) 0)
					.putShort((short) 0)
					.putShort((short) 0)
					.putInt((int) crc.getValue())
					.putInt(payload.length)
					.putInt(payload.length)
					.putShort((short) name.length)
					.putShort((short) lfhExtra.length)
					.put(name)
					.put(lfhExtra);
			out.write(lfh.array());
			out.write(payload);

			ByteBuffer cdh = ByteBuffer.allocate(46 + name.length + cdExtra.length).order(ByteOrder.LITTLE_ENDIAN);
			cdh.putInt(0x02014b50)
					.putShort((short) 20)
					.putShort((short) 20)
					.putShort((short) 0)
					.putShort((short) 0)
					.putShort((short) 0)
					.putShort((short) 0)
					.putInt((int) crc.getValue())
					.putInt(payload.length)
					.putInt(payload.length)
					.putShort((short) name.length)
					.putShort((short) cdExtra.length)
					.putShort((short) 0)
					.putShort((short) 0)
					.putShort((short) 0)
					.putInt(0)
					.putInt(offset)
					.put(name)
					.put(cdExtra);
			cd.write(cdh.array());
		}
		int cdOffset = out.size();
		byte[] cdBytes = cd.toByteArray();
		out.write(cdBytes);
		ByteBuffer eocd = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
		eocd.putInt(0x06054b50)
				.putShort((short) 0)
				.putShort((short) 0)
				.putShort((short) count)
				.putShort((short) count)
				.putInt(cdBytes.length)
				.putInt(cdOffset)
				.putShort((short) 0);
		out.write(eocd.array());
		return out.toByteArray();
	}

	private static boolean stored(String name) {
		return Math.floorMod(name.hashCode(), 5) == 0;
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
				if (stored(file.getKey())) {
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
