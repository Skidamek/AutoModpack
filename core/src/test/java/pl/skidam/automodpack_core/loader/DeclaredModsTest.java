package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.cacheDirectory;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.inspect;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.jar;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.write;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;

/** Which mods a jar brings and which rules each of them declares, as the group check reads them. */
class DeclaredModsTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aTomlJarDeclaresEveryModWithItsOwnRules() throws IOException {
		String toml = """
				modLoader = "javafml"
				[[mods]]
				modId = "first"
				version = "1.0.0"
				[[mods]]
				modId = "second"
				version = "${file.jarVersion}"
				[[dependencies.first]]
				modId = "needed"
				versionRange = "[2,)"
				[[dependencies.first]]
				modId = "serveronly"
				side = "SERVER"
				[[dependencies.first]]
				modId = "discouraged"
				type = "discouraged"
				[[dependencies.second]]
				modId = "maybe"
				type = "optional"
				versionRange = "[3,4)"
				[[dependencies.second]]
				modId = "clashing"
				type = "incompatible"
				""";
		Path jar = write(temporaryDirectory, "two.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes(toml))));

		assertEquals(
				List.of(
						toml("first", "1.0.0", rule(ModRequirement.Kind.REQUIRED, "needed", "[2,)")),
						toml(
								"second", "0.0NONE", rule(ModRequirement.Kind.OPTIONAL, "maybe", "[3,4)"),
								rule(ModRequirement.Kind.INCOMPATIBLE, "clashing"))),
				inspect(jar).mods());
	}

	@Test
	void aFabricJarDeclaresItsRulesAndTheModsItNests() throws IOException {
		String nested = "{\"id\": \"inner\", \"version\": \"3.0.0\", \"provides\": [\"alias\"], \"environment\": \"client\"}";
		String root = """
				{"id": "outer", "version": "1.0.0", "jars": [{"file": "META-INF/jars/inner.jar"}],
				 "depends": {"needed": [">=2", "1.5.x"]}, "breaks": {"clashing": "<4"}}
				""";
		Path jar = write(
				temporaryDirectory, "outer.jar",
				jar(
						Map.of(
								"fabric.mod.json", bytes(root), "META-INF/jars/inner.jar",
								jar(Map.of("fabric.mod.json", bytes(nested))), "META-INF/jars/stowaway.jar",
								jar(
										Map.of(
												"fabric.mod.json",
												bytes("{\"id\": \"stowaway\", \"version\": \"1.0.0\"}"))))));

		List<DeclaredMod> mods = inspect(jar).mods();

		assertEquals(List.of("outer", "inner"), mods.stream().map(DeclaredMod::id).toList());
		assertEquals(
				Set.of(
						rule(ModRequirement.Kind.REQUIRED, "needed", ">=2", "1.5.x"),
						rule(ModRequirement.Kind.INCOMPATIBLE, "clashing", "<4")),
				new HashSet<>(mods.get(0).requirements()));
		assertEquals(
				new DeclaredMod("fabric", "inner", "3.0.0", Set.of("alias"), ModEnvironment.CLIENT, true, List.of()),
				mods.get(1));
	}

	@Test
	void aWrapperWithoutMetadataStillBringsItsJarJarMods() throws IOException {
		Path jar = write(
				temporaryDirectory, "wrapper.jar",
				jar(
						Map.of(
								"META-INF/jarjar/one.jar", nestedToml("one"), "META-INF/jarjar/two.jar",
								nestedToml("two"))));

		List<DeclaredMod> mods = inspect(jar).mods();

		assertEquals(Set.of("one", "two"), Set.copyOf(mods.stream().map(DeclaredMod::id).toList()));
		assertEquals(Set.of(true), Set.copyOf(mods.stream().map(DeclaredMod::nested).toList()));
	}

	@Test
	void aJarJarFileNamesBundledModsAnywhereInTheJar() throws IOException {
		String metadata = "{\"jars\": [{\"path\": \"META-INF/jars/inner.jar\"}, {\"path\": \"META-INF/jarjar/beside.jar\"}]}";
		Map<String, byte[]> middle = Map.of(
				"META-INF/neoforge.mods.toml",
				bytes("modLoader = \"javafml\"\n[[mods]]\nmodId = \"middle\"\nversion = \"1.0.0\"\n"),
				"META-INF/jarjar/metadata.json", bytes(metadata), "META-INF/jars/inner.jar", nestedToml("deep"));
		Path jar = write(
				temporaryDirectory, "elsewhere.jar",
				jar(
						Map.of(
								"META-INF/jarjar/metadata.json", bytes(metadata), "META-INF/jars/inner.jar",
								jar(middle), "META-INF/jarjar/beside.jar", nestedToml("beside"),
								"META-INF/jars/unnamed.jar", nestedToml("unnamed"))));

		List<String> ids = inspect(jar).mods().stream().map(DeclaredMod::id).sorted().toList();

		assertEquals(List.of("beside", "deep", "middle"), ids);
	}

	@Test
	void theCacheAnswersWithTheSameMods() throws Exception {
		Path jar = write(temporaryDirectory, "cached.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes("""
				modLoader = "javafml"
				[[mods]]
				modId = "cached"
				version = "1.0.0"
				[[dependencies.cached]]
				modId = "needed"
				versionRange = "[2,)"
				"""), "META-INF/jarjar/inner.jar", nestedToml("inner"))));
		Path cacheFile = temporaryDirectory.resolve("mod-cache");
		Environment previous = TestEnvironment.swap("neoforge", "1.21.1", "1.0.0", "21.1.0");
		try (FileCache hashes = new FileCache(cacheDirectory(temporaryDirectory))) {
			List<DeclaredMod> fresh;
			try (ModFileCache cache = new ModFileCache(cacheFile)) {
				fresh = cache.inspect(jar, hashes).mods();
			}
			assertFalse(fresh.isEmpty());
			Path copy = temporaryDirectory.resolve("copy.jar");
			Files.copy(jar, copy);
			try (ModFileCache cache = new ModFileCache(cacheFile)) {
				assertEquals(fresh, cache.inspect(copy, hashes).mods());
			}
		} finally {
			TestEnvironment.restore(previous);
		}
	}

	private static byte[] nestedToml(String id) throws IOException {
		return jar(
				Map.of(
						"META-INF/neoforge.mods.toml",
						bytes("modLoader = \"javafml\"\n[[mods]]\nmodId = \"" + id + "\"\nversion = \"1.0.0\"\n")));
	}

	private static DeclaredMod toml(String id, String version, ModRequirement... requirements) {
		return new DeclaredMod(
				"neoforge", id, version, Set.of(), ModEnvironment.UNIVERSAL, false, List.of(requirements));
	}

	private static ModRequirement rule(ModRequirement.Kind kind, String modId, String... ranges) {
		return new ModRequirement(kind, modId, List.of(ranges));
	}
}
