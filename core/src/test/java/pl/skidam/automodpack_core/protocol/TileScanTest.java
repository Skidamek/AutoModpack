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

/** Pin the one-listing tile scan against the data-file, commit-marker, and frontier rules, and its read-only contract. */
class TileScanTest {

	@Test
	void scanAgreesWithTheCommitRulesOnRandomLayouts(@TempDir Path root) throws Exception {
		for (int seed = 0; seed < 40; seed++) {
			Random random = new Random(seed);
			int tileCount = 1 + random.nextInt(5);
			long fileSize = (tileCount - 1) * (long) NetUtils.WIRE_CHUNK_BYTES + 1
					+ random.nextInt(NetUtils.WIRE_CHUNK_BYTES);
			Path directory = root.resolve("seed-" + seed);
			Files.createDirectories(directory);
			long tileZero = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize);
			// The one data file: absent, filling tile 0, exactly tile 0, or grown past it by a higher tile's bytes.
			long dataLength = switch (random.nextInt(5)) {
				case 0 -> -1;
				case 1 -> random.nextInt((int) tileZero + 1);
				case 2 -> tileZero;
				case 3 -> fileSize;
				default -> fileSize + random.nextInt(5 * (int) NetUtils.WIRE_CHUNK_BYTES);
			};
			if (dataLength >= 0) setLength(PartialResume.dataFile(directory), dataLength);
			// Nothing a writer emits lands past the object, so scan reports the excess as absent without touching the file.
			long observedData = dataLength > fileSize ? fileSize : dataLength;
			long[] present = new long[tileCount];
			List<Path> markers = new ArrayList<>();
			List<Path> ignored = new ArrayList<>();
			for (int index = 0; index < tileCount; index++) {
				long start = index * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expected = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - start);
				long available = observedData < 0 ? 0 : Math.max(0, observedData - start);
				boolean committed = false;
				long frontier = 0;
				switch (random.nextInt(index == 0 ? 4 : 5)) {
					case 0 -> {
					}
					case 1 -> {
						Path marker = PartialResume.doneFile(directory, start);
						Files.createFile(marker);
						markers.add(marker);
						committed = true;
					}
					case 2 -> {
						frontier = 1 + random.nextInt((int) expected);
						Path marker = PartialResume.progressFile(directory, start);
						Files.writeString(marker, Long.toString(frontier));
						markers.add(marker);
					}
					case 3 -> {
						Path held = directory.resolve(".held." + UUID.randomUUID() + ".obj");
						setLength(held, expected);
						ignored.add(held);
					}
					default -> {
						Path stray = directory.resolve("stray" + index);
						setLength(stray, 12);
						ignored.add(stray);
					}
				}
				long expectedPresent = present[index];
				if (committed && observedData >= start + expected) expectedPresent = expected;
				// A marker without bytes behind it, or a frontier past the data file, claims nothing.
				if (expectedPresent < expected && frontier > 0) {
					expectedPresent = Math.max(expectedPresent, Math.min(frontier, Math.min(available, expected - 1)));
				}
				// Below one tile the data file is tile 0's own slice file, so its length is exactly how many bytes it holds.
				if (index == 0 && observedData >= 0 && observedData <= expected) {
					expectedPresent = Math.max(expectedPresent, observedData);
				}
				present[index] = expectedPresent;
			}
			setLength(directory.resolve("0007"), 12);
			setLength(directory.resolve(".held." + UUID.randomUUID() + ".obj"), 7);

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
				assertEquals(
						remaining.get(index)[0], scanned.get(index)[0],
						"remaining start " + index + " in seed " + seed);
				assertEquals(
						remaining.get(index)[1], scanned.get(index)[1], "remaining end " + index + " in seed " + seed);
			}
			assertEquals(total, tiles.presentBytes(), "present bytes in seed " + seed);
			for (int index = 0; index < tileCount; index++) {
				long start = index * (long) NetUtils.WIRE_CHUNK_BYTES;
				long expectedStop = fileSize;
				for (long next = start
						+ NetUtils.WIRE_CHUNK_BYTES; next < fileSize; next += NetUtils.WIRE_CHUNK_BYTES) {
					int nextIndex = (int) (next / NetUtils.WIRE_CHUNK_BYTES);
					long nextExpected = Math.min(NetUtils.WIRE_CHUNK_BYTES, fileSize - next);
					if (present[nextIndex] == nextExpected) {
						expectedStop = next;
						break;
					}
				}
				assertEquals(expectedStop, tiles.stopBefore(start), "stop before tile " + index + " in seed " + seed);
			}
			// A scan is read-only: it never deletes, truncates, or trims a single byte of the directory.
			if (dataLength >= 0) {
				assertEquals(
						dataLength, Files.size(PartialResume.dataFile(directory)),
						"scan must not touch the data file in seed " + seed);
			}
			for (Path marker : markers) {
				assertTrue(Files.exists(marker), "scan must not remove a marker in seed " + seed + ": " + marker);
			}
			for (Path path : ignored) {
				assertTrue(Files.exists(path), "scan must not touch a name that is not a tile: " + path);
			}
		}
	}

	@Test
	void aLegacyPerTileLayoutIsSetAsideInsteadOfMutated(@TempDir Path root) throws Exception {
		Path tempDirectory = PartialResume.directory(root, "a".repeat(40));
		Files.createDirectories(tempDirectory);
		Path temp = tempDirectory.resolve("0" + DurableFiles.TEMPORARY_SUFFIX);
		Files.write(temp, new byte[125]);

		PartialResume.Tiles tiles = PartialResume.scan(tempDirectory, 100);
		assertEquals(0, tiles.nextByte(), "a legacy artifact is never progress");
		assertFalse(Files.exists(tempDirectory), "the legacy directory is moved aside, not truncated in place");
		List<Path> asides = new ArrayList<>();
		try (var entries = Files.newDirectoryStream(root, "a".repeat(40) + DurableFiles.CORRUPT_ASIDE_MARKER + "*")) {
			for (Path entry : entries) asides.add(entry);
		}
		assertEquals(1, asides.size(), "the legacy directory survives as one evidence entry");
		assertEquals(
				125, Files.size(asides.get(0).resolve("0" + DurableFiles.TEMPORARY_SUFFIX)),
				"the aside keeps the old bytes untouched");

		Path legacySlice = PartialResume.directory(root, "b".repeat(40));
		Files.createDirectories(legacySlice);
		Path slice = PartialResume.sliceFile(legacySlice, NetUtils.WIRE_CHUNK_BYTES);
		Files.write(slice, new byte[16]);
		assertEquals(
				0, PartialResume.scan(legacySlice, 2L * NetUtils.WIRE_CHUNK_BYTES).nextByte(),
				"an old per-tile slice is not read either");
		assertFalse(Files.exists(legacySlice), "the old slice directory is set aside too");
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
