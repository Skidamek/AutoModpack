package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import io.airlift.compress.zstd.ZstdOutputStream;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.loader.NestedConflicts.Candidate;
import pl.skidam.automodpack_core.loader.NestedConflicts.Collider;
import pl.skidam.automodpack_core.loader.NestedConflicts.StandardRoot;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The loader's file and dependency decisions: what a jar is, which loader may load it, what nested mods conflict, how
 * the cache remembers a verdict, which jars a request keeps, and how the generated bundle is written. Every case drives
 * the production inspection or detector over a real jar fixture.
 */
class LoaderTest {
	@TempDir
	Path temporaryDirectory;

	private int caches;

	// --- file inspection ---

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
		Path jar = write("tomlmod.jar", jar(Map.of("META-INF/mods.toml", bytes(toml))));

		FileInspection.Mod mod = inspect(jar);

		assertEquals(Set.of("required_default", "mandatory_explicit", "required_type", "minecraft"), mod.deps());
		assertEquals(ModEnvironment.UNIVERSAL, mod.environment(), "a minecraft dependency side is not this jar's environment");
	}

	@Test
	void tomlDependencySemanticsFollowTheMetadataFile() throws IOException {
		String toml = "modLoader = \"javafml\"\n[[mods]]\nmodId = \"tomlmod\"\n[[dependencies.tomlmod]]\nmodId = \"legacy_optional\"\nmandatory = false\n";
		Path forge = write("forgemod.jar", jar(Map.of("META-INF/mods.toml", bytes(toml))));
		Path neoforge = write("neoforgemod.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes(toml))));

		assertEquals(Set.of(), inspect(forge).deps(), "Forge honors mandatory");
		assertEquals(Set.of("legacy_optional"), inspect(neoforge).deps(), "NeoForge ignores it and an absent type is required");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("displayTests")
	void displayTestDecidesWhetherAClientMayLackTheJar(String name, String metadataFile, String displayTest, ClientPresence presence, boolean mayBeAbsent, boolean serverOnly) throws IOException {
		Path jar = write(name + ".jar", jar(Map.of(metadataFile, bytes(toml(displayTest)))));

		FileInspection.Inspection inspection = inspection(jar);

		assertEquals(presence, inspection.clientPresence(), name);
		assertEquals(mayBeAbsent, inspection.clientMayBeAbsent(), name);
		assertEquals(serverOnly, inspection.declaresServerOnly(), name);
	}

	static Stream<Arguments> displayTests() {
		return Stream.of(
				Arguments.of("forge-default", "META-INF/mods.toml", "", ClientPresence.REQUIRED, false, false),
				Arguments.of("forge-server", "META-INF/mods.toml", "displayTest = \"IGNORE_SERVER_VERSION\"\n", ClientPresence.SERVER_ONLY, true, true),
				Arguments.of("forge-optional", "META-INF/mods.toml", "displayTest = \"IGNORE_ALL_VERSION\"\n", ClientPresence.OPTIONAL, true, false),
				Arguments.of("forge-none", "META-INF/mods.toml", "displayTest = \"NONE\"\n", ClientPresence.REQUIRED, false, false),
				Arguments.of("neoforge-dropped-key", "META-INF/neoforge.mods.toml", "displayTest = \"IGNORE_SERVER_VERSION\"\n", ClientPresence.OPTIONAL, true, false));
	}

	@Test
	void nestedJarJarsWithholdTheDisplayTestPromise() throws IOException {
		Path jar = write("nesting.jar", jar(Map.of("META-INF/mods.toml", bytes(toml("displayTest = \"IGNORE_SERVER_VERSION\"\n")), "META-INF/jarjar/nested.jar",
				jar(Map.of("fabric.mod.json", bytes("{\"id\": \"nested\", \"version\": \"1.0.0\"}"))))));

		FileInspection.Inspection inspection = inspection(jar);

		assertEquals(ClientPresence.REQUIRED, inspection.clientPresence(), "the root entry cannot speak for nested jars");
		assertFalse(inspection.clientMayBeAbsent());
		assertFalse(inspection.declaresServerOnly());
	}

	@Test
	void fabricJsonEnvironmentMatchesMetadata() throws IOException {
		Path jar = write("jsonmod.jar", jar(Map.of("fabric.mod.json", bytes("{\"id\": \"jsonmod\", \"version\": \"2.0.0\", \"environment\": \"client\", \"depends\": {\"fabric-api\": \"*\"}}"))));

		FileInspection.Mod mod = inspect(jar);

		assertEquals("2.0.0", mod.version());
		assertEquals(Set.of("jsonmod"), mod.IDs());
		assertEquals(Set.of("fabric-api"), mod.deps());
		assertEquals(ModEnvironment.CLIENT, mod.environment());
	}

	@Test
	void nestedTreesStayReadableAtDepthTwo() throws IOException {
		String root = "{\"id\": \"depthmod\", \"version\": \"1.0.0\", \"jars\": [{\"file\": \"META-INF/jars/mid.jar\"}]}";
		String mid = "{\"id\": \"depthmod\", \"version\": \"1.0.0\", \"jars\": [{\"file\": \"META-INF/jars/deep.jar\"}]}";
		String deep = "{\"id\": \"depthmod\", \"version\": \"1.0.0\"}";
		Path jar = write("rootmod.jar", jar(Map.of("fabric.mod.json", bytes(root), "META-INF/jars/mid.jar",
				jar(Map.of("fabric.mod.json", bytes(mid), "META-INF/jars/deep.jar", jar(Map.of("fabric.mod.json", bytes(deep))))))));

		FileInspection.Mod mod = inspect(jar);

		assertEquals("depthmod", onlyNested(onlyNested(mod)).id());
	}

	@Test
	void undeclaredJarEntriesAreNotModNests() throws IOException {
		Path jar = write("undeclared.jar", jar(Map.of("fabric.mod.json", bytes("{\"id\": \"rootmod\", \"version\": \"1.0.0\"}"), "META-INF/jars/stowaway.jar",
				jar(Map.of("fabric.mod.json", bytes("{\"id\": \"stowaway\", \"version\": \"1.0.0\"}"))))));

		assertEquals(Set.of(), inspect(jar).nestedMods());
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("jarKinds")
	void jarKindDecidesWhetherItIsAMod(String name, Map<String, byte[]> entries, boolean mod, boolean uncachedMod, String expectedId, ModEnvironment environment, Set<String> services)
			throws IOException {
		Path jar = write(name + ".jar", jar(entries));

		FileInspection.Inspection inspection = inspection(jar);

		assertEquals(mod, inspection.mod(), name);
		assertEquals(uncachedMod, FileInspection.isMod(jar), name);
		assertEquals(expectedId, inspection.metadata() == null ? null : inspection.metadata().id(), name);
		if (inspection.metadata() != null) assertEquals(jar, inspection.metadata().path(), name);
		if (mod && inspection.metadata() == null) assertEquals(environment, inspection.environment(), name);
		if (!services.isEmpty()) assertTrue(inspection.providesAny(services), name);
	}

	static Stream<Arguments> jarKinds() throws IOException {
		String nestedToml = "modLoader = \"javafml\"\n[[mods]]\nmodId = \"mezz_config\"\nversion = \"0.6.9\"\n";
		return Stream.of(
				Arguments.of("plain-archive", Map.of("data/x.txt", new byte[0]), false, false, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of("incomplete-fabric", Map.of("fabric.mod.json", bytes("{\"version\": \"1.0.0\"}")), false, true, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of("fml-mod-type-without-metadata", Map.of("META-INF/MANIFEST.MF", manifestWithFmlModType("MOD")), false, false, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of("service-only", Map.of(LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]), true, true, null, ModEnvironment.UNKNOWN, Set.of(LoaderServicePaths.FORGE_MOD_LOCATOR)),
				Arguments.of("forge-window-service", Map.of(LoaderServicePaths.FORGE_IMMEDIATE_WINDOW_PROVIDER, new byte[0]), true, true, null, ModEnvironment.UNKNOWN,
						Set.of(LoaderServicePaths.FORGE_IMMEDIATE_WINDOW_PROVIDER)),
				Arguments.of("gamelibrary-empty", Map.of("META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY")), true, true, null, ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of("gamelibrary-wrapper",
						Map.of("META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY"), "META-INF/jarjar/mezz_config.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes(nestedToml)))),
						true, true, "mezz_config", ModEnvironment.UNKNOWN, Set.of()),
				Arguments.of("two-jarjar-mods", Map.of("META-INF/jarjar/one.jar", jar(Map.of("META-INF/neoforge.mods.toml", bytes(nestedToml))), "META-INF/jarjar/two.jar",
						jar(Map.of("META-INF/neoforge.mods.toml", bytes("modLoader = \"javafml\"\n[[mods]]\nmodId = \"two\"\nversion = \"1.0.0\"\n")))), true, true, null,
						ModEnvironment.UNKNOWN, Set.of()));
	}

	@Test
	void aTruncatedArchiveWithANonJarNameIsNotAMod() throws IOException {
		Path archive = write("mod.jar.disabled", new byte[]{'P', 'K', 3, 4, 0, 0});

		FileInspection.Inspection inspection = inspection(archive);

		assertFalse(inspection.mod());
		assertNull(inspection.metadata());
	}

	/** The cached verdict the Forge projection loader asks must match the uncached one jar for jar and loader for loader. */
	@Test
	void cachedLoaderCompatibilityMatchesTheUncachedCheck() throws IOException {
		byte[] fabricJson = bytes("{\"schemaVersion\": 1, \"id\": \"fabricmod\", \"version\": \"1.0.0\"}");
		byte[] forgeToml = bytes(toml(""));
		byte[] nestedForgeJar = jar(Map.of("META-INF/mods.toml", forgeToml));
		Map<String, Map<String, byte[]>> fixtures = Map.of(
				"fabric", Map.of("fabric.mod.json", fabricJson),
				"forge", Map.of("META-INF/mods.toml", forgeToml),
				"neoforge", Map.of("META-INF/neoforge.mods.toml", forgeToml),
				"fabric-with-jarjar", Map.of("fabric.mod.json", fabricJson, "META-INF/jarjar/nested.jar", nestedForgeJar),
				"neoforge-library", Map.of("META-INF/neoforge.mods.toml", forgeToml, "META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY")),
				"forge-library", Map.of("META-INF/mods.toml", forgeToml, "META-INF/MANIFEST.MF", manifestWithFmlModType("GAMELIBRARY")),
				"service-only", Map.of(LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]),
				"fabric-with-service", Map.of("fabric.mod.json", fabricJson, LoaderServicePaths.FORGE_MOD_LOCATOR, new byte[0]),
				"plain", Map.of("readme.txt", new byte[]{1}));
		Path directory = Files.createDirectories(temporaryDirectory.resolve("loader-parity"));
		try {
			for (Map.Entry<String, Map<String, byte[]>> fixture : fixtures.entrySet()) {
				Path jar = directory.resolve(fixture.getKey() + ".jar");
				Files.write(jar, jar(fixture.getValue()));
				FileInspection.Inspection inspection = inspection(jar);
				for (String loader : List.of("fabric", "forge", "neoforge"))
					assertEquals(FileInspection.isModCompatible(jar, loader), inspection.isCompatibleWith(loader), fixture.getKey() + " on " + loader);
			}
			assertTrue(FileInspection.isModCompatible(directory.resolve("fabric-with-jarjar.jar"), "forge"), "Forge discovers a JarJar nested mod whatever the outer metadata");
			assertTrue(FileInspection.isModCompatible(directory.resolve("forge-library.jar"), "neoforge"), "a loader artifact is a Forge-family jar for both loaders");
		} finally {
			FileTrees.delete(directory);
		}
	}

	// --- nested conflicts ---

	private static final String ROOT_HASH = "1111111111111111111111111111111111111111";

	private record Expectation(String entry, List<Collider> colliders) {}

	private record ConflictCase(String name, List<NestedConflicts.PackRoot> roots, List<StandardRoot> standards, Set<String> ids, Set<String> previous, Set<String> forceCopy,
			List<Expectation> expected) {}

	private static Expectation expected(String entry, Collider... colliders) {
		return new Expectation(entry, List.of(colliders));
	}

	private static Expectation entry(String entry) {
		return new Expectation(entry, null);
	}

	private static ConflictCase conflict(String name, List<NestedConflicts.PackRoot> roots, List<StandardRoot> standards, List<Expectation> expected) {
		return new ConflictCase(name, roots, standards, Set.of(), Set.of(), Set.of(), expected);
	}

	private static ConflictCase conflict(String name, List<NestedConflicts.PackRoot> roots, List<StandardRoot> standards, Set<String> ids, Set<String> previous, Set<String> forceCopy,
			List<Expectation> expected) {
		return new ConflictCase(name, roots, standards, ids, previous, forceCopy, expected);
	}

	static Stream<ConflictCase> conflicts() {
		FileInspection.Mod packApi = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/api.jar", "2.0.0", Set.of("fabric-api"), Set.of()));
		FileInspection.Mod equalPack = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/a.jar", "1.0.0", Set.of("a"), Set.of()));
		FileInspection.Mod winner = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/old.jar", "1.0.0", Set.of("a"), Set.of()),
				tree("/META-INF/jars/z.jar", "3.0.0", Set.of("a"), Set.of()), tree("/META-INF/jars/b.jar", "3.0.0", Set.of("a"), Set.of()));
		FileInspection.Mod covered = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/shared.jar", "2.0.0", Set.of("a", "b"), Set.of()));
		FileInspection.Mod colliders = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/winner.jar", "2.0.0", Set.of("a", "b"), Set.of()));
		FileInspection.Mod parseablePack = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/a.jar", "2.0.0", Set.of("a"), Set.of()));
		FileInspection.Mod missingPack = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/a.jar", null, Set.of("a"), Set.of()));
		FileInspection.Mod drag = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("sib")),
				tree("/META-INF/jars/sib.jar", "1.0.0", Set.of("sib"), Set.of()));
		return Stream.of(
				conflict("newer nested id becomes a copy", List.of(root(packApi)), List.of(standard("mods/local.jar", nested(Set.of("fabric-api"), "1.0.0"))),
						List.of(expected("mods/pack.jar/META-INF/jars/api.jar", new Collider("mods/local.jar", ROOT_HASH)))),
				conflict("equal nesting never copies", List.of(root(equalPack)), List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))), List.of()),
				conflict("older nesting never copies", List.of(root(equalPack)), List.of(standard("mods/local.jar", nested(Set.of("a"), "2.0.0"))), List.of()),
				conflict("highest version then smaller path wins per id", List.of(root(winner)), List.of(standard("mods/local.jar", nested(Set.of("a"), "2.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/b.jar"))),
				conflict("a jar covered by a pack root id is never copied", List.of(root(covered)), List.of(standard("mods/local.jar", nested(Set.of("b"), "1.0.0"))), Set.of("A"), Set.of(),
						Set.of(), List.of()),
				conflict("a jar for an unrelated id is copied", List.of(root(covered)), List.of(standard("mods/local.jar", nested(Set.of("b"), "1.0.0"))), Set.of("other"), Set.of(),
						Set.of(), List.of(entry("mods/pack.jar/META-INF/jars/shared.jar"))),
				conflict("colliders carry only the roots that nest a beaten version", List.of(root(colliders)),
						List.of(standard("mods/old.jar", nested(Set.of("a"), "1.0.0"), nested(Set.of("b"), "1.5.0")),
								standard("mods/mixed.jar", nested(Set.of("a"), "3.0.0"), nested(Set.of("b"), "1.0.0")), standard("mods/new.jar", nested(Set.of("a"), "9.0.0"))),
						List.of(expected("mods/pack.jar/META-INF/jars/winner.jar", new Collider("mods/old.jar", ROOT_HASH), new Collider("mods/mixed.jar", ROOT_HASH)))),
				conflict("a missing version is never beaten", List.of(root(parseablePack)), List.of(standard("mods/local.jar", nested(Set.of("a"), null))), List.of()),
				conflict("a missing version never beats", List.of(root(missingPack)), List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))), List.of()),
				conflict("two parseable versions compare", List.of(root(parseablePack)), List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/a.jar"))),
				conflict("a winner drags the sibling providing its dependency", List.of(root(drag)), List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/sib.jar"), entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("a dependency already served by a standard root is never bundled", List.of(root(drag)),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0")), standard("mods/provider.jar", Set.of("sib"), Set.of())),
						List.of(entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("a drag excluded when its id is claimed by an emitted winner or a pack root",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("x", "px")),
								tree("/META-INF/jars/e.jar", "2.0.0", Set.of("x"), Set.of()), tree("/META-INF/jars/old-x.jar", "1.0.0", Set.of("x"), Set.of()),
								tree("/META-INF/jars/px.jar", "1.0.0", Set.of("px"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"), nested(Set.of("x"), "1.0.0"))), Set.of("PX"), Set.of(), Set.of(),
						List.of(entry("mods/pack.jar/META-INF/jars/e.jar"), entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("a winner sharing an id with an emitted winner is not emitted again",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/a.jar", "2.0.0", Set.of("x"), Set.of()),
								tree("/META-INF/jars/b.jar", "1.0.0", Set.of("x", "y"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("x"), "1.0.0"), nested(Set.of("y"), "0.5.0"))), List.of(entry("mods/pack.jar/META-INF/jars/a.jar"))),
				conflict("a bundled pack root drags another pack root providing its dependency",
						List.of(root("mods/a.jar", tree("a.jar", "1.0.0", Set.of("a"), Set.of("b"))), root("mods/b.jar", tree("b.jar", "1.0.0", Set.of("b"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("a"))),
						List.of(expected("mods/a.jar", new Collider("mods/one.jar", ROOT_HASH)), expected("mods/b.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict("a nested provider drags a provider from another pack root",
						List.of(root("mods/a.jar", tree("a.jar", "1.0.0", Set.of("a"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of("e")))),
								root("mods/b.jar", tree("b.jar", "1.0.0", Set.of("b"), Set.of(), tree("/META-INF/jars/e.jar", "1.0.0", Set.of("e"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(expected("mods/a.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH)),
								expected("mods/b.jar/META-INF/jars/e.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict("a dependency of a dragged sibling is dragged too",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d1")),
								tree("/META-INF/jars/d1.jar", "1.0.0", Set.of("d1"), Set.of("d2")), tree("/META-INF/jars/d2.jar", "1.0.0", Set.of("d2"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/d1.jar"), entry("mods/pack.jar/META-INF/jars/d2.jar"), entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("an unmet standard dependency emits the pack provider with its dependents",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")), standard("mods/two.jar", Set.of("two"), Set.of("d"))),
						List.of(expected("mods/pack.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH), new Collider("mods/two.jar", ROOT_HASH)))),
				conflict("a standard top-level provider suppresses the copy",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")), standard("mods/provider.jar", Set.of("d"), Set.of())), List.of()),
				conflict("a standard nested provider suppresses the copy",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")), standard("mods/provider.jar", Set.of("other"), Set.of(), nested(Set.of("d"), "9.0.0"))),
						List.of()),
				conflict("a claimed dependency does not emit another copy",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d")),
								tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/old.jar", nested(Set.of("a"), "1.0.0")), standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(entry("mods/pack.jar/META-INF/jars/d.jar"), entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("a dependent on an already emitted jar joins its colliders",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of("d")),
								tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/old.jar", nested(Set.of("a"), "1.0.0")), standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(expected("mods/pack.jar/META-INF/jars/d.jar", new Collider("mods/old.jar", ROOT_HASH), new Collider("mods/one.jar", ROOT_HASH)),
								entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("two pack roots sharing an id emit only one of them",
						List.of(root("mods/r1.jar", tree("r1.jar", "1.0.0", Set.of("lib", "a"), Set.of())), root("mods/r2.jar", tree("r2.jar", "1.0.0", Set.of("lib", "b"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("lib", "b")), standard("mods/two.jar", Set.of("two"), Set.of("lib"))), Set.of("lib", "a", "b"), Set.of(),
						Set.of(), List.of(entry("mods/r2.jar"))),
				conflict("same named nests at different depths stay distinct",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/lib.jar", "2.0.0", Set.of("p"), Set.of()),
								tree("/META-INF/jars/b.jar", "1.0.0", Set.of("b"), Set.of(), tree("/META-INF/jars/b.jar/META-INF/jars/lib.jar", "2.0.0", Set.of("q"), Set.of()))))),
						List.of(standard("mods/old-p.jar", nested(Set.of("p"), "1.0.0")), standard("mods/old-q.jar", nested(Set.of("q"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/b.jar/META-INF/jars/lib.jar"), entry("mods/pack.jar/META-INF/jars/lib.jar"))),
				conflict("an emitted jar ships its nests so their dependencies are dragged too",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(),
								tree("/META-INF/jars/w.jar", "2.0.0", Set.of("a"), Set.of(), tree("/META-INF/jars/inner.jar", "1.0.0", Set.of("inner"), Set.of("lib"))),
								tree("/META-INF/jars/lib.jar", "1.0.0", Set.of("lib"), Set.of())))),
						List.of(standard("mods/local.jar", nested(Set.of("a"), "1.0.0"))),
						List.of(entry("mods/pack.jar/META-INF/jars/lib.jar"), entry("mods/pack.jar/META-INF/jars/w.jar"))),
				conflict("a previously copied jar does not provision its own dependency",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")), standard("mods/d-1.0.0.jar", Set.of("d"), Set.of())), List.of()),
				conflict("knowing the copy keeps it emitted while its dependent lives",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")), standard("mods/d-1.0.0.jar", Set.of("d"), Set.of())), Set.of(), Set.of("mods/d-1.0.0.jar"),
						Set.of(), List.of(expected("mods/pack.jar/META-INF/jars/p.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict("an unmet dependency is served by the pack root itself",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack", "d"), Set.of()))), List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(),
						Set.of(), List.of(expected("mods/pack.jar", new Collider("mods/one.jar", ROOT_HASH)))),
				conflict("a pack root provider beats a nested provider of the same id",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack", "d"), Set.of(), tree("/META-INF/jars/nested.jar", "9.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(), Set.of(), List.of(entry("mods/pack.jar"))),
				conflict("a force copy pack root suppresses the dependency copy", List.of(root("mods/pack.jar", tree("pack.jar", "1.0.0", Set.of("pack", "d"), Set.of()))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("d"), Set.of(), Set.of("MODS/Pack.jar"), List.of()),
				conflict("a force copy pack root also provides its nested ids",
						List.of(root("mods/pack.jar", tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/d.jar", "1.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))), Set.of("pack"), Set.of(), Set.of("mods/pack.jar"), List.of()),
				conflict("a previously generated bundle does not provision its contents dependencies",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d")),
								standard("mods/" + ModpackPathPolicy.GENERATED_BUNDLE_NAME, Set.of("automodpack_generated", "d"), Set.of())),
						Set.of("pack"), Set.of(), Set.of(), List.of(entry("mods/pack.jar/META-INF/jars/p.jar"))),
				conflict("a dependency-driven provider drags its own dependencies",
						List.of(root(tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/p.jar", "2.0.0", Set.of("d"), Set.of("d2")),
								tree("/META-INF/jars/d2.jar", "1.0.0", Set.of("d2"), Set.of())))),
						List.of(standard("mods/one.jar", Set.of("one"), Set.of("d"))),
						List.of(entry("mods/pack.jar/META-INF/jars/d2.jar"), entry("mods/pack.jar/META-INF/jars/p.jar"))));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("conflicts")
	void nestedConflict(ConflictCase c) {
		List<Candidate> candidates = NestedConflicts.detect(c.roots(), c.standards(), c.ids(), c.previous(), c.forceCopy());

		assertEquals(c.expected().size(), candidates.size(), c.name());
		for (int index = 0; index < candidates.size(); index++) {
			Expectation expectation = c.expected().get(index);
			assertEquals(expectation.entry(), candidates.get(index).entryName(), c.name());
			if (expectation.colliders() != null) assertEquals(expectation.colliders(), candidates.get(index).colliders(), c.name());
		}
	}

	@Test
	void aPackRootClaimingTheReservedBundleIdIsRejected() {
		FileInspection.Mod impostor = tree("impostor.jar", "1.0.0", Set.of(GeneratedBundle.MOD_ID), Set.of());

		assertThrows(IllegalArgumentException.class, () -> NestedConflicts.detect(List.of(root(impostor)), List.of(), Set.of(), Set.of(), Set.of()));
	}

	@Test
	void aNestedJarClaimingTheReservedBundleIdIsRejectedToo() {
		FileInspection.Mod packRoot = tree("pack.jar", "1.0.0", Set.of("pack"), Set.of(), tree("/META-INF/jars/impostor.jar", "1.0.0", Set.of("other", GeneratedBundle.MOD_ID), Set.of()));

		assertThrows(IllegalArgumentException.class,
				() -> NestedConflicts.detect(List.of(root(packRoot)), List.of(standard("mods/local.jar", nested(Set.of("other"), "1.0.0"))), Set.of(), Set.of(), Set.of()));
	}

	private static List<String> entryNames(List<Candidate> candidates) {
		return candidates.stream().map(Candidate::entryName).toList();
	}

	private static NestedConflicts.PackRoot root(FileInspection.Mod tree) {
		return root("mods/pack.jar", tree);
	}

	private static NestedConflicts.PackRoot root(String logicalPath, FileInspection.Mod tree) {
		return new NestedConflicts.PackRoot(logicalPath, tree);
	}

	private static FileInspection.Mod nested(Set<String> ids, String version) {
		return new FileInspection.Mod(ids, null, version, Path.of("/META-INF/jars/nested.jar"), Set.of(), Set.of());
	}

	private static FileInspection.Mod tree(String path, String version, Set<String> ids, Set<String> deps, FileInspection.Mod... nested) {
		return new FileInspection.Mod(ids, null, version, Path.of(path), deps, Set.of(nested));
	}

	private static StandardRoot standard(String logicalPath, FileInspection.Mod... nested) {
		return standard(logicalPath, Set.of("root"), Set.of(), nested);
	}

	private static StandardRoot standard(String logicalPath, Set<String> ids, Set<String> deps, FileInspection.Mod... nested) {
		return new StandardRoot(logicalPath, new FileInspection.Mod(ids, ROOT_HASH, "1.0.0", Path.of(logicalPath), deps, Set.of(nested)));
	}

	// --- the mod file cache remembers verdicts by content ---

	@Test
	void reusesMetadataForTheSameContentAtAnotherPath() throws Exception {
		Path first = temporaryDirectory.resolve("first.jar");
		Path second = temporaryDirectory.resolve("second.jar");
		writeMod(first);
		Files.copy(first, second);

		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(temporaryDirectory.resolve("mod-cache"))) {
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

		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			modCache.inspect(pack, hashCache).metadata();
			modCache.inspect(dependent, hashCache).metadata();
		}
		Path copied = temporaryDirectory.resolve("mod-cache-nested-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(copied)) {
			FileInspection.Mod cachedPack = modCache.inspect(pack, hashCache).metadata();
			FileInspection.Mod cachedDependent = modCache.inspect(dependent, hashCache).metadata();
			FileInspection.Mod nested = cachedPack.nestedMods().iterator().next();

			assertEquals(Path.of("META-INF/jars/nesteddep-lib.jar"), nested.path());
			assertEquals(List.of("mods/pack.jar/META-INF/jars/nesteddep-lib.jar"),
					entryNames(NestedConflicts.detect(List.of(new NestedConflicts.PackRoot("mods/pack.jar", cachedPack)),
							List.of(new NestedConflicts.StandardRoot("mods/dependent.jar", cachedDependent)), cachedPack.IDs(), Set.of(), Set.of())));
		}
	}

	@Test
	void inspectsAnExtensionlessContentAddressedArchive() throws Exception {
		Path source = temporaryDirectory.resolve("source.jar");
		Path contentAddressedObject = temporaryDirectory.resolve("objects").resolve("content-hash");
		writeMod(source);
		Files.createDirectories(contentAddressedObject.getParent());
		Files.copy(source, contentAddressedObject);

		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(temporaryDirectory.resolve("mod-cache"))) {
			FileInspection.Mod mod = modCache.inspect(contentAddressedObject, hashCache).metadata();

			assertNotNull(mod);
			assertEquals(contentAddressedObject.toAbsolutePath().normalize(), mod.path());
			assertEquals("example", mod.IDs().iterator().next());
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

		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertTrue(modCache.inspect(jar, hashCache).mod());
		}

		Path copied = temporaryDirectory.resolve("mod-cache-copy.bin");
		Files.copy(cacheFile, copied);
		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(copied)) {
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
		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
		}

		byte[] bytes = Files.readAllBytes(cacheFile);
		bytes[7] = (byte) (bytes[7] + 1);
		Path copied = temporaryDirectory.resolve("mod-cache-version-copy.bin");
		Files.write(copied, bytes);
		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(copied)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
			assertEquals(List.of(), setAsideCopies(), "a format version bump is a rebuild, not corruption");
		}
	}

	@Test
	void unreadableCacheFileIsDeletedNotSetAside() throws Exception {
		Path jar = temporaryDirectory.resolve("mod.jar");
		Path cacheFile = temporaryDirectory.resolve("mod-cache-unreadable.bin");
		writeMod(jar);
		Files.writeString(cacheFile, "not-a-binary-cache", StandardCharsets.UTF_8);

		try (FileCache hashCache = FileCache.open(cacheDirectory()); ModFileCache modCache = ModFileCache.open(cacheFile)) {
			assertNotNull(modCache.inspect(jar, hashCache).metadata());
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
		byte[] nested = jar(Map.of("fabric.mod.json", bytes("{\"id\":\"nesteddep_lib\",\"version\":\"1.0.0\"}")));
		try (OutputStream output = Files.newOutputStream(path); JarOutputStream zip = new JarOutputStream(output)) {
			zip.putNextEntry(new JarEntry("fabric.mod.json"));
			zip.write(bytes("{\"id\":\"nesteddep_pack\",\"version\":\"1.0.0\",\"jars\":[{\"file\":\"META-INF/jars/nesteddep-lib.jar\"}]}"));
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

	// --- requested candidates keep the selected subtree ---

	private record Node(String id, boolean root, List<Path> paths, List<String> provides, Collection<Node> nested) {
		Node {
			paths = List.copyOf(paths);
			provides = List.copyOf(provides);
			nested = List.copyOf(nested);
		}
	}

	private static final RequestedCandidates.Accessor<Node> ACCESSOR = new RequestedCandidates.Accessor<>() {
		@Override
		public boolean isRoot(Node candidate) {
			return candidate.root;
		}

		@Override
		public List<Path> paths(Node candidate) {
			return candidate.paths;
		}

		@Override
		public Collection<Node> nestedMods(Node candidate) {
			return candidate.nested;
		}

		@Override
		public Set<String> ids(Node candidate) {
			Set<String> ids = new HashSet<>(candidate.provides);
			ids.add(candidate.id);
			return ids;
		}
	};

	private static Node root(String id, Path directory, Node... nested) {
		return new Node(id, true, List.of(directory.resolve(id + ".jar")), List.of(), List.of(nested));
	}

	private static Node nested(String id, Node... nested) {
		return new Node(id, false, List.of(), List.of(), List.of(nested));
	}

	private static Node nestedProviding(String id, String provided, Node... nested) {
		return new Node(id, false, List.of(), List.of(provided), List.of(nested));
	}

	private static ModpackLoadRequest request(Node... requested) {
		return new ModpackLoadRequest(Path.of("/pack/mods"), Arrays.stream(requested).flatMap(node -> node.paths.stream()).toList());
	}

	private static List<String> ids(Collection<Node> candidates) {
		return candidates.stream().map(node -> node.id).toList();
	}

	private record CandidateCase(String name, List<Node> candidates, List<String> requestedIds, Set<String> instanceProvides, List<String> expected) {}

	static Stream<CandidateCase> candidateCases() {
		Node shared = nested("shared");
		Node yumiCommonsCore = nested("yumi_commons_core");
		Node yumiEvent = nested("yumi_commons_event");
		Node yumiCore = nested("yumi_mc_core", yumiEvent, yumiCommonsCore);
		Node pinnedNested = nested("pinned_nested");
		Node requestedNested = nested("requested_nested");
		Node kotlin = nested("kotlin_stdlib");
		Node sidecarStdlib = nested("sidecar_stdlib");
		Node nestedKotlin = nestedProviding("kotlin_sidecar", "fabric-language-kotlin", sidecarStdlib);
		Node ownLibrary = nested("own_library");
		return Stream.of(
				new CandidateCase("whole nested subtree", List.of(root("trinkets_updated", Path.of("/pack/mods"), yumiCore), yumiCore, yumiEvent, yumiCommonsCore), List.of("trinkets_updated"),
						Set.of(), List.of("trinkets_updated", "yumi_mc_core", "yumi_commons_core", "yumi_commons_event")),
				new CandidateCase("does not invent dropped nested candidates", List.of(root("requested", Path.of("/pack/mods"), nested("client_only_nested"))), List.of("requested"), Set.of(),
						List.of("requested")),
				new CandidateCase("drops unrequested roots with their subtree",
						List.of(root("pinned", Path.of("/pack/mods"), pinnedNested), pinnedNested, root("requested", Path.of("/pack/mods"), requestedNested), requestedNested), List.of("requested"),
						Set.of(), List.of("requested", "requested_nested")),
				new CandidateCase("keeps a nested mod also nested under a dropped root",
						List.of(root("dropped", Path.of("/pack/mods"), shared), root("requested", Path.of("/pack/mods"), shared), shared), List.of("requested"), Set.of(),
						List.of("requested", "shared")),
				new CandidateCase("keeps pathless roots", List.of(new Node("java", true, List.of(), List.of(), List.of())), List.of(), Set.of(), List.of("java")),
				new CandidateCase("keeps the instance copies of the ids it provides", List.of(root("fabric-language-kotlin", Path.of("/instance/mods"), kotlin), kotlin), List.of(),
						Set.of("fabric-language-kotlin", "kotlin_stdlib"), List.of("fabric-language-kotlin", "kotlin_stdlib")),
				new CandidateCase("drops the projection root the instance already provides",
						List.of(root("fabric-language-kotlin", Path.of("/pack/mods"), nested("pack_kotlin_stdlib")), nested("pack_kotlin_stdlib"), root("requested", Path.of("/pack/mods"))),
						List.of("fabric-language-kotlin", "requested"), Set.of("fabric-language-kotlin"), List.of("requested")),
				new CandidateCase("drops the nested copy providing an id the instance already provides",
						List.of(root("carrier", Path.of("/pack/mods"), nestedKotlin, ownLibrary), nestedKotlin, sidecarStdlib, ownLibrary), List.of("carrier"),
						Set.of("fabric-language-kotlin"), List.of("carrier", "own_library")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("candidateCases")
	void requestedCandidates(CandidateCase c) {
		Node[] requested = c.candidates().stream().filter(node -> node.root() && c.requestedIds().contains(node.id())).toArray(Node[]::new);
		assertEquals(new HashSet<>(c.expected()), new HashSet<>(ids(RequestedCandidates.keep(c.candidates(), ACCESSOR, request(requested), c.instanceProvides()))));
	}

	// --- projection load selection and pin protection ---

	private static final String LIVE_HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
	private static final String PACK_HASH = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

	private static ModpackLoadSelection.Jar jar(Path path, String logicalPath, String hash, String id) {
		return new ModpackLoadSelection.Jar(path, logicalPath, hash, false, Set.of(id));
	}

	private static List<Path> select(ModpackLoadSelection.Jar... jars) {
		return ModpackLoadSelection.select(List.of(jars), Set.of(), Set.of(), List.of(), List.of()).paths();
	}

	private record SelectCase(String name, List<ModpackLoadSelection.Jar> jars, Set<String> livePaths, Set<String> liveHashes, List<Set<String>> pinnedIds, List<String> pinnedPaths,
			List<Path> expected) {}

	static Stream<SelectCase> selectCases() {
		Path root = Path.of("build", "active", "mods");
		Path sodium = root.resolve("sodium.jar");
		Path controlify = root.resolve("controlify.jar");
		return Stream.of(
				new SelectCase("skips a projection jar already present by hash", List.of(jar(sodium, "mods/sodium.jar", LIVE_HASH, "sodium")), Set.of(), Set.of(LIVE_HASH), List.of(), List.of(),
						List.of()),
				new SelectCase("skips a pinned overlapping projection jar and keeps others",
						List.of(jar(controlify, "mods/controlify.jar", PACK_HASH, "controlify"), jar(sodium, "mods/sodium.jar", PACK_HASH, "sodium")), Set.of(), Set.of(),
						List.of(Set.of("controlify")), List.of("controlify"), List.of(sodium.toAbsolutePath().normalize())),
				new SelectCase("a listed pin without a live jar still loads the pack copy", List.of(jar(controlify, "mods/controlify.jar", PACK_HASH, "controlify")), Set.of(), Set.of(),
						List.of(Set.of("sodium")), List.of("controlify"), List.of(controlify.toAbsolutePath().normalize())),
				new SelectCase("skips editable active mods without a live copy", List.of(new ModpackLoadSelection.Jar(sodium, "mods/sodium.jar", PACK_HASH, true, Set.of("sodium"))),
						Set.of(), Set.of(), List.of(), List.of(), List.of()),
				new SelectCase("skips projection jars with a live jar at the same path", List.of(jar(sodium, "mods/sodium.jar", PACK_HASH, "sodium")), Set.of("mods/sodium.jar"),
						Set.of(LIVE_HASH), List.of(), List.of(), List.of()));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("selectCases")
	void projectionSelection(SelectCase c) {
		assertEquals(c.expected(), ModpackLoadSelection.select(c.jars(), c.livePaths(), c.liveHashes(), c.pinnedIds(), c.pinnedPaths()).paths(), c.name());
	}

	@Test
	void namesTheOneFactThatLeftEachProjectionJarOut() {
		Path root = Path.of("build", "active", "mods");
		ModpackLoadSelection.Selection selection = ModpackLoadSelection.select(
				List.of(new ModpackLoadSelection.Jar(root.resolve("editable.jar"), "mods/editable.jar", PACK_HASH, true, Set.of("editable")),
						jar(root.resolve("same-path.jar"), "mods/same-path.jar", PACK_HASH, "same-path"), jar(root.resolve("same-bytes.jar"), "mods/same-bytes.jar", LIVE_HASH, "same-bytes"),
						jar(root.resolve("pinned.jar"), "mods/pinned.jar", PACK_HASH, "pinned")),
				Set.of("mods/same-path.jar"), Set.of(LIVE_HASH), List.of(Set.of("pinned")), List.of("pinned"));

		assertEquals(List.of(), selection.paths());
		assertEquals(List.of(ModpackLoadSelection.Reason.LIVE_PATH, ModpackLoadSelection.Reason.LIVE_HASH, ModpackLoadSelection.Reason.PINNED),
				selection.excluded().stream().filter(excluded -> excluded.reason() != ModpackLoadSelection.Reason.EDITABLE).map(ModpackLoadSelection.Excluded::reason).toList());
		assertEquals(1, selection.excludedBy(ModpackLoadSelection.Reason.EDITABLE));
	}

	@Test
	void normalizesIdsAndDropsReservedAutomodpack() {
		assertEquals(List.of("controlify", "ias"), PinnedMods.normalize(List.of(" Controlify ", "IAS", "automodpack", "controlify")));
	}

	@Test
	void protectsProjectionIdsThatOverlapAPresentPinnedLiveJar() {
		Set<String> protectedIds = PinnedMods.protectedIds(List.of("controlify"), List.of(Set.of("controlify-pro", "controlify"), Set.of("sodium")));
		assertTrue(PinnedMods.protects(protectedIds, Set.of("controlify")));
		assertTrue(PinnedMods.protects(protectedIds, Set.of("controlify-pro")));
		assertFalse(PinnedMods.protects(protectedIds, Set.of("sodium")));
	}

	@Test
	void missingLiveJarDoesNotProtectThePackCopy() {
		assertTrue(PinnedMods.protectedIds(List.of("controlify"), List.of(Set.of("sodium"))).isEmpty());
	}

	// --- the load request's root gate ---

	@Test
	void carriesOneNormalizedRootAndStableNestedPaths() {
		Path root = Path.of("build", "active", "mods");
		Path nested = root.resolve("nested/b.jar");
		Path direct = root.resolve("a.jar");

		ModpackLoadRequest request = new ModpackLoadRequest(root, List.of(nested, direct, nested));

		assertEquals(root.toAbsolutePath().normalize(), request.activeModsDirectory());
		assertEquals(List.of(direct.toAbsolutePath().normalize(), nested.toAbsolutePath().normalize()), request.modpackMods());
	}

	@Test
	void rejectsPathsOutsideTheExplicitLoaderRoot() {
		Path root = Path.of("build", "active", "mods");

		assertThrows(IllegalArgumentException.class, () -> new ModpackLoadRequest(root, List.of(root.resolveSibling("escape.jar"))));
		assertThrows(IllegalArgumentException.class, () -> new ModpackLoadRequest(root, List.of(root)));
	}

	@Test
	void allowsJarsOutsideTheProjectionAndOnlyRequestedProjectionJars() {
		Path root = Path.of("build", "active", "mods");
		Path requested = root.resolve("keep.jar");
		Path skipped = root.resolve("skip.jar");
		Path live = root.resolveSibling("live.jar");
		ModpackLoadRequest request = new ModpackLoadRequest(root, List.of(requested));

		assertTrue(request.allowsProjectionJar(requested));
		assertFalse(request.allowsProjectionJar(skipped));
		assertTrue(request.allowsProjectionJar(live));
		assertTrue(request.isProjectionJar(skipped));
		assertFalse(request.isProjectionJar(live));
	}

	@Test
	void readsAProjectionReachedThroughALinkAsTheSameProjection() throws IOException {
		Path real = Files.createDirectories(temporaryDirectory.resolve("real").resolve("active").resolve("mods"));
		Path requested = Files.writeString(real.resolve("requested.jar"), "requested");
		Path skipped = Files.writeString(real.resolve("skipped.jar"), "skipped");
		Path link;
		try {
			link = Files.createSymbolicLink(temporaryDirectory.resolve("instance"), real.getParent().getParent());
		} catch (IOException | UnsupportedOperationException unavailable) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + unavailable);
			return;
		}

		ModpackLoadRequest request = new ModpackLoadRequest(link.resolve("active").resolve("mods"), List.of(link.resolve("active").resolve("mods").resolve("requested.jar")));

		assertTrue(request.allowsProjectionJar(requested));
		assertFalse(request.allowsProjectionJar(skipped));
		assertTrue(request.isProjectionJar(skipped));
		Path live = Files.createDirectories(real.resolveSibling("live")).resolve("live.jar");
		assertFalse(request.isProjectionJar(live));
		assertTrue(request.allowsProjectionJar(live));
	}

	// --- the impl manifest and store ---

	private static final String DIGEST = "a".repeat(40);
	private static final String SLICE_A_SHA1 = "b".repeat(40);
	private static final String SLICE_B_SHA1 = "c".repeat(40);

	@Test
	void parsesEntries() {
		ImplManifest manifest = parse(manifestJson());

		assertEquals(DIGEST, manifest.digest());
		assertEquals(2, manifest.entries().size());
		ImplManifest.Entry first = manifest.entries().stream().filter(entry -> entry.id().equals("1.20.1-fabric")).findFirst().orElseThrow();
		assertEquals(List.of("1.20", "1.20.1"), first.covers());
		assertEquals(1024, first.offset());
		assertEquals(8192, first.length());
		assertEquals(SLICE_A_SHA1, first.sha1());
		ImplManifest.Entry second = manifest.entries().stream().filter(entry -> entry.id().equals("26.1-fabric")).findFirst().orElseThrow();
		assertEquals(List.of("~26.1"), second.covers());
		assertEquals(1024L + 8192L, second.offset());
		assertEquals(1, second.length());
	}

	@Test
	void resolvesPatchReleasesToTheCoveringTarget() {
		ImplManifest manifest = parse(manifestJson());

		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.2").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.3").id());
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1.2-rc1").id());
		assertEquals("1.20.1-fabric", manifest.entryFor("fabric", "1.20.1").id());
		assertEquals("1.20.1-fabric", manifest.entryFor("fabric", "1.20").id());
	}

	@Test
	void uncoveredVersionsCrashWithTheCoverage() {
		ImplManifest manifest = parse(manifestJson());

		IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> manifest.entryFor("neoforge", "1.20.1"));
		assertTrue(thrown.getMessage().contains("1.20.1") && thrown.getMessage().contains("26.1-fabric [~26.1]"));
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.2"));
	}

	@Test
	void ambiguousCoverageCrashes() {
		ImplManifest manifest = parse(ambiguousManifestJson());

		IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.1.1"));
		assertTrue(thrown.getMessage().contains("26.1-fabric") && thrown.getMessage().contains("26.1.1-fabric") && thrown.getMessage().contains("ambiguous"));
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.1.1.5"));
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
	}

	@Test
	void splitOffPatchLineResolvesWithoutAmbiguity() {
		ImplManifest manifest = parse(splitManifestJson());

		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.1").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.2").id());
		assertEquals("26.1.1-fabric", manifest.entryFor("fabric", "26.1.9.9").id());
		assertThrows(IllegalStateException.class, () -> manifest.entryFor("fabric", "26.2"));
		assertEquals("26.1-fabric", manifest.entryFor("fabric", "26.1-rc1").id());
	}

	@Test
	void rejectsMalformedManifests() {
		assertThrows(IllegalStateException.class, () -> parse("not json"));
		assertThrows(IllegalStateException.class, () -> parse("{\"digest\":\"a\"}"));
		assertThrows(IllegalStateException.class, () -> parse("{\"impls\":[]}"));
		assertThrows(IllegalStateException.class, () -> parse("{\"digest\":\"" + DIGEST + "\",\"impls\":[{\"id\":\"x\",\"covers\":[],\"offset\":0}]}"));
		assertThrows(IllegalStateException.class,
				() -> parse("{\"digest\":\"" + DIGEST + "\",\"impls\":[{\"id\":\"x\",\"covers\":[],\"offset\":-1,\"length\":1,\"sha1\":\"" + SLICE_A_SHA1 + "\"}]}"));
		assertThrows(IllegalStateException.class, () -> parse("{\"digest\":\"zz\",\"impls\":[]}"));
		assertThrows(IllegalStateException.class,
				() -> parse("{\"digest\":\"" + DIGEST + "\",\"impls\":[{\"id\":\"x\",\"covers\":[],\"offset\":0,\"length\":1,\"sha1\":\"zz\"}]}"));
		assertThrows(IllegalStateException.class,
				() -> parse("{\"digest\":\"" + DIGEST + "\",\"impls\":[{\"id\":\"x\",\"covers\":[\"26\"],\"offset\":0,\"length\":1,\"sha1\":\"" + SLICE_A_SHA1 + "\"}]}"));
		assertThrows(IllegalStateException.class,
				() -> parse("{\"digest\":\"" + DIGEST + "\",\"impls\":[{\"id\":\"x\",\"covers\":[\"~\"],\"offset\":0,\"length\":1,\"sha1\":\"" + SLICE_A_SHA1 + "\"}]}"));
	}

	private static ImplManifest parse(String json) {
		return ImplManifest.parse(bytes(json));
	}

	private static String manifestJson() {
		StringBuilder json = new StringBuilder();
		json.append("{\"digest\":\"").append(DIGEST).append("\",\"impls\":[");
		entry(json, "1.20.1-fabric", List.of("1.20", "1.20.1"), 1024, 8192, SLICE_A_SHA1);
		json.append(',');
		entry(json, "26.1-fabric", List.of("~26.1"), 1024 + 8192, 1, SLICE_B_SHA1);
		return json.append("]}").toString();
	}

	private static String ambiguousManifestJson() {
		StringBuilder json = new StringBuilder();
		json.append("{\"digest\":\"").append(DIGEST).append("\",\"impls\":[");
		entry(json, "26.1-fabric", List.of("~26.1"), 0, 1, SLICE_A_SHA1);
		json.append(',');
		entry(json, "26.1.1-fabric", List.of("~26.1.1"), 1, 8191, SLICE_B_SHA1);
		return json.append("]}").toString();
	}

	private static String splitManifestJson() {
		StringBuilder json = new StringBuilder();
		json.append("{\"digest\":\"").append(DIGEST).append("\",\"impls\":[");
		entry(json, "26.1-fabric", List.of("26.1"), 0, 1, SLICE_A_SHA1);
		json.append(',');
		entry(json, "26.1.1-fabric", List.of("~26.1.1"), 1, 8191, SLICE_B_SHA1);
		return json.append("]}").toString();
	}

	private static void entry(StringBuilder json, String id, List<String> covers, long offset, long length, String sha1) {
		json.append("{\"id\":\"").append(id).append("\",\"covers\":[");
		for (int index = 0; index < covers.size(); index++) {
			if (index > 0) json.append(',');
			json.append('"').append(covers.get(index)).append('"');
		}
		json.append("],\"offset\":").append(offset).append(",\"length\":").append(length).append(",\"sha1\":\"").append(sha1).append("\"}");
	}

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

	// --- the generated bundle ---

	@Test
	void sameInputProducesIdenticalBytes() throws IOException {
		Path first = temporaryDirectory.resolve("first.jar");
		Path second = temporaryDirectory.resolve("second.jar");
		try (OutputStream out = Files.newOutputStream(first)) {
			GeneratedBundle.generate(List.of(new GeneratedBundle.Item("b.jar", source(2)), new GeneratedBundle.Item("a.jar", source(1))), out);
		}
		try (OutputStream out = Files.newOutputStream(second)) {
			GeneratedBundle.generate(List.of(new GeneratedBundle.Item("a.jar", source(1)), new GeneratedBundle.Item("b.jar", source(2))), out);
		}
		assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
	}

	@Test
	void collidingEntryNamesThrow() {
		assertThrows(IllegalArgumentException.class, () -> GeneratedBundle.generate(List.of(new GeneratedBundle.Item("same.jar", source(1)),
				new GeneratedBundle.Item("same.jar", source(2))), OutputStream.nullOutputStream()));
	}

	@Test
	void bundleCarriesTheManifestAndSortedStoredNestedEntries() throws IOException {
		Path bundle = temporaryDirectory.resolve("bundle.jar");
		try (OutputStream out = Files.newOutputStream(bundle)) {
			GeneratedBundle.generate(List.of(new GeneratedBundle.Item("lib-1.0.0.jar", source(1, 2, 3))), out);
		}
		try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(bundle))) {
			ZipEntry nested = zip.getNextEntry();
			assertEquals("META-INF/jars/lib-1.0.0.jar", nested.getName());
			assertEquals(ZipEntry.STORED, nested.getMethod());
			assertArrayEquals(new byte[]{1, 2, 3}, zip.readAllBytes());
			ZipEntry manifest = zip.getNextEntry();
			assertEquals("fabric.mod.json", manifest.getName());
			JsonObject json = ConfigTools.COMPACT.fromJson(new String(zip.readAllBytes(), StandardCharsets.UTF_8), JsonObject.class);
			assertEquals(1, json.get("schemaVersion").getAsInt());
			assertEquals("automodpack_generated", json.get("id").getAsString());
			assertEquals("1.0.0", json.get("version").getAsString());
			assertEquals("AutoModpack generated dependencies", json.get("name").getAsString());
			assertEquals("*", json.get("environment").getAsString());
			JsonArray jars = json.getAsJsonArray("jars");
			assertEquals(1, jars.size());
			assertEquals("META-INF/jars/lib-1.0.0.jar", jars.get(0).getAsJsonObject().get("file").getAsString());
			assertNull(zip.getNextEntry());
		}
	}

	@Test
	void manifestEscapesPackControlledEntryNames() throws IOException {
		Path bundle = temporaryDirectory.resolve("escaped.jar");
		try (OutputStream out = Files.newOutputStream(bundle)) {
			GeneratedBundle.generate(List.of(new GeneratedBundle.Item("we\"ird\\jar.jar", source(1))), out);
		}
		try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(bundle))) {
			assertNotNull(zip.getNextEntry());
			assertEquals("fabric.mod.json", zip.getNextEntry().getName());
			JsonObject json = ConfigTools.COMPACT.fromJson(new String(zip.readAllBytes(), StandardCharsets.UTF_8), JsonObject.class);
			assertEquals("META-INF/jars/we\"ird\\jar.jar", json.getAsJsonArray("jars").get(0).getAsJsonObject().get("file").getAsString());
		}
	}

	private static GeneratedBundle.Source source(int... bytes) {
		byte[] data = new byte[bytes.length];
		for (int index = 0; index < bytes.length; index++) data[index] = (byte) bytes[index];
		return () -> new ByteArrayInputStream(data);
	}

	// --- shared jar/zip plumbing ---

	private static FileInspection.Mod inspect(Path jar) throws IOException {
		return inspection(jar).metadata();
	}

	private Path cacheDirectory() throws IOException {
		return Files.createDirectories(temporaryDirectory.resolve("file-cache-" + (caches++)));
	}

	private static FileInspection.Inspection inspection(Path jar) throws IOException {
		Path cacheDirectory = Files.createTempDirectory("file-cache-");
		try (FileCache cache = FileCache.open(cacheDirectory)) {
			return FileInspection.inspect(jar, cache);
		} finally {
			FileTrees.delete(cacheDirectory);
		}
	}

	private Path write(String name, byte[] content) throws IOException {
		return Files.write(temporaryDirectory.resolve(name), content);
	}

	private static byte[] bytes(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] manifestWithFmlModType(String type) throws IOException {
		Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("FMLModType", type);
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		manifest.write(bytes);
		return bytes.toByteArray();
	}

	private static String toml(String displayTestLine) {
		return "modLoader = \"javafml\"\n[[mods]]\nmodId = \"tomlmod\"\nversion = \"1.0.0\"\n" + displayTestLine;
	}

	private static FileInspection.Mod onlyNested(FileInspection.Mod mod) {
		assertEquals(1, mod.nestedMods().size());
		return mod.nestedMods().iterator().next();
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
