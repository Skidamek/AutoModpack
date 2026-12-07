package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;

/** Pin the one-listing tile scan against the per-tile coverage rule. */
class TileScanTest {

	@Test
	void scanAgreesWithThePerTileRuleOnRandomLayouts(@TempDir Path root) throws Exception {
		for (int seed = 0; seed < 40; seed++) {
			Random random = new Random(seed);
			int tileCount = 1 + random.nextInt(5);
			long fileSize = (tileCount - 1) * (long) NetUtils.WIRE_CHUNK_BYTES + 1 + random.nextInt(NetUtils.WIRE_CHUNK_BYTES);
			Path directory = root.resolve("seed-" + seed);
			Files.createDirectories(directory);
			long[] present = new long[tileCount];
			List<Path> discarded = new ArrayList<>();
			List<Path> ignored = new ArrayList<>();
			for (int index = 0; index < tileCount; index++) {
				long start = index * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expected = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - start);
				switch (random.nextInt(7)) {
					case 0 -> {
					}
					case 1 -> {
						setLength(PartialResume.sliceFile(directory, start), expected);
						present[index] = expected;
					}
					case 2 -> {
						Path wrong = PartialResume.sliceFile(directory, start);
						setLength(wrong, expected - 1);
						discarded.add(wrong);
					}
					case 3 -> {
						long size = random.nextInt((int) expected + 1);
						setLength(PartialResume.sliceTemp(directory, start), size);
						present[index] = Math.min(size, expected - 1);
					}
					case 4 -> {
						setLength(PartialResume.sliceFile(directory, start), expected);
						setLength(PartialResume.sliceTemp(directory, start), random.nextInt((int) expected + 1));
						present[index] = expected;
					}
					case 5 -> {
						Path hostTemp = PartialResume.sliceHostTemp(directory, start);
						setLength(hostTemp, expected);
						ignored.add(hostTemp);
					}
					default -> {
						Path held = directory.resolve(".held." + UUID.randomUUID() + ".obj");
						setLength(held, expected);
						ignored.add(held);
					}
				}
			}
			setLength(directory.resolve("0007"), 12);
			setLength(directory.resolve("5" + DurableFiles.TEMPORARY_SUFFIX), 7);

			PartialResume.Tiles tiles = PartialResume.scan(directory, fileSize);
			long firstMissing = fileSize;
			boolean missing = false;
			List<long[]> remaining = new ArrayList<>();
			long total = 0;
			for (int index = 0; index < tileCount; index++) {
				long start = index * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expected = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - start);
				assertEquals(present[index], tiles.present(start), "present of tile " + index + " in seed " + seed);
				if (present[index] < expected) {
					if (!missing) {
						missing = true;
						firstMissing = start + present[index];
					}
					remaining.add(new long[]{start + present[index], start + expected - 1});
				}
				total += present[index];
			}
			assertEquals(firstMissing, tiles.nextByte(), "next byte in seed " + seed);
			assertEquals(!missing, tiles.complete(), "complete in seed " + seed);
			List<long[]> scanned = tiles.remaining();
			assertEquals(remaining.size(), scanned.size(), "remaining count in seed " + seed);
			for (int index = 0; index < remaining.size(); index++) {
				assertEquals(remaining.get(index)[0], scanned.get(index)[0], "remaining start " + index + " in seed " + seed);
				assertEquals(remaining.get(index)[1], scanned.get(index)[1], "remaining end " + index + " in seed " + seed);
			}
			assertEquals(total, tiles.presentBytes(), "present bytes in seed " + seed);
			for (int index = 0; index < tileCount; index++) {
				long start = index * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expectedStop = fileSize;
				for (long next = start + NetUtils.WIRE_CHUNK_BYTES; next < fileSize; next += NetUtils.WIRE_CHUNK_BYTES) {
					int nextIndex = (int) (next / NetUtils.WIRE_CHUNK_BYTES);
					long nextExpected = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - next);
					if (present[nextIndex] == nextExpected) {
						expectedStop = next;
						break;
					}
				}
				assertEquals(expectedStop, tiles.stopBefore(start), "stop before tile " + index + " in seed " + seed);
			}
			for (Path path : discarded) assertFalse(Files.exists(path), "a wrong-size final name is discarded: " + path);
			for (Path path : ignored) assertTrue(Files.exists(path), "a name that is not a tile is left alone: " + path);
		}
	}

	@Test
	void scanOfAMissingDirectoryIsEmptyAndCreatesNothing(@TempDir Path root) throws Exception {
		Path absent = root.resolve("absent");
		PartialResume.Tiles tiles = PartialResume.scan(absent, 3L * NetUtils.WIRE_CHUNK_BYTES);
		assertEquals(0, tiles.nextByte());
		assertEquals(3, tiles.remaining().size());
		assertFalse(Files.exists(absent));
		PartialResume.nextByte(root.resolve("absent2"), 10);
		assertFalse(Files.exists(root.resolve("absent2")));
	}

	private static void setLength(Path file, long length) throws IOException {
		try (RandomAccessFile handle = new RandomAccessFile(file.toFile(), "rw")) {
			handle.setLength(length);
		}
	}
}
