package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import pl.skidam.automodpack_core.loader.NestedConflicts.Candidate;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The jar and cache fixtures shared by the loader suites; helpers here must stay behavior-identical for every user. */
final class LoaderTestFixtures {
	private static final AtomicInteger CACHES = new AtomicInteger();

	private LoaderTestFixtures() {}

	static Path write(Path temporaryDirectory, String name, byte[] content) throws IOException {
		return Files.write(temporaryDirectory.resolve(name), content);
	}

	static Path cacheDirectory(Path temporaryDirectory) throws IOException {
		return Files.createDirectories(temporaryDirectory.resolve("file-cache-" + CACHES.incrementAndGet()));
	}

	static FileInspection.Mod inspect(Path jar) throws IOException {
		return inspection(jar).metadata();
	}

	static FileInspection.Inspection inspection(Path jar) throws IOException {
		Path cacheDirectory = Files.createTempDirectory("file-cache-");
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			return FileInspection.inspect(jar, cache);
		} finally {
			FileTrees.delete(cacheDirectory);
		}
	}

	static byte[] bytes(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	static byte[] manifestWithFmlModType(String type) throws IOException {
		Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("FMLModType", type);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		manifest.write(bytes);
		return bytes.toByteArray();
	}

	static String toml(String displayTestLine) {
		return "modLoader = \"javafml\"\n[[mods]]\nmodId = \"tomlmod\"\nversion = \"1.0.0\"\n" + displayTestLine;
	}

	static FileInspection.Mod onlyNested(FileInspection.Mod mod) {
		assertEquals(1, mod.nestedMods().size());
		return mod.nestedMods().iterator().next();
	}

	static byte[] jar(Map<String, byte[]> entries) throws IOException {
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

	static List<String> entryNames(List<Candidate> candidates) {
		return candidates.stream().map(Candidate::entryName).toList();
	}
}
