package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.VersionRules;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** Host command wording and side effects: generation, host start refusal, pins and bootstrap round trips, and group import. */
class HostCommandsTest extends HostHarness {
	@Test
	void generatePublishesFromTheGameDirectory() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);

		assertEquals(1, commands().generate(null, HostCommands.Notice.ONLINE));

		assertTrue(sink.contains("Generating modpack..."), sink.text());
		assertTrue(sink.contains("PUBLISHED"), sink.text());
		assertTrue(sink.contains("Diff: +1"), sink.text());
		assertTrue(executor.currentDocument().isPresent());
	}

	@Test
	void groupsThatDoNotStartTheGameArePublishedWithAWarning() throws Exception {
		installGeneratedRole();
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.FABRIC, "fabric", "1.21.1", "0.16.9", "test",
				TestEnvironment.outerJar());
		VersionRules previousRules = LoaderServices.versionRulesOrNull();
		LoaderServices.installVersionRules((modId, version, range) -> true);
		try {
			ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
			main.selection = GroupSelectionMode.REQUIRED;
			ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
			config.validateSecrets = false;
			config.modpack.groups = new TreeMap<>(
					Map.of("main", main, "extras", new ServerConfigJsons.GroupDeclaration()));
			ServerConfigStore.install(config);
			writeFabricMod("main", "broken", "missing_lib");
			writeFabricMod("extras", "optional", "other_lib");

			assertEquals(1, commands().preview(null));
			assertTrue(sink.contains("missing_lib"), sink.text());
			assertTrue(sink.contains("other_lib"), sink.text());

			for (String outcome : List.of("PUBLISHED", "NO_CHANGES")) {
				sink.clear();
				assertEquals(1, commands().generate(null, HostCommands.Notice.QUIET));
				assertTrue(sink.contains(outcome), sink.text());
				assertTrue(sink.contains("missing_lib"), sink.text());
				assertFalse(sink.contains("other_lib"), sink.text());
				assertTrue(sink.contains("problems with their mods: 1"), sink.text());
			}
		} finally {
			LoaderServices.installVersionRules(previousRules);
		}
	}

	private void writeFabricMod(String group, String id, String needs) throws IOException {
		Path jar = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(group + "/mods/" + id + ".jar");
		Files.createDirectories(jar.getParent());
		try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
			zip.putNextEntry(new ZipEntry("fabric.mod.json"));
			String metadata = "{\"id\": \"" + id + "\", \"version\": \"1.0.0\", \"depends\": {\"" + needs
					+ "\": \"*\"}}";
			zip.write(metadata.getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
	}

	@Test
	void exportPacksWritesThePublishedDefaultGroupsAndNamesWhatItLeftOut() throws Exception {
		installGeneratedRole();
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.FABRIC, "fabric", "1.21.1", "0.16.9", "test",
				TestEnvironment.outerJar());
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = GroupSelectionMode.REQUIRED;
		main.merge = Set.of("/config/partial.toml");
		ServerConfigJsons.GroupDeclaration extras = new ServerConfigJsons.GroupDeclaration();
		ServerConfigJsons.GroupDeclaration windows = new ServerConfigJsons.GroupDeclaration();
		windows.selection = GroupSelectionMode.REQUIRED;
		windows.compatiblePlatforms = Set.of("windows");
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.validateSecrets = false;
		config.modpack.groups = new TreeMap<>(Map.of("main", main, "extras", extras, "windows", windows));
		ServerConfigStore.install(config);
		for (String path : List.of(
				"main/config/plain.txt", "main/config/partial.toml", "extras/config/extra.txt",
				"windows/config/windows.txt")) {
			Path file = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(path);
			Files.createDirectories(file.getParent());
			Files.writeString(file, "a = 1", StandardCharsets.UTF_8);
		}

		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR);
		commands().exportPacks(false);
		assertTrue(sink.contains("No modpack generation is published"), sink.text());
		assertTrue(Files.notExists(exports));

		commands().generate(null, HostCommands.Notice.QUIET);
		String fileName = executor.currentDocument().orElseThrow().manifest().modpackId();
		sink.clear();
		assertEquals(1, commands().exportPacks(false));

		assertTrue(sink.contains("only AutoModpack can apply: config/partial.toml"), sink.text());
		assertTrue(sink.contains("by default: extras, windows"), sink.text());
		for (Map.Entry<String, String> index : Map.of(".mrpack", "modrinth.index.json", ".zip", "manifest.json")
				.entrySet()) {
			assertTrue(sink.contains(fileName + index.getKey()), sink.text());
			try (ZipFile zip = new ZipFile(exports.resolve(fileName + index.getKey()).toFile())) {
				assertEquals(
						Set.of(index.getValue(), "overrides/config/plain.txt"),
						zip.stream().map(ZipEntry::getName).collect(Collectors.toSet()));
			}
		}
	}

	@Test
	void onlinePlayersHearOfEachPublishAndForceRepeatsTheCurrentVersion() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		List<String> notices = new ArrayList<>();
		notifier = (token, force) -> notices.add((force ? "force " : "online ") + token);

		commands().generate(null, HostCommands.Notice.ONLINE);
		String token = executor.currentDocument().orElseThrow().contentToken();
		assertEquals(List.of("online " + token), notices);

		commands().generate(null, HostCommands.Notice.ONLINE);
		commands().generate(null, HostCommands.Notice.QUIET);
		assertEquals(List.of("online " + token), notices, "an unchanged pack is news to no one");

		commands().generate(null, HostCommands.Notice.FORCE);
		assertEquals(List.of("online " + token, "force " + token), notices);

		Files.writeString(content, "two", StandardCharsets.UTF_8);
		commands().generate(null, HostCommands.Notice.QUIET);
		assertEquals(2, notices.size(), "quiet publishes tell no one");
	}

	@Test
	void hostStartRefusesWithoutAHostRoleAfterSyncing() {
		AtomicInteger syncs = new AtomicInteger();
		roleSync = syncs::incrementAndGet;

		assertEquals(1, commands().hostStart());

		assertEquals(1, syncs.get());
		assertTrue(sink.contains("FAILED: The modpack host is not running"), sink.text());
		assertFalse(server.isRunning());
	}

	@Test
	void hostStartUsesTheRoleReReadDuringSync() {
		roleSync = () -> {
			try {
				installGeneratedRole();
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		};

		assertEquals(1, commands().hostStart());

		assertTrue(sink.contains("Modpack hosting started!"), sink.text());
		assertTrue(server.isRunning());
	}

	@Test
	void bootstrapPinAndInstallCarryTheServerFingerprintAndNoCertificate() throws Exception {
		installGeneratedRole();
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		PackOutcomes.PublishResult publish = executor.publish(null);
		assertInstanceOf(PackOutcomes.Published.class, publish);
		Path export = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE);

		assertEquals(1, commands().bootstrapPin("play.example.com:25565", null));
		assertTrue(sink.contains("Bootstrap file exported"), sink.text());
		ConnectionJsons.KnownHostsBootstrapFields pin = ConfigTools
				.read(export, ConnectionJsons.KnownHostsBootstrapFields.class)
				.orElseThrow();
		assertEquals("play.example.com:25565", pin.origin);
		assertNull(pin.fingerprint);
		assertEquals(server.signingFingerprint(), pin.signingFingerprint);
		assertNull(pin.endpoint);

		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(
				sink.contains("These files include a download secret. Send them only to players you trust."),
				sink.text());
		ConnectionJsons.KnownHostsBootstrapFields install = ConfigTools
				.read(export, ConnectionJsons.KnownHostsBootstrapFields.class)
				.orElseThrow();
		assertEquals("play.example.com:25565", install.origin);
		assertNull(install.fingerprint);
		assertEquals("play.example.com:25565", install.endpoint);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, install.connectionMode);
		assertEquals(SECRET, install.secret);
		assertEquals(server.signingFingerprint(), install.signingFingerprint);

		// A front's certificate vouches for the front alone, so only the download secret depends on it.
		ServerConfigStore.current().disableInternalTLS = true;
		ServerConfigStore.current().validateSecrets = true;
		sink.clear();
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", null));
		assertTrue(sink.contains("If its certificate does not cover play.example.com,"), sink.text());
		install = ConfigTools.read(export, ConnectionJsons.KnownHostsBootstrapFields.class).orElseThrow();
		assertNull(install.fingerprint);
		assertEquals(server.signingFingerprint(), install.signingFingerprint);
	}

	@Test
	void bootstrapWritesPacksThatHoldOnlyAutoModpackAndTheFileForEveryLauncher() throws Exception {
		installGeneratedRole();
		TestEnvironment.swap(
				EnvironmentType.SERVER, ModPlatform.NEOFORGE, "neoforge", "1.21.1", "21.1.77", "5.0.0",
				TestEnvironment.outerJar());
		Path exports = gameDirectory.resolve(StoragePaths.EXPORTS_DIR);
		Path bootstrap = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE);

		assertEquals(1, commands().bootstrapPin("play.example.com:25565", null));
		assertStarterPacks(exports.resolve("play.example.com-pin"), bootstrap);

		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, "one", StandardCharsets.UTF_8);
		assertInstanceOf(PackOutcomes.Published.class, executor.publish(null));
		assertEquals(1, commands().bootstrapInstall("play.example.com:25565", "My Server"));
		assertTrue(Files.readString(bootstrap).contains(SECRET));
		assertStarterPacks(exports.resolve("My Server-install"), bootstrap);
		assertTrue(sink.contains("My Server-install.zip"), sink.text());
		assertTrue(sink.contains("not found on Modrinth, so the .mrpack holds it"), sink.text());
		assertTrue(sink.contains("not found on CurseForge, so the .zip holds it"), sink.text());

		JsonObject manifest = json(exports.resolve("My Server-install.zip"), "manifest.json");
		assertEquals("minecraftModpack", manifest.get("manifestType").getAsString());
		assertEquals(1, manifest.get("manifestVersion").getAsInt());
		assertEquals("My Server", manifest.get("name").getAsString());
		assertEquals("overrides", manifest.get("overrides").getAsString());
		assertEquals("", manifest.get("version").getAsString());
		JsonObject minecraft = manifest.getAsJsonObject("minecraft");
		assertEquals("1.21.1", minecraft.get("version").getAsString());
		JsonObject loader = minecraft.getAsJsonArray("modLoaders").get(0).getAsJsonObject();
		assertEquals("neoforge-21.1.77", loader.get("id").getAsString());
		assertTrue(loader.get("primary").getAsBoolean());
		JsonObject index = json(exports.resolve("My Server-install.mrpack"), "modrinth.index.json");
		assertEquals("", index.get("versionId").getAsString());
		assertEquals("21.1.77", index.getAsJsonObject("dependencies").get("neoforge").getAsString());
	}

	private static void assertStarterPacks(Path pack, Path bootstrap) throws IOException {
		for (String index : List.of("modrinth.index.json", "manifest.json")) {
			boolean mrpack = index.startsWith("modrinth");
			Path archive = pack.resolveSibling(pack.getFileName() + (mrpack ? ".mrpack" : ".zip"));
			try (ZipFile zip = new ZipFile(archive.toFile())) {
				assertEquals(
						Set.of(
								index, "overrides/mods/automodpack-5.0.0.jar",
								"overrides/automodpack/automodpack-bootstrap.json"),
						zip.stream().map(ZipEntry::getName).collect(Collectors.toSet()));
				JsonObject expected = ConfigTools.GSON.fromJson(Files.readString(bootstrap), JsonObject.class);
				assertEquals(expected, json(archive, "overrides/automodpack/automodpack-bootstrap.json"));
				assertArrayEquals(
						Files.readAllBytes(TestEnvironment.outerJar()),
						zip.getInputStream(zip.getEntry("overrides/mods/automodpack-5.0.0.jar")).readAllBytes());
			}
		}
	}

	private static JsonObject json(Path archive, String entry) throws IOException {
		try (ZipFile zip = new ZipFile(archive.toFile())) {
			return ConfigTools.GSON.fromJson(
					new String(zip.getInputStream(zip.getEntry(entry)).readAllBytes(), StandardCharsets.UTF_8),
					JsonObject.class);
		}
	}

	@Test
	void fingerprintInviteAndDnsNameTheServerFingerprint() throws Exception {
		String signing = server.signingFingerprint();

		assertEquals(1, commands().fingerprint());
		assertEquals(1, commands().invite("Play.Example.com"));
		assertEquals(1, commands().fingerprintDns("play.example.com"));

		assertTrue(sink.contains("Server fingerprint - " + signing), sink.text());
		assertTrue(
				sink.contains(
						"Share a pinned address so players verify without a prompt: /automodpack invite <address>"),
				sink.text());
		assertTrue(sink.contains("play.example.com:25565#amp2=" + signing), sink.text());
		assertTrue(
				sink.contains(
						"Pin bootstrap file (no secret, safe to share): /automodpack host bootstrap pin play.example.com:25565"),
				sink.text());
		assertTrue(
				sink.contains(
						"Install bootstrap file (holds a secret, trusted players only): /automodpack host bootstrap install play.example.com:25565"),
				sink.text());
		assertTrue(sink.contains("_automodpack.play.example.com. IN TXT \"v=amp2;fp=" + signing + "\""), sink.text());
	}

	@Test
	void aboutListsFingerprintAndBootstrapUsage() {
		assertEquals(1, commands().about());

		assertTrue(sink.contains("/automodpack host fingerprint [dns <hostname>]"), sink.text());
		assertTrue(sink.contains("/automodpack host bootstrap pin|install <address> [name <name>]"), sink.text());
	}

	@Test
	void groupsImportDeclaresFoldersUnderTheGameDirectory() throws Exception {
		Path groups = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR);
		Files.createDirectories(groups.resolve("shaders"));
		Files.writeString(groups.resolve("shaders/pack.txt"), "s", StandardCharsets.UTF_8);

		assertEquals(1, commands().groupsImport(null));

		assertTrue(sink.contains("Imported group(s) into server.toml: shaders"), sink.text());
		assertTrue(sink.contains("Run /automodpack generate to publish the updated group list."), sink.text());
		ServerConfigJsons.ServerConfigFieldsV3 reloaded = TomlConfigs.read(
				gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE), ServerConfigJsons.ServerConfigFieldsV3.class)
				.orElseThrow();
		assertTrue(reloaded.modpack.groups.containsKey("shaders"));
		assertTrue(ServerConfigStore.current().modpack.groups.containsKey("shaders"));
	}

	@Test
	void bootstrapInstallInheritsHttpPathsUnlessEndpointIsExplicit() throws Exception {
		installGeneratedRole();
		Path groups = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR);
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/a.txt"), "hello", StandardCharsets.UTF_8);
		ServerConfigJsons.ServerConfigFieldsV3 config = ServerConfigStore.current();
		config.connectionMode = ModpackConnectionMode.HTTP;
		config.advertisedEndpointHost = "cdn.example.org";
		config.advertisedEndpointPort = 443;
		config.advertisedEndpointPath = "/my-pack";
		config.advertisedDocumentsPath = "/v/1.4.0-12";
		assertEquals(1, commands().generate(null, HostCommands.Notice.QUIET));

		Path exported = gameDirectory.resolve(StoragePaths.BOOTSTRAP_EXPORT_FILE);
		assertEquals(1, commands().bootstrapInstall("play.example.org", null));
		ConnectionJsons.KnownHostsBootstrapFields inherited = ConfigTools.parse(
				Files.readString(exported, StandardCharsets.UTF_8), ConnectionJsons.KnownHostsBootstrapFields.class);
		assertEquals("cdn.example.org:443", inherited.endpoint);
		assertEquals("/my-pack", inherited.path);
		assertEquals("/v/1.4.0-12", inherited.documentsPath);

		assertEquals(1, commands().bootstrapInstall("play.example.org", "other.example.org:8443", "HTTP", null));
		ConnectionJsons.KnownHostsBootstrapFields overridden = ConfigTools.parse(
				Files.readString(exported, StandardCharsets.UTF_8), ConnectionJsons.KnownHostsBootstrapFields.class);
		assertEquals("other.example.org:8443", overridden.endpoint);
		assertNull(overridden.path);
		assertNull(overridden.documentsPath);
		assertTrue(sink.contains("endpoint paths from server.toml are not copied"), sink.text());
	}
}
