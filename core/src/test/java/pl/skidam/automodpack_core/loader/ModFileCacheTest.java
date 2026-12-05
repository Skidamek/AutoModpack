package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.cache.FileCache;

class ModFileCacheTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void reusesMetadataForTheSameContentAtAnotherPath() throws Exception {
		Path first = temporaryDirectory.resolve("first.jar");
		Path second = temporaryDirectory.resolve("second.jar");
		writeMod(first);
		Files.copy(first, second);

		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache"));
				ModFileCache modCache = ModFileCache.open(temporaryDirectory.resolve("mod-cache"))) {
			FileInspection.Mod firstMod = modCache.inspect(first, hashCache).metadata();
			FileInspection.Mod secondMod = modCache.inspect(second, hashCache).metadata();

			assertNotNull(firstMod);
			assertNotNull(secondMod);
			assertEquals(firstMod.hash(), secondMod.hash());
			assertEquals(second.toAbsolutePath().normalize(), secondMod.path());
			assertEquals("example", secondMod.IDs().iterator().next());
		}
	}

	@Test
	void cachedNestedMetadataKeepsItsEntryPathForDependencyCopies() throws Exception {
		Path pack = temporaryDirectory.resolve("pack.jar");
		Path dependent = temporaryDirectory.resolve("dependent.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache.bin");
		writeNestedPack(pack);
		writeFabricMod(dependent, "nesteddep_user", "\"nesteddep_lib\":\"*\"");

		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			modCache.inspect(pack, hashCache).metadata();
			modCache.inspect(dependent, hashCache).metadata();
		}
		Path copied = temporaryDirectory.resolve("mod-cache-nested-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(copied)) {
			FileInspection.Mod cachedPack = modCache.inspect(pack, hashCache).metadata();
			FileInspection.Mod cachedDependent = modCache.inspect(dependent, hashCache).metadata();
			FileInspection.Mod nested = cachedPack.nestedMods().iterator().next();

			assertEquals(Path.of("META-INF/jars/nesteddep-lib.jar"), nested.path());
			assertEquals(List.of("mods/pack.jar/META-INF/jars/nesteddep-lib.jar"), NestedConflicts.detect(
					List.of(new NestedConflicts.PackRoot("mods/pack.jar", cachedPack)),
					List.of(new NestedConflicts.StandardRoot("mods/dependent.jar", cachedDependent)), cachedPack.IDs(), Set.of(), Set.of()).stream().map(NestedConflicts.Candidate::entryName).toList());
		}
	}

	@Test
	void inspectsAnExtensionlessContentAddressedArchive() throws Exception {
		Path source = temporaryDirectory.resolve("source.jar");
		Path contentAddressedObject = temporaryDirectory.resolve("objects").resolve("content-hash");
		writeMod(source);
		Files.createDirectories(contentAddressedObject.getParent());
		Files.copy(source, contentAddressedObject);

		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache"));
				ModFileCache modCache = ModFileCache.open(temporaryDirectory.resolve("mod-cache"))) {
			FileInspection.Mod mod = modCache.inspect(contentAddressedObject, hashCache).metadata();

			assertNotNull(mod);
			assertEquals(contentAddressedObject.toAbsolutePath().normalize(), mod.path());
			assertEquals("example", mod.IDs().iterator().next());
		}
	}

	/**
	 * A loader-service jar carries no metadata, so it is recorded as a mod without one. The copy answers from a directory the
	 * process has never read, so it fails unless the verdict was persisted and validates.
	 */
	@Test
	void persistsTheServiceOnlyJarItCannotDescribe() throws Exception {
		Path jar = temporaryDirectory.resolve("service.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache.bin");
		try (OutputStream output = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry(LoaderServicePaths.FORGE_MOD_LOCATOR));
			zip.closeEntry();
		}

		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertTrue(modCache.inspect(jar, hashCache).mod());
		}

		Path copied = temporaryDirectory.resolve("mod-cache-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(copied)) {
			FileInspection.Inspection cached = modCache.inspect(jar, hashCache);

			assertTrue(cached.mod(), "a persisted service-only jar still reads as a mod");
			assertNull(cached.metadata());
			assertTrue(cached.providesAny(Set.of(LoaderServicePaths.FORGE_MOD_LOCATOR)), "the services that jar ships are the cached identity");
		}
	}

	@Test
	void rebuildsWhenFormatVersionChangesWithoutFilingCorruption() throws Exception {
		Path jar = temporaryDirectory.resolve("mod.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache-version.bin");
		writeMod(jar);
		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
		}

		byte[] bytes = Files.readAllBytes(cacheFile);
		bytes[7] = (byte) (bytes[7] + 1); // bump format version byte
		Path copied = temporaryDirectory.resolve("mod-cache-version-copy.bin");
		Files.write(copied, bytes);
		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(copied)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
			assertEquals(List.of(), setAsideCopies(temporaryDirectory), "a format version bump is a rebuild, not corruption");
		}
	}

	@Test
	void unreadableCacheFileIsDeletedNotSetAside() throws Exception {
		Path jar = temporaryDirectory.resolve("mod.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache-unreadable.bin");
		writeMod(jar);
		Files.writeString(cacheFile, "not-a-binary-cache", StandardCharsets.UTF_8);

		try (FileCache hashCache = FileCache.open(temporaryDirectory.resolve("file-cache.bin")); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
			assertEquals(List.of(), setAsideCopies(temporaryDirectory), "an unreadable cache file is discarded, not filed as corruption");
		}
	}

	private static List<Path> setAsideCopies(Path directory) throws IOException {
		try (Stream<Path> walk = Files.list(directory)) {
			return walk.filter(path -> path.getFileName().toString().contains(".corrupt-")).toList();
		}
	}

	private static void writeMod(Path path) throws Exception {
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream jar = new JarOutputStream(output)) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write("{\"id\":\"example\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private static void writeNestedPack(Path path) throws Exception {
		byte[] nested = jar(Map.of("fabric.mod.json", "{\"id\":\"nesteddep_lib\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8)));
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write("{\"id\":\"nesteddep_pack\",\"version\":\"1.0.0\",\"jars\":[{\"file\":\"META-INF/jars/nesteddep-lib.jar\"}]}".getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			zip.putNextEntry(new JarEntry("META-INF/jars/nesteddep-lib.jar"));
			zip.write(nested);
			zip.closeEntry();
		}
	}

	private static void writeFabricMod(Path path, String modId, String dependencies) throws Exception {
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(("{\"id\":\"" + modId + "\",\"version\":\"1.0.0\",\"depends\":{" + dependencies + "}}").getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
	}

	private static byte[] jar(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (JarOutputStream zip = new JarOutputStream(bytes)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zip.putNextEntry(new JarEntry(entry.getKey()));
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return bytes.toByteArray();
	}
}
