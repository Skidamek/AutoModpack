package pl.skidam.automodpack_core.utils.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.winprobe.WinKernel;
import pl.skidam.automodpack_core.winprobe.WinProbeFailed;

/** The reparse-tag classifier and, on a Windows kernel, the tags compact.exe writes. */
class WindowsFileStatTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void benignReparseTagsAreCompressionOrPlaceholderMetadata() {
		assertTrue(WindowsFileStat.isBenignReparseTag(0x80000013L), "dedup");
		assertTrue(WindowsFileStat.isBenignReparseTag(0x80000017L), "WOF compression written by compact.exe");
		assertTrue(WindowsFileStat.isBenignReparseTag(0x9000001AL), "cloud");
		assertTrue(WindowsFileStat.isBenignReparseTag(0x9000101AL), "cloud variant 1");
		assertTrue(WindowsFileStat.isBenignReparseTag(0x9000F01AL), "cloud variant F");
		assertFalse(WindowsFileStat.isBenignReparseTag(0xA000000CL), "symbolic link");
		assertFalse(WindowsFileStat.isBenignReparseTag(0xA0000003L), "junction (mount point)");
		assertFalse(WindowsFileStat.isBenignReparseTag(0x80000000L), "an unknown reparse tag stays a redirect");
	}

	@Test
	void compactedFileIsRegularAndNotAJunction() throws Exception {
		try (WinKernel kernel = WinKernel.boot()) {
			Path file = temporaryDirectory.resolve("compacted.bin");
			Process create = new ProcessBuilder("fsutil", "file", "createnew", file.toString(), "2097152").redirectErrorStream(true).start();
			assertTrue(create.waitFor() == 0, "fsutil file createnew");
			Process compact = new ProcessBuilder("compact", "/c", "/f", file.toString()).redirectErrorStream(true).start();
			byte[] output = compact.getInputStream().readAllBytes();
			assertTrue(compact.waitFor() == 0, "compact.exe could not compress this file: " + new String(output, StandardCharsets.UTF_8));
			FileCache.StatSnapshot snapshot = WindowsFileStat.statSnapshot(file);
			assertTrue(snapshot != null, "the Windows native stat is unavailable: " + WindowsFileStat.loadError());
			assertTrue(snapshot.regularFile(), "a WOF-compressed file is still a regular file");
			assertFalse(snapshot.junction(), "WOF compression is not a junction");
			assertFalse(snapshot.symbolicLink(), "WOF compression is not a symbolic link");
			assertTrue(kernel.root() != null);
			return;
		} catch (WinProbeFailed failed) {
			assertTrue(failed.getMessage().startsWith("not Windows") || failed.getMessage().startsWith("unsupported architecture"), failed.getMessage());
		}
	}

	@Test
	void walkRegularFilesPopulatesFullSnapshotsAndMatchesCachedImmutableEntries() throws Exception {
		Path root = Files.createDirectories(temporaryDirectory.resolve("tree"));
		Path nested = Files.createDirectories(root.resolve("mods"));
		Path a = Files.writeString(root.resolve("a.txt"), "hello", StandardCharsets.UTF_8);
		Path b = Files.writeString(nested.resolve("b.jar"), "world!", StandardCharsets.UTF_8);
		FileTime past = FileTime.fromMillis(System.currentTimeMillis() - 10_000L);
		Files.setLastModifiedTime(a, past);
		Files.setLastModifiedTime(b, past);

		Map<Path, FileCache.StatSnapshot> walked = new HashMap<>();
		FileCache.walkRegularFiles(root, (file, snapshot) -> walked.put(file.toAbsolutePath().normalize(), snapshot));
		assertEquals(2, walked.size());
		FileCache.StatSnapshot snapA = walked.get(a.toAbsolutePath().normalize());
		FileCache.StatSnapshot snapB = walked.get(b.toAbsolutePath().normalize());
		assertTrue(snapA != null && snapA.isTrackedRegularFile() && snapA.size() == 5);
		assertTrue(snapB != null && snapB.isTrackedRegularFile() && snapB.size() == 6);
		assertEquals(FileCache.statSnapshot(a).fileKey(), snapA.fileKey());
		assertEquals(FileCache.statSnapshot(b).fileKey(), snapB.fileKey());

		try (FileCache cache = FileCache.open(temporaryDirectory.resolve("file-cache.bin"))) {
			String sha1A = cache.getOrComputeHash(a, snapA);
			assertTrue(cache.matchesImmutableCachedOnly(a, 5, sha1A, snapA));
			assertEquals(sha1A, cache.getImmutableHashCachedOnly(a, snapA));
			Files.writeString(a, "tampered", StandardCharsets.UTF_8);
			FileCache.StatSnapshot afterEdit = FileCache.statSnapshot(a);
			assertFalse(cache.matchesImmutableCachedOnly(a, 5, sha1A, afterEdit));
			assertNull(cache.getImmutableHashCachedOnly(a, afterEdit));
		}
	}
}
