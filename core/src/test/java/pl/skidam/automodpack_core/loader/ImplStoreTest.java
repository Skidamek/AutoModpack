package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.airlift.compress.zstd.ZstdOutputStream;

import pl.skidam.automodpack_core.utils.HashUtils;

/** How the impl store extracts only the selected slice, replaces a previous impl on a version switch and rejects corruption. */
class ImplStoreTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void extractsOnlyActiveImplAndReplacesPreviousOnVersionSwitch() throws IOException {
		byte[] fabricBytes = repeatBytes((byte) 0x41, 100_000);
		byte[] neoforgeBytes = repeatBytes((byte) 0x42, 120_000);
		Path outerJar = writeOuterJar(temporaryDirectory.resolve("outer.jar"), fabricBytes, neoforgeBytes, false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache");

		Path fabricJar = ImplStore.select(outerJar, "fabric", "26.2", cacheDir);
		assertArrayEquals(fabricBytes, Files.readAllBytes(fabricJar));
		assertFalse(Files.exists(cacheDir.resolve("26.3-neoforge.jar")), "unrelated impl must not be extracted");

		var mtimeBefore = Files.getLastModifiedTime(fabricJar);
		assertEqualsPath(fabricJar, ImplStore.select(outerJar, "fabric", "26.2", cacheDir));
		assertTrue(Files.getLastModifiedTime(fabricJar).equals(mtimeBefore));

		Path neoforgeJar = ImplStore.select(outerJar, "neoforge", "26.3", cacheDir);
		assertArrayEquals(neoforgeBytes, Files.readAllBytes(neoforgeJar));
		assertFalse(Files.exists(cacheDir.resolve("26.2-fabric.jar")), "previous version impl must be removed on switch");
	}

	@Test
	void leavesNoLockFileInsideThePublishedCache() throws IOException {
		byte[] fabricBytes = repeatBytes((byte) 0x21, 4096);
		byte[] neoforgeBytes = repeatBytes((byte) 0x31, 4096);
		Path outerJar = writeOuterJar(temporaryDirectory.resolve("lockless.jar"), fabricBytes, neoforgeBytes, false);
		Path cacheDir = temporaryDirectory.resolve("impl-cache-lockless");

		Path implJar = ImplStore.select(outerJar, "fabric", "26.2", cacheDir);

		assertArrayEquals(fabricBytes, Files.readAllBytes(implJar));
		assertFalse(Files.exists(cacheDir.resolve("stamp.json.lock")), "the stamp read must not create a lock inside the cache");
		try (var files = Files.list(cacheDir)) {
			assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".lock")), "a lock inside the cache tree blocks the Windows rename");
		}
	}

	@Test
	void rejectsCorruptSliceSha1() throws IOException {
		byte[] fabricBytes = repeatBytes((byte) 0x55, 1024);
		byte[] neoforgeBytes = repeatBytes((byte) 0x66, 1024);
		Path outerJar = writeOuterJar(temporaryDirectory.resolve("corrupt.jar"), fabricBytes, neoforgeBytes, true);
		Path cacheDir = temporaryDirectory.resolve("impl-cache");

		assertThrows(IllegalStateException.class, () -> ImplStore.select(outerJar, "neoforge", "26.3", cacheDir));
		assertFalse(Files.exists(cacheDir.resolve("26.3-neoforge.jar")));
	}

	private static void assertEqualsPath(Path expected, Path actual) {
		assertEquals(expected.toAbsolutePath().normalize(), actual.toAbsolutePath().normalize());
	}

	private static byte[] repeatBytes(byte value, int length) {
		byte[] out = new byte[length];
		for (int index = 0; index < length; index++) out[index] = (byte) (value + (index % 13));
		return out;
	}

	private static Path writeOuterJar(Path jar, byte[] fabricBytes, byte[] neoforgeBytes, boolean corruptSecondHash) throws IOException {
		ByteArrayOutputStream solidOut = new ByteArrayOutputStream();
		solidOut.write(fabricBytes);
		solidOut.write(neoforgeBytes);
		byte[] solid = solidOut.toByteArray();
		String manifest = """
				{
				  "digest": "%s",
				  "impls": [
				    {"id": "26.2-fabric", "covers": ["~26.2"], "offset": 0, "length": %d, "sha1": "%s"},
				    {"id": "26.3-neoforge", "covers": ["~26.3"], "offset": %d, "length": %d, "sha1": "%s"}
				  ]
				}
				""".formatted(sha1(solid), fabricBytes.length, sha1(fabricBytes), fabricBytes.length, neoforgeBytes.length,
				corruptSecondHash ? "0000000000000000000000000000000000000000" : sha1(neoforgeBytes));
		ByteArrayOutputStream compressed = new ByteArrayOutputStream();
		try (ZstdOutputStream zstd = new ZstdOutputStream(compressed)) {
			zstd.write(solid);
		}
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("impl/manifest.json"));
			zip.write(bytes(manifest));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("impl/all.zst"));
			zip.write(compressed.toByteArray());
			zip.closeEntry();
		}
		return jar;
	}

	private static String sha1(byte[] bytes) {
		return HexFormat.of().formatHex(HashUtils.newSha1Digest().digest(bytes));
	}
}
