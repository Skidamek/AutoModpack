package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

/** Legacy JSON, conf, and pre-TOML server and client migrations plus the legacy conf parser. */

class LegacyConfigMigrationTest {

	@TempDir
	Path dir;

	@Test
	void refusesAV4JsonThatIsNotUtf8InsteadOfMigratingReplacedCharacters() throws Exception {
		Path json = dir.resolve("automodpack-server.json");
		Files.write(json, "{\"modpackName\": \"Pi\u00f1ata\"}".getBytes(StandardCharsets.ISO_8859_1));
		assertThrows(ConfigTools.ConfigException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));
		assertTrue(Files.isRegularFile(json));
		assertFalse(Files.exists(server()));
	}

	@Test
	void migratesV4ServerJsonOnReadAndStopsUsingTheBackup() throws Exception {
		Path toml = server();
		Path json = dir.resolve("automodpack-server.json");
		Files.writeString(json, """
				{
				  "DO_NOT_CHANGE_IT": 2,
				  "modpackName": "My Pack",
				  "syncedFiles": ["/mods/*.jar", "/kubejs/**", "!/kubejs/server_scripts/**"],
				  "allowEditsInFiles": ["/options.txt", "/config/**"],
				  "requireAutoModpackOnClient": true,
				  "addressToSend": "play.example.com",
				  "portToSend": 25565,
				  "requireMagicPackets": false,
				  "bindPort": -1,
				  "nagUnModdedClients": true,
				  "nagMessage": "install me"
				}
				""", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("My Pack", config.modpack.name);
		assertEquals("", config.modpack.groups.get("main").name);
		assertEquals("", config.modpack.groups.get("main").description);
		assertEquals(
				Set.of("mods/*.jar", "kubejs/**", "!kubejs/server_scripts/**"),
				config.modpack.groups.get("main").fromServer);
		assertEquals(Set.of("options.txt", "config/**"), config.modpack.editable);
		assertTrue(config.requireAutoModpack);
		assertEquals("play.example.com", config.advertisedEndpointHost);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, config.connectionMode);
		assertTrue(config.modpack.exclude.contains("**/.*"));
		assertFalse(config.modpack.exclude.contains("kubejs/server_scripts/**"));
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.autoExcludeServerSideMods);
		assertTrue(Files.isRegularFile(toml));
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-server.json.backup")));
		assertFalse(Files.exists(json));
		assertTrue(Files.readString(toml, StandardCharsets.UTF_8).contains("!kubejs/server_scripts/**"));
		Files.writeString(json, "{\"modpackName\":\"ignored\"}", StandardCharsets.UTF_8);
		assertEquals("My Pack", TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow().modpack.name);
	}

	@Test
	void aWrongTypedLegacyFieldFailsAsAConfigError() {
		JsonObject json = JsonParser.parseString("{\"requireAutoModpackOnClient\": \"yes\"}").getAsJsonObject();
		assertThrows(ConfigTools.ConfigParseException.class, () -> HumanConfigMigration.mapServer(json));
	}

	@Test
	void migratesV5RcServerConfToTomlAndBacksUpConf() throws Exception {
		Path toml = server();
		Path conf = dir.resolve("server.conf");
		Files.writeString(conf, """
				# v5-rc server config
				modpack-host: true
				bind-port: 25570
				advertised-endpoint-host: "play.example.org"
				connection-mode: http
				validate-secrets: false
				auto-exclude-server-side-mods: false
				accepted-loaders: [fabric, neoforge]
				modpack {
				  name: "RC Pack"
				  General {
				    main {
				      required: true
				      default-selected: true
				      from-server: [mods/*.jar, kubejs/**]
				    }
				    extras {
				      selection: recommended
				      auto-exclude-server-side-mods: PLATFORMS
				      from-server: [shaderpacks/**]
				    }
				  }
				}
				""", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC Pack", config.modpack.name);
		assertEquals(25570, config.bindPort);
		assertEquals("play.example.org", config.advertisedEndpointHost);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertFalse(config.validateSecrets);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.DISABLED, config.modpack.autoExcludeServerSideMods);
		assertEquals(Set.of("mods/*.jar", "kubejs/**"), config.modpack.groups.get("main").fromServer);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("extras").selection);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.groups.get("extras").autoExcludeServerSideMods);
		assertTrue(config.modpack.categories.isEmpty(), "lone legacy General category flattens into top-level groups");
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));
		assertFalse(
				Files.readString(toml, StandardCharsets.UTF_8).contains("accepted-loaders"),
				"the removed config key must not survive migration");
		ServerConfigFieldsV3 reread = TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC Pack", reread.modpack.name);
		assertEquals(25570, reread.bindPort);
		assertEquals(ModpackConnectionMode.HTTP, reread.connectionMode);
		assertEquals(ServerSideModExclusion.DISABLED, reread.modpack.autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.PLATFORMS, reread.modpack.groups.get("extras").autoExcludeServerSideMods);
	}

	@Test
	void legacyCategoriesSlugifyUnlessAllRequiredAndConflictsBecomeGroups() {
		ServerConfigFieldsV3 migrated = HumanConfigMigration.mapServer(JsonParser.parseString("""
				{
				  "modpack": {
				    "Core Mods": { "main": { "selection": "REQUIRED" } },
				    "Visual Extras!": { "shaders": { "selection": "OPTIONAL", "breaks-with": ["old"] } }
				  }
				}
				""").getAsJsonObject());
		assertEquals(
				"", migrated.modpack.groups.get("main").category,
				"all-REQUIRED legacy category flattens to uncategorized");
		assertFalse(migrated.modpack.categories.containsKey("core-mods"));
		assertEquals("visual-extras", migrated.modpack.groups.get("shaders").category);
		assertEquals("Visual Extras!", migrated.modpack.categories.get("visual-extras").name);
		assertEquals(Set.of("old"), migrated.modpack.groups.get("shaders").conflicts);
	}

	@Test
	void migratesV5Rc7CategoriesAndConflictsIntoTheToml() throws Exception {
		Path toml = server();
		Path conf = dir.resolve("server.conf");
		Files.writeString(
				conf,
				"""
						# v5-rc.7 server config
						modpack {
						  name: "RC7 Pack"
						  "Core Mods" {
						    main { required: true, default-selected: true, from-server: [mods/*.jar] }
						  }
						  "Visuals" {
						    shaders { required: false, default-selected: true, breaks-with: [vanilla-shaders], from-server: [shaderpacks/**] }
						    vanilla-shaders { required: false, default-selected: false }
						  }
						}
						""",
				StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC7 Pack", config.modpack.name);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals("", config.modpack.groups.get("main").category);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("shaders").selection);
		assertEquals("visuals", config.modpack.groups.get("shaders").category);
		assertEquals(Set.of("vanilla-shaders"), config.modpack.groups.get("shaders").conflicts);
		assertEquals(GroupSelectionMode.OPTIONAL, config.modpack.groups.get("vanilla-shaders").selection);
		assertTrue(config.modpack.categories.containsKey("visuals"));
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));
		assertTrue(Files.readString(toml, StandardCharsets.UTF_8).contains("conflicts = "));
		assertEquals(
				Set.of("vanilla-shaders"),
				TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow().modpack.groups
						.get("shaders").conflicts);
	}

	@Test
	void migratesV5RcClientConfToToml() throws Exception {
		Path toml = dir.resolve("client.toml");
		Path conf = dir.resolve("client.conf");
		Files.writeString(conf, """
				# v5-rc client config
				update-selected-modpack-on-launch: false
				self-updater: true
				sync-versions: false
				play-music: false
				pinned-mod-ids: [sodium, iris]
				""", StandardCharsets.UTF_8);
		ClientConfigJsons.ClientConfigFieldsV3 config = TomlConfigs
				.read(toml, ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseThrow();
		assertFalse(config.updateSelectedModpackOnLaunch);
		assertTrue(config.selfUpdater);
		assertFalse(config.syncVersions);
		assertFalse(config.playMusic);
		assertEquals(List.of("sodium", "iris"), config.pinnedModIds);
		assertTrue(Files.isRegularFile(toml));
		assertTrue(Files.isRegularFile(dir.resolve("client.conf.backup")));
		assertFalse(Files.exists(conf));
	}

	@Test
	void v4ClientJsonCopiesSettingsAndDoesNotInventAFollowId() throws Exception {
		Path toml = dir.resolve("client.toml");
		Files.writeString(dir.resolve("automodpack-client.json"), """
				{
				  "DO_NOT_CHANGE_IT": 2,
				  "selectedModpack": "My Pack",
				  "installedModpacks": {"My Pack": {}},
				  "allowRemoteNonModpackDeletions": true,
				  "updateSelectedModpackOnLaunch": false,
				  "selfUpdater": true,
				  "syncAutoModpackVersion": false,
				  "syncLoaderVersion": false,
				  "playMusic": false
				}
				""", StandardCharsets.UTF_8);
		ClientConfigJsons.ClientConfigFieldsV3 config = TomlConfigs
				.read(toml, ClientConfigJsons.ClientConfigFieldsV3.class)
				.orElseThrow();
		assertFalse(config.updateSelectedModpackOnLaunch);
		assertTrue(config.selfUpdater);
		assertFalse(config.syncAutoModpackVersion);
		assertFalse(config.syncVersions);
		assertFalse(config.playMusic);
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-client.json.backup")));
		assertFalse(Files.exists(dir.resolve("client").resolve("selected.json")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("legacySelections")
	void legacyGroupBooleansAndSelectionValuesMapOntoTheEnum(String members, GroupSelectionMode expected) {
		assertEquals(expected, selectionOf(mappedGroup(members)));
	}

	static Stream<Arguments> legacySelections() {
		return Stream.of(
				Arguments.of("\"required\": true, \"default-selected\": true", GroupSelectionMode.REQUIRED),
				Arguments.of("\"required\": true, \"default-selected\": false", GroupSelectionMode.REQUIRED),
				Arguments.of("\"required\": true", GroupSelectionMode.REQUIRED),
				Arguments.of("\"defaultSelected\": true", GroupSelectionMode.RECOMMENDED),
				Arguments.of("\"required\": false, \"default-selected\": false", GroupSelectionMode.OPTIONAL),
				Arguments.of("\"displayName\": \"Extra\"", GroupSelectionMode.OPTIONAL),
				Arguments.of("\"selection\": \"recommended\"", GroupSelectionMode.RECOMMENDED),
				Arguments.of(
						"\"selection\": \"OPTIONAL\", \"required\": true, \"default-selected\": true",
						GroupSelectionMode.OPTIONAL));
	}

	@Test
	void invalidLegacySelectionShapesFailLoudly() {
		for (String members : List.of(
				"\"selection\": \"recommnded\"", "\"selection\": null", "\"selection\": {}", "\"required\": \"yes\"")) {
			assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup(members)), members);
		}
	}

	@Test
	void packLevelServerSideExclusionMapsOntoTheDefaultAndPreservesGroupOverride() {
		ServerConfigFieldsV3 disabled = HumanConfigMigration.mapServer(
				JsonParser.parseString(
						"{\"autoExcludeServerSideMods\": false, \"modpack\": {\"General\": {\"main\": {}, \"kept\": {\"auto-exclude-server-side-mods\": \"PLATFORMS\"}}}}")
						.getAsJsonObject());
		assertEquals(ServerSideModExclusion.DISABLED, disabled.modpack.autoExcludeServerSideMods);
		assertNull(disabled.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.PLATFORMS, disabled.modpack.groups.get("kept").autoExcludeServerSideMods);
		ServerConfigFieldsV3 metadata = HumanConfigMigration.mapServer(
				JsonParser
						.parseString(
								"{\"auto-exclude-server-side-mods\": true, \"modpack\": {\"General\": {\"main\": {}}}}")
						.getAsJsonObject());
		assertEquals(ServerSideModExclusion.METADATA, metadata.modpack.autoExcludeServerSideMods);
		assertNull(metadata.modpack.groups.get("main").autoExcludeServerSideMods);
	}

	@Test
	void requireMagicPacketsFalseWithDedicatedBindPortIsHttp() throws Exception {
		Files.writeString(
				dir.resolve("automodpack-server.json"),
				"{\"modpackName\":\"Http Pack\",\"syncedFiles\":[\"/mods/*.jar\"],\"requireMagicPackets\":false,\"bindPort\":25590}",
				StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs
				.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertEquals(25590, config.bindPort);
	}

	@Test
	void parsesBareUrlsGlobsTripleQuotesBomAndColonlessObjects() {
		String conf = "\uFEFF# header comment\r\n" + "nag-clickable-link: https://modrinth.com/project/automodpack\r\n"
				+ "note: \"\"\"multi\nline \"quoted\"\"\"\"\"\" # trailing\r\n" + "modpack {\r\n"
				+ "  name: \"My Pack\"\r\n" + "  General {\r\n" + "    main {\r\n"
				+ "      from-server: [mods/*.jar, !kubejs/server_scripts/**, \"**/*.{tmp,disabled,bak}\"]\r\n"
				+ "      bind-port: -1\r\n" + "      enabled: true\r\n" + "    }\r\n" + "  }\r\n" + "}\r\n";
		JsonObject root = LegacyConfParser.parse(conf.getBytes(StandardCharsets.UTF_8), "server.conf");
		assertEquals("https://modrinth.com/project/automodpack", root.get("nag-clickable-link").getAsString());
		assertEquals("multi\nline \"quoted\"\"\"", root.get("note").getAsString());
		JsonObject main = root.getAsJsonObject("modpack").getAsJsonObject("General").getAsJsonObject("main");
		assertEquals("mods/*.jar", main.getAsJsonArray("from-server").get(0).getAsString());
		assertEquals("!kubejs/server_scripts/**", main.getAsJsonArray("from-server").get(1).getAsString());
		assertEquals("**/*.{tmp,disabled,bak}", main.getAsJsonArray("from-server").get(2).getAsString());
		assertEquals(-1, main.get("bind-port").getAsInt());
		assertTrue(main.get("enabled").getAsBoolean());
	}

	@Test
	void rejectsDuplicateKeysAndAdjacentEntries() {
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> LegacyConfParser.parse("a: 1\na: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> LegacyConfParser.parse("a: 1 b: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
	}

	private Path server() {
		return dir.resolve("server.toml");
	}

	private static ServerConfigFieldsV3 mappedGroup(String members) {
		return HumanConfigMigration.mapServer(
				JsonParser.parseString("{\"modpack\": {\"General\": {\"main\": {" + members + "}}}}")
						.getAsJsonObject());
	}

	private static GroupSelectionMode selectionOf(ServerConfigFieldsV3 config) {
		return config.modpack.groups.get("main").selection;
	}
}
