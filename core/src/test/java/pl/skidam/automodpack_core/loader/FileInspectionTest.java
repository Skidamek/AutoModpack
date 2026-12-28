package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.bytes;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.inspect;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.inspection;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.jar;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.manifestWithFmlModType;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.onlyNested;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.toml;
import static pl.skidam.automodpack_core.loader.LoaderTestFixtures.write;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.fs.FileTrees;

/** What a jar is: its metadata, its dependencies, its environment and which loader may load it. */
class FileInspectionTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void tomlDependenciesKeepOnlyRequiredEntries() throws IOException {
		String toml = """
				modLoader = "javafml"
				loaderVersion = "[47,)"
				[[mods]]
				modId = "tomlmod"
				version = "1.0.0"
				[[dependencies.tomlmod]]
				modId = "required_default"
				[[dependencies.tomlmod]]
				modId = "mandatory_explicit"
				mandatory = true
				[[dependencies.tomlmod]]
				modId = "optional_mandatory_false"
				mandatory = false
				[[dependencies.tomlmod]]
				modId = "optional_type"
				type = "optional"
				[[dependencies.tomlmod]]
				modId = "incompatible_type"
				type = "incompatible"
				[[dependencies.tomlmod]]
				modId = "discouraged_type"
				type = "discouraged"
				[[dependencies.tomlmod]]
				modId = "required_type"
				type = "required"
				[[dependencies.tomlmod]]
				modId = "minecraft"
				side = "client"
				""";
		Path jar = write(temporaryDirectory, "tomlmod.jar", jar(Map.of("META-INF/mods.toml", bytes(toml))));

		JarFacts mod = inspect(jar);

		assertEquals(Set.of("required_default", "mandatory_explicit", "required_type", "minecraft"), mod.deps());
		assertEquals(
				ModEnvironment.UNIVERSAL, mod.environment(),
				"a minecraft dependency side is not this jar's environment");
	}

	@Test
	void tomlDependencySemanticsFollowTheMetadataFile() throws IOException {
		String toml = "modLoader = \"javafml\"\n[[mods]]\nmodId = \"tomlmod\"\n[[dependencies.tomlmod]]\nmodId = \"legacy_optional\"\nmandatory = false\n";
		Path forge = write(temporaryDirectory, "forgemod.jar", jar(Map.of("META-INF/mods.toml", bytes(toml))));
		Path neoforge = write(
				temporaryDirectory, "neoforgemod.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes(toml))));

		assertEquals(Set.of(), inspect(forge).deps(), "Forge honors mandatory");
		assertEquals(
				Set.of("legacy_optional"), inspect(neoforge).deps(),
				"NeoForge ignores it and an absent type is required");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("displayTests")
	void displayTestDecidesWhetherAClientMayLackTheJar(
			String name,
			String metadataFile,
			String displayTest,
			ClientPresence presence,
			boolean mayBeAbsent) throws IOException {
		Path jar = write(temporaryDirectory, name + ".jar", jar(Map.of(metadataFile, bytes(toml(displayTest)))));

		JarFacts inspection = inspection(jar);

		assertEquals(presence, inspection.clientPresence(), name);
		assertEquals(mayBeAbsent, inspection.clientMayBeAbsent(), name);
	}

	static Stream<Arguments> displayTests() {
		return Stream.of(
				Arguments.of("forge-default", "META-INF/mods.toml", "", ClientPresence.REQUIRED, false),
				Arguments.of(
						"forge-server", "META-INF/mods.toml", "displayTest = \"IGNORE_SERVER_VERSION\"\n",
						ClientPresence.OPTIONAL, true),
				Arguments.of(
						"forge-optional", "META-INF/mods.toml", "displayTest = \"IGNORE_ALL_VERSION\"\n",
						ClientPresence.OPTIONAL, true),
				Arguments.of(
						"forge-none", "META-INF/mods.toml", "displayTest = \"NONE\"\n", ClientPresence.REQUIRED, false),
				Arguments.of(
						"neoforge-dropped-key", "META-INF/neoforge.mods.toml",
						"displayTest = \"IGNORE_SERVER_VERSION\"\n", ClientPresence.OPTIONAL, true));
	}

	@Test
	void nestedJarJarsWithholdTheDisplayTestPromise() throws IOException {
		Path jar = write(
				temporaryDirectory, "nesting.jar",
				jar(
						Map.of(
								"META-INF/mods.toml", bytes(toml("displayTest = \"IGNORE_SERVER_VERSION\"\n")),
								"META-INF/jarjar/nested.jar",
								jar(
										Map.of(
												"fabric.mod.json",
												bytes("{\"id\": \"nested\", \"version\": \"1.0.0\"}"))))));

		JarFacts inspection = inspection(jar);

		assertEquals(
				ClientPresence.REQUIRED, inspection.clientPresence(), "the root entry cannot speak for nested jars");
		assertFalse(inspection.clientMayBeAbsent());
	}

	@Test
	void fabricJsonEnvironmentMatchesMetadata() throws IOException {
		Path jar = write(
				temporaryDirectory, "jsonmod.jar",
				jar(
						Map.of(
								"fabric.mod.json", bytes(
										"{\"id\": \"jsonmod\", \"version\": \"2.0.0\", \"environment\": \"client\", \"depends\": {\"fabric-api\": \"*\"}}"))));

		JarFacts mod = inspect(jar);

		assertEquals("2.0.0", mod.version());
		assertEquals(Set.of("jsonmod"), mod.ids());
		assertEquals(Set.of("fabric-api"), mod.deps());
		assertEquals(ModEnvironment.CLIENT, mod.environment());
	}

	@Test
	void arrayShapedDependsAreReadWithoutFailing() throws IOException {
		Path jar = write(
				temporaryDirectory, "arraymod.jar",
				jar(
						Map.of(
								"fabric.mod.json", bytes(
										"{\"id\": \"arraymod\", \"version\": \"1.0.0\", \"depends\": [{\"id\":\"quilt_loader\",\"versions\":\">=0.19.1\"},{\"id\":\"quilted_fabric_api\",\"versions\":\">=7.0.2\"},{\"id\":\"minecraft\",\"versions\":\">=1.20\"},{\"id\":\"modmenu\",\"optional\":true}]}"))));

		JarFacts mod = inspect(jar);

		assertEquals(Set.of("arraymod"), mod.ids());
		assertEquals(Set.of("quilt_loader", "quilted_fabric_api", "minecraft", "modmenu"), mod.deps());
	}

	@Test
	void nestedTreesStayReadableAtDepthTwo() throws IOException {
		String root = "{\"id\": \"depthmod\", \"version\": \"1.0.0\", \"jars\": [{\"file\": \"META-INF/jars/mid.jar\"}]}";
		String mid = "{\"id\": \"depthmod\", \"version\": \"1.0.0\", \"jars\": [{\"file\": \"META-INF/jars/deep.jar\"}]}";
		String deep = "{\"id\": \"depthmod\", \"version\": \"1.0.0\"}";
		Path jar = write(
				temporaryDirectory, "rootmod.jar",
				jar(
						Map.of(
								"fabric.mod.json", bytes(root), "META-INF/jars/mid.jar",
								jar(
										Map.of(
												"fabric.mod.json", bytes(mid), "META-INF/jars/deep.jar",
												jar(Map.of("fabric.mod.json", bytes(deep))))))));

		JarFacts mod = inspect(jar);

		assertEquals("depthmod", onlyNested(onlyNested(mod)).id());
	}

	@Test
	void undeclaredJarEntriesAreNotModNests() throws IOException {
		Path jar = write(
				temporaryDirectory, "undeclared.jar",
				jar(
						Map.of(
								"fabric.mod.json", bytes("{\"id\": \"rootmod\", \"version\": \"1.0.0\"}"),
								"META-INF/jars/stowaway.jar",
								jar(
										Map.of(
												"fabric.mod.json",
												bytes("{\"id\": \"stowaway\", \"version\": \"1.0.0\"}"))))));

		assertEquals(Set.of(), inspect(jar).nestedMods());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("jarKinds")
	void jarKindDecidesWhetherItIsAMod(
			String name,
			Map<String, byte[]> entries,
			boolean mod,
			boolean uncachedMod,
			String expectedId,
			ModEnvironment environment,
			Set<String> services) throws IOException {
		Path jar = write(temporaryDirectory, name + ".jar", jar(entries));

		JarFacts inspection = inspection(jar);

		assertEquals(mod, inspection.mod(), name);
		assertEquals(uncachedMod, JarFacts.isMod(jar), name);
		assertEquals(expectedId, inspection.hasMetadata() ? inspection.id() : null, name);
		if (inspection.hasMetadata()) assertEquals(jar, inspection.path(), name);
		if (mod && !inspection.hasMetadata()) assertEquals(environment, inspection.environment(), name);
		if (!services.isEmpty()) assertTrue(inspection.providesAny(services), name);
	}

	static Stream<Arguments> jarKinds() throws IOException {
		String nestedToml = "modLoader = \"javafml\"\n[[mods]]\nmodId = \"mezz_config\"\nversion = \"0.6.9\"\n";
		return Stream.of(
				Arguments.of(
						"plain-archive", Map.of("data/x.txt", new byte[0]), false, false, null, ModEnvironment.UNKNOWN,
						Set.of()),
				Arguments.of(
						"incomplete-fabric", Map.of("fabric.mod.json", bytes("{\"version\": \"1.0.0\"}")), false, true,
						null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of(
						"fml-mod-type-without-metadata", Map.of("META-INF/MANIFEST.MF", manifestWithFmlModType("MOD")),
						false, false, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of(
						"service-only", Map.of(LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]), true, true, null,
						ModEnvironment.UNKNOWN, Set.of(LoaderServicePaths.FORGE_MOD_LOCATOR)),
				Arguments.of(
						"forge-window-service", Map.of(LoaderServicePaths.FORGE_IMMEDIATE_WINDOW_PROVIDER, new byte[0]),
						true, true, null, ModEnvironment.UNKNOWN,
						Set.of(LoaderServicePaths.FORGE_IMMEDIATE_WINDOW_PROVIDER)),
				Arguments.of(
						"gamelibrary-empty", Map.of("META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY")),
						true, true, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of(
						"gamelibrary-wrapper",
						Map.of(
								"META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY"),
								"META-INF/jarjar/mezz_config.jar",
								jar(Map.of("META-INF/neoforge.mods.toml", bytes(nestedToml)))),
						true, true, "mezz_config", ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of(
						"two-jarjar-mods",
						Map.of(
								"META-INF/jarjar/one.jar",
								jar(Map.of("META-INF/neoforge.mods.toml", bytes(nestedToml))),
								"META-INF/jarjar/two.jar",
								jar(
										Map.of(
												"META-INF/neoforge.mods.toml",
												bytes(
														"modLoader = \"javafml\"\n[[mods]]\nmodId = \"two\"\nversion = \"1.0.0\"\n")))),
						true, true, null, ModEnvironment.UNKNOWN, Set.of()));
	}

	@Test
	void aJarVersionPlaceholderReadsTheManifestVersion() throws IOException {
		String toml = "modLoader = \"javafml\"\n[[mods]]\nmodId = \"versioned\"\nversion = \"${file.jarVersion}\"\n";
		Path jar = write(
				temporaryDirectory, "versioned.jar",
				jar(
						Map.of(
								"META-INF/neoforge.mods.toml", bytes(toml), "META-INF/MANIFEST.MF",
								manifestWithVersion("2.3.4"))));

		assertEquals("2.3.4", inspect(jar).version());
	}

	private static byte[] manifestWithVersion(String version) throws IOException {
		Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("Implementation-Version", version);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		manifest.write(bytes);
		return bytes.toByteArray();
	}

	@Test
	void aTruncatedArchiveWithANonJarNameIsNotAMod() throws IOException {
		Path archive = write(temporaryDirectory, "mod.jar.disabled", new byte[]{'P', 'K', 3, 4, 0, 0});

		JarFacts inspection = inspection(archive);

		assertFalse(inspection.mod());
		assertFalse(inspection.hasMetadata());
	}

	/** The cached verdict the Forge projection loader asks must match the uncached one jar for jar and loader for loader. */
	@Test
	void cachedLoaderCompatibilityMatchesTheUncachedCheck() throws IOException {
		byte[] fabricJson = bytes("{\"schemaVersion\": 1, \"id\": \"fabricmod\", \"version\": \"1.0.0\"}");
		byte[] forgeToml = bytes(toml(""));
		byte[] nestedForgeJar = jar(Map.of("META-INF/mods.toml", forgeToml));
		Map<String, Map<String, byte[]>> fixtures = Map.of(
				"fabric", Map.of("fabric.mod.json", fabricJson), "forge", Map.of("META-INF/mods.toml", forgeToml),
				"neoforge", Map.of("META-INF/neoforge.mods.toml", forgeToml), "fabric-with-jarjar",
				Map.of("fabric.mod.json", fabricJson, "META-INF/jarjar/nested.jar", nestedForgeJar), "neoforge-library",
				Map.of(
						"META-INF/neoforge.mods.toml", forgeToml, "META-INF/MANIFEST.MF",
						manifestWithFmlModType("GAMELIBRARY")),
				"forge-library",
				Map.of("META-INF/mods.toml", forgeToml, "META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY")),
				"service-only", Map.of(LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]), "fabric-with-service",
				Map.of("fabric.mod.json", fabricJson, LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]), "plain",
				Map.of("readme.txt", new byte[]{1}));
		Path directory = Files.createDirectories(temporaryDirectory.resolve("loader-parity"));
		try {
			for (Map.Entry<String, Map<String, byte[]>> fixture : fixtures.entrySet()) {
				Path jar = directory.resolve(fixture.getKey() + ".jar");
				Files.write(jar, jar(fixture.getValue()));
				JarFacts inspection = inspection(jar);
				for (String loader : List.of("fabric", "forge", "neoforge")) {
					assertEquals(
							JarFacts.inspect(jar).isCompatibleWith(loader), inspection.isCompatibleWith(loader),
							fixture.getKey() + " on " + loader);
				}
			}
			assertTrue(
					JarFacts.inspect(directory.resolve("fabric-with-jarjar.jar")).isCompatibleWith("forge"),
					"Forge discovers a JarJar nested mod whatever the outer metadata");
			assertTrue(
					JarFacts.inspect(directory.resolve("forge-library.jar")).isCompatibleWith("neoforge"),
					"a loader artifact is a Forge-family jar for both loaders");
		} finally {
			FileTrees.delete(directory);
		}
	}
}
