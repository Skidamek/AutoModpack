package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.cacheDirectory;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.entryNames;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;

/** How the mod file cache remembers a previous verdict by content instead of by path. */
class ModFileCacheTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void reusesMetadataForTheSameContentAtAnotherPath() throws Exception {
		Path first = temporaryDirectory.resolve("first.jar");
		Path second = temporaryDirectory.resolve("second.jar");
		writeMod(first);
		Files.copy(first, second);

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(temporaryDirectory.resolve("mod-cache"))) {
			JarFacts firstMod = modCache.inspect(first, hashCache);
			JarFacts secondMod = modCache.inspect(second, hashCache);

			assertNotNull(firstMod);
			assertNotNull(secondMod);
			assertEquals(firstMod.hash(), secondMod.hash());
			assertEquals(second.toAbsolutePath().normalize(), secondMod.path());
			assertEquals("example", secondMod.ids().iterator().next());
		}
	}

	@Test
	void aMultiLoaderJarKeepsEachLoadersFactsInOneSharedCache() throws Exception {
		Path jar = temporaryDirectory.resolve("multi-loader.jar");
		try (OutputStream output = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(bytes("{\"id\":\"fab_id\",\"version\":\"1.0.0\"}"));
			zip.closeEntry();
			zip.putNextEntry(new JarEntry("META-INF/neoforge.mods.toml"));
			zip.write(bytes("modLoader = \"javafml\"\n[[mods]]\nmodId = \"neo_id\"\nversion = \"1.0.0\"\n"));
			zip.closeEntry();
		}

		Environment previous = TestEnvironment.swap("fabric", "1.21.1", "1.0.0", "0.16.0");
		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(temporaryDirectory.resolve("mod-cache"))) {
			assertEquals(Set.of("fab_id"), modCache.inspect(jar, hashCache).ids());
			TestEnvironment.swap("neoforge", "1.21.1", "1.0.0", "21.1.0");
			assertEquals(Set.of("neo_id"), modCache.inspect(jar, hashCache).ids());
		} finally {
			TestEnvironment.restore(previous);
		}
	}

	@Test
	void aStrayModJsonDoesNotOverwriteNestedMetadata() throws Exception {
		Map<String, byte[]> nestedEntries = new LinkedHashMap<>();
		nestedEntries.put("fabric.mod.json", bytes("{\"id\":\"real_id\",\"version\":\"1.0.0\"}"));
		nestedEntries.put("assets/x/mod.json", bytes("{\"id\":\"stray_id\",\"version\":\"9.9.9\"}"));
		Path jar = temporaryDirectory.resolve("stray-metadata.jar");
		try (OutputStream output = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(
					bytes(
							"{\"id\":\"pack_id\",\"version\":\"1.0.0\",\"jars\":[{\"file\":\"META-INF/jars/nested.jar\"}]}"));
			zip.closeEntry();
			zip.putNextEntry(new JarEntry("META-INF/jars/nested.jar"));
			zip.write(LoaderTestFixtures.jar(nestedEntries));
			zip.closeEntry();
		}

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(temporaryDirectory.resolve("mod-cache"))) {
			JarFacts pack = modCache.inspect(jar, hashCache);
			assertEquals("real_id", pack.nestedMods().iterator().next().id());
		}
	}

	@Test
	void cachedNestedMetadataKeepsItsEntryPathForDependencyCopies() throws Exception {
		Path pack = temporaryDirectory.resolve("pack.jar");
		Path dependent = temporaryDirectory.resolve("dependent.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache.bin");
		writeNestedPack(pack);
		writeFabricMod(dependent, "nesteddep_user", "\"nesteddep_lib\":\"*\"");

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(cacheFile)) {
			modCache.inspect(pack, hashCache);
			modCache.inspect(dependent, hashCache);
		}
		Path copied = temporaryDirectory.resolve("mod-cache-nested-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(copied)) {
			JarFacts cachedPack = modCache.inspect(pack, hashCache);
			JarFacts cachedDependent = modCache.inspect(dependent, hashCache);
			JarFacts nested = cachedPack.nestedMods().iterator().next();

			assertEquals(Path.of("META-INF/jars/nesteddep-lib.jar"), nested.path());
			assertEquals(
					List.of("mods/pack.jar/META-INF/jars/nesteddep-lib.jar"),
					entryNames(
							NestedConflicts.detect(
									List.of(new NestedConflicts.PackRoot("mods/pack.jar", cachedPack)),
									List.of(new NestedConflicts.StandardRoot("mods/dependent.jar", cachedDependent)),
									cachedPack.ids(), Set.of(), Set.of())));
		}
	}

	@Test
	void inspectsAnExtensionlessContentAddressedArchive() throws Exception {
		Path source = temporaryDirectory.resolve("source.jar");
		Path contentAddressedObject = temporaryDirectory.resolve("objects").resolve("content-hash");
		writeMod(source);
		Files.createDirectories(contentAddressedObject.getParent());
		Files.copy(source, contentAddressedObject);

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(temporaryDirectory.resolve("mod-cache"))) {
			JarFacts mod = modCache.inspect(contentAddressedObject, hashCache);

			assertNotNull(mod);
			assertEquals(contentAddressedObject.toAbsolutePath().normalize(), mod.path());
			assertEquals("example", mod.ids().iterator().next());
		}
	}

	@Test
	void persistsTheServiceOnlyJarItCannotDescribe() throws Exception {
		Path jar = temporaryDirectory.resolve("service.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache.bin");
		try (OutputStream output = Files.newOutputStream(jar); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry(LoaderServicePaths.FORGE_MOD_LOCATOR));
			zip.closeEntry();
		}

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(cacheFile)) {
			assertTrue(modCache.inspect(jar, hashCache).mod());
		}

		Path copied = temporaryDirectory.resolve("mod-cache-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(copied)) {
			JarFacts cached = modCache.inspect(jar, hashCache);

			assertTrue(cached.mod(), "a persisted service-only jar still reads as a mod");
			assertFalse(cached.hasMetadata());
			assertTrue(
					cached.providesAny(Set.of(LoaderServicePaths.FORGE_MOD_LOCATOR)),
					"the services that jar ships are the cached identity");
		}
	}

	@Test
	void rebuildsWhenFormatVersionChangesWithoutFilingCorruption() throws Exception {
		Path jar = temporaryDirectory.resolve("mod.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache-version.bin");
		writeMod(jar);
		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(cacheFile)) {
			assertTrue(modCache.inspect(jar, hashCache).hasMetadata());
		}

		byte[] bytes = Files.readAllBytes(cacheFile);
		bytes[7] = (byte) (bytes[7] + 1);
		Path copied = temporaryDirectory.resolve("mod-cache-version-copy.bin");
		Files.write(copied, bytes);
		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(copied)) {
			assertTrue(modCache.inspect(jar, hashCache).hasMetadata());
			assertEquals(List.of(), setAsideCopies(), "a format version bump is a rebuild, not corruption");
		}
	}

	@Test
	void unreadableCacheFileIsDeletedNotSetAside() throws Exception {
		Path jar = temporaryDirectory.resolve("mod.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache-unreadable.bin");
		writeMod(jar);
		Files.writeString(cacheFile, "not-a-binary-cache", StandardCharsets.UTF_8);

		try (FileCache hashCache = new FileCache(cacheDirectory(temporaryDirectory));
				ModFileCache modCache = new ModFileCache(cacheFile)) {
			assertTrue(modCache.inspect(jar, hashCache).hasMetadata());
			assertEquals(List.of(), setAsideCopies(), "an unreadable cache file is discarded, not filed as corruption");
		}
	}

	private List<Path> setAsideCopies() throws IOException {
		try (Stream<Path> walk = Files.list(temporaryDirectory)) {
			return walk.filter(path -> path.getFileName().toString().contains(".corrupt-")).toList();
		}
	}

	private static void writeMod(Path path) throws Exception {
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream jar = new JarOutputStream(output)) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write(bytes("{\"id\":\"example\",\"version\":\"1.0.0\"}"));
			jar.closeEntry();
		}
	}

	private static void writeNestedPack(Path path) throws Exception {
		byte[] nested = LoaderTestFixtures
				.jar(Map.of("fabric.mod.json", bytes("{\"id\":\"nesteddep_lib\",\"version\":\"1.0.0\"}")));
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(
					bytes(
							"{\"id\":\"nesteddep_pack\",\"version\":\"1.0.0\",\"jars\":[{\"file\":\"META-INF/jars/nesteddep-lib.jar\"}]}"));
			zip.closeEntry();
			zip.putNextEntry(new JarEntry("META-INF/jars/nesteddep-lib.jar"));
			zip.write(nested);
			zip.closeEntry();
		}
	}

	private static void writeFabricMod(Path path, String modId, String dependencies) throws Exception {
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(bytes("{\"id\":\"" + modId + "\",\"version\":\"1.0.0\",\"depends\":{" + dependencies + "}}"));
			zip.closeEntry();
		}
	}
}
