package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.cache.FileCache;

class ClientOverlaySnapshotTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void identicalOverlayTombstonesDoNotReplaceStateFile() throws Exception {
		ClientStorage storage = storage();
		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));
		Path stateFile = storage.stateFile();
		BasicFileAttributes before = Files.readAttributes(stateFile, BasicFileAttributes.class);
		byte[] contents = Files.readAllBytes(stateFile);

		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));

		BasicFileAttributes after = Files.readAttributes(stateFile, BasicFileAttributes.class);
		if (before.fileKey() != null && after.fileKey() != null) assertEquals(before.fileKey(), after.fileKey());
		assertArrayEquals(contents, Files.readAllBytes(stateFile));
	}

	@Test
	void snapshotReusesFileCacheAndPreservesDigestSemantics() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/example.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "overlay", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));
		Files.setLastModifiedTime(overlay, FileTime.from(Instant.now().minusSeconds(86400)));

		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientOverlaySnapshot first = storage.overlaySnapshot("abcdefg", cache);
			cache.flush();
			BasicFileAttributes metadataBefore = readAttributes(storage.fileCacheFile());
			ClientOverlaySnapshot second = storage.overlaySnapshot("abcdefg", cache);
			cache.flush();
			BasicFileAttributes metadataAfter = readAttributes(storage.fileCacheFile());

			assertEquals(first, second);
			assertEquals(first.digest(), storage.overlayDigest("abcdefg"));
			assertEquals(metadataBefore.lastModifiedTime(), metadataAfter.lastModifiedTime());
		}
	}

	@Test
	void digestIsOrderIndependent() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/physical.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "physical", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/other.txt"));

		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientOverlaySnapshot snapshot = storage.overlaySnapshot("abcdefg", cache);
			LinkedHashMap<String, UpdatePlan.FileState> unsorted = new LinkedHashMap<>();
			snapshot.files().entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.reverseOrder())).forEach(entry -> unsorted.put(entry.getKey(), entry.getValue()));
			assertEquals(snapshot.digest(), ClientOverlaySnapshot.of(unsorted).digest());
		}
	}

	@Test
	void aTombstoneWinsOverAFileOnDisk() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/tombstoned.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "still here", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/tombstoned.txt"));

		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertFalse(storage.overlaySnapshot("abcdefg", cache).files().get("config/tombstoned.txt").regularFile());
		}
	}

	private ClientStorage storage() throws Exception {
		return TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
	}

	private static Map<Path, BasicFileAttributes> metadataRecords(Path root) throws Exception {
		try (var paths = Files.walk(root)) {
			return paths.filter(path -> Files.isRegularFile(path)).collect(Collectors.toMap(path -> path, path -> readAttributes(path)));
		}
	}

	private static BasicFileAttributes readAttributes(Path path) {
		try {
			return Files.readAttributes(path, BasicFileAttributes.class);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
}
