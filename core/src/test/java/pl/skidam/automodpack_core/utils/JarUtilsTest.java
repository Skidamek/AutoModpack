package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.JarUtils;

/** Nested-jar traversal and the streamed validation that rejects corrupt entries. */

class JarUtilsTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void nestedJarsOpenAtDepthAndMissingEntriesFailLoudly() throws IOException {
		byte[] inner = jar(Map.of("inner.txt", "one".getBytes(StandardCharsets.UTF_8)));
		byte[] deepest = jar(Map.of("deep.txt", "two".getBytes(StandardCharsets.UTF_8)));
		Path jar = temporaryDirectory.resolve("root.jar");
		Files.write(
				jar,
				jar(
						Map.of(
								"META-INF/jars/inner.jar", inner, "META-INF/jars/middle.jar",
								jar(Map.of("META-INF/jars/deep.jar", deepest)))));
		try (var in = JarUtils.openNestedJar(jar, List.of("META-INF/jars/inner.jar"))) {
			assertArrayEquals(inner, in.readAllBytes());
		}
		try (var in = JarUtils.openNestedJar(jar, List.of("META-INF/jars/middle.jar", "META-INF/jars/deep.jar"))) {
			assertArrayEquals(deepest, in.readAllBytes());
		}
		assertThrows(IOException.class, () -> JarUtils.openNestedJar(jar, List.of("META-INF/jars/absent.jar")));
		assertThrows(
				IOException.class,
				() -> JarUtils.openNestedJar(jar, List.of("META-INF/jars/inner.jar", "META-INF/jars/absent.jar")));
	}

	@Test
	void aCleanJarStreamsButACorruptLaterEntryFailsValidation() throws IOException {
		byte[] payload = jar(
				Map.of("a.txt", "a".getBytes(StandardCharsets.UTF_8), "b.txt", "b".getBytes(StandardCharsets.UTF_8)));
		JarUtils.validateStreamedJar(new ByteArrayInputStream(payload));
		assertThrows(
				IOException.class,
				() -> JarUtils.validateStreamedJar(new ByteArrayInputStream(corruptSecondDataDescriptor(payload))));
	}

	private static byte[] corruptSecondDataDescriptor(byte[] zip) {
		byte[] signature = {0x50, 0x4B, 0x07, 0x08};
		int occurrences = 0;
		for (int index = 0; index <= zip.length - signature.length; index++) {
			boolean match = true;
			for (int offset = 0; offset < signature.length; offset++) {
				if (zip[index + offset] != signature[offset]) match = false;
			}
			if (!match) continue;
			occurrences++;
			if (occurrences == 2) {
				zip[index] ^= 0x5A;
				return zip;
			}
		}
		throw new IllegalArgumentException("Zip has no second data descriptor");
	}

	private static byte[] jar(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
