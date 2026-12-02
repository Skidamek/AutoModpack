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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;

class HumanConfigMigrationTest {

	@TempDir
	Path dir;

	@Test
	void migratesV4ServerJsonOnReadAndStopsUsingTheBackup() throws Exception {
		Path toml = dir.resolve("server.toml");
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

		ServerConfigJsons.ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("My Pack", config.modpack.name);
		assertEquals("", config.modpack.groups.get("main").name, "the migrated core group carries the same defaults as a fresh server.toml");
		assertEquals("", config.modpack.groups.get("main").description);
		assertEquals(Set.of("mods/*.jar", "kubejs/**", "!kubejs/server_scripts/**"), config.modpack.groups.get("main").fromServer);
		assertTrue(config.modpack.groups.get("main").fromServer.contains("!kubejs/server_scripts/**"));
		assertEquals(Set.of("options.txt", "config/**"), config.modpack.editable);
		assertTrue(config.requireModpack);
		assertEquals("play.example.com", config.advertisedEndpointHost);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, config.connectionMode);
		assertTrue(config.modpack.exclude.contains("**/.*"));
		assertFalse(config.modpack.exclude.contains("kubejs/server_scripts/**"));
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection, "the migrated core group must stay required");
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.autoExcludeServerSideMods);
		assertTrue(Files.isRegularFile(toml));
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-server.json.backup")));
		assertFalse(Files.exists(json));

		String text = Files.readString(toml, StandardCharsets.UTF_8);
		assertTrue(text.contains("from-server ="), text);
		assertTrue(text.contains("!kubejs/server_scripts/**"), text);

		Files.writeString(json, "{\"modpackName\":\"ignored\"}", StandardCharsets.UTF_8);
		ServerConfigJsons.ServerConfigFieldsV3 second = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("My Pack", second.modpack.name);
	}

	@Test
	void migratesV5RcServerConfToTomlAndBacksUpConf() throws Exception {
		Path toml = dir.resolve("server.toml");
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

		ServerConfigJsons.ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC Pack", config.modpack.name);
		assertEquals(25570, config.bindPort);
		assertEquals("play.example.org", config.advertisedEndpointHost);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertFalse(config.validateSecrets);
		assertEquals(Set.of("fabric", "neoforge"), config.acceptedLoaders);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.DISABLED, config.modpack.autoExcludeServerSideMods);
		assertEquals(Set.of("mods/*.jar", "kubejs/**"), config.modpack.groups.get("main").fromServer);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("extras").selection);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.groups.get("extras").autoExcludeServerSideMods);
		assertTrue(config.modpack.categories.isEmpty(), "lone legacy General category flattens into top-level groups");
		assertTrue(Files.isRegularFile(toml));
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));

		// Re-reading the generated .toml yields the exact same values
		ServerConfigJsons.ServerConfigFieldsV3 reread = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC Pack", reread.modpack.name);
		assertEquals(25570, reread.bindPort);
		assertEquals(ModpackConnectionMode.HTTP, reread.connectionMode);
		assertEquals(ServerSideModExclusion.DISABLED, reread.modpack.autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.PLATFORMS, reread.modpack.groups.get("extras").autoExcludeServerSideMods);
	}

	@Test
	void legacyCustomCategorySlugifiesOrFlattensAllRequiredCategories() {
		ServerConfigJsons.ServerConfigFieldsV3 migrated = HumanConfigMigration.mapServer(JsonParser.parseString("""
				{
				  "modpack": {
				    "Core Mods": {
				      "main": { "selection": "REQUIRED" }
				    },
				    "Visual Extras!": {
				      "shaders": { "selection": "OPTIONAL", "breaks-with": ["old"] }
				    }
				  }
				}
				""").getAsJsonObject());
		assertEquals("", migrated.modpack.groups.get("main").category, "all-REQUIRED legacy category flattens to uncategorized");
		assertFalse(migrated.modpack.categories.containsKey("core-mods"));
		assertEquals("visual-extras", migrated.modpack.groups.get("shaders").category);
		assertEquals("Visual Extras!", migrated.modpack.categories.get("visual-extras").name);
		assertEquals(Set.of("old"), migrated.modpack.groups.get("shaders").conflicts, "legacy breaks-with survives as group conflicts");
	}

	@Test
	void migratesV5Rc7CategoriesAndConflictsIntoTheToml() throws Exception {
		Path toml = dir.resolve("server.toml");
		Path conf = dir.resolve("server.conf");
		Files.writeString(conf, """
				# v5-rc.7 server config
				modpack {
				  name: "RC7 Pack"
				  "Core Mods" {
				    main {
				      required: true
				      default-selected: true
				      from-server: [mods/*.jar]
				    }
				  }
				  "Visuals" {
				    shaders {
				      required: false
				      default-selected: true
				      breaks-with: [vanilla-shaders]
				      from-server: [shaderpacks/**]
				    }
				    vanilla-shaders {
				      required: false
				      default-selected: false
				    }
				  }
				}
				""", StandardCharsets.UTF_8);

		ServerConfigJsons.ServerConfigFieldsV3 config = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("RC7 Pack", config.modpack.name);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals("", config.modpack.groups.get("main").category, "the all-REQUIRED Core Mods category flattens");
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("shaders").selection);
		assertEquals("visuals", config.modpack.groups.get("shaders").category);
		assertEquals(Set.of("vanilla-shaders"), config.modpack.groups.get("shaders").conflicts);
		assertEquals(GroupSelectionMode.OPTIONAL, config.modpack.groups.get("vanilla-shaders").selection);
		assertTrue(config.modpack.categories.containsKey("visuals"));
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));

		ServerConfigJsons.ServerConfigFieldsV3 reread = TomlConfigs.read(toml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(Set.of("vanilla-shaders"), reread.modpack.groups.get("shaders").conflicts);
		assertEquals("visuals", reread.modpack.groups.get("shaders").category);
		assertTrue(Files.readString(toml, StandardCharsets.UTF_8).contains("conflicts = "), "the generated toml must carry the migrated conflicts");
	}

	@Test
	void migratesV5RcClientConfToTomlAndBacksUpConf() throws Exception {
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

		ClientConfigJsons.ClientConfigFieldsV3 config = TomlConfigs.read(toml, ClientConfigJsons.ClientConfigFieldsV3.class).orElseThrow();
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
	void requireMagicPacketsFalseWithDedicatedBindPortIsHttp() throws Exception {
		Path toml = dir.resolve("server.toml");
		Files.writeString(dir.resolve("automodpack-server.json"), """
				{
				  "modpackName": "Http Pack",
				  "syncedFiles": ["/mods/*.jar"],
				  "requireMagicPackets": false,
				  "bindPort": 25590
				}
				""", StandardCharsets.UTF_8);
		ServerConfigJsons.ServerConfigFieldsV3 config = TomlConfigs.readOrCreate(toml, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertEquals(25590, config.bindPort);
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
		ClientConfigJsons.ClientConfigFieldsV3 config = TomlConfigs.read(toml, ClientConfigJsons.ClientConfigFieldsV3.class).orElseThrow();
		assertFalse(config.updateSelectedModpackOnLaunch);
		assertTrue(config.selfUpdater);
		assertFalse(config.syncAutoModpackVersion);
		assertFalse(config.syncVersions);
		assertFalse(config.playMusic);
		assertTrue(Files.isRegularFile(toml));
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-client.json.backup")));
		assertFalse(Files.exists(dir.resolve("client").resolve("selected.json")));
	}

	@Test
	void legacyGroupBooleansMapOntoTheSelectionEnum() {
		assertEquals(GroupSelectionMode.REQUIRED, selectionOf(mappedGroup("\"required\": true, \"default-selected\": true")), "(true, true) is the required core group");
		assertEquals(GroupSelectionMode.REQUIRED, selectionOf(mappedGroup("\"required\": true, \"default-selected\": false")), "the one pair with no mode of its own collapses to required");
		assertEquals(GroupSelectionMode.REQUIRED, selectionOf(mappedGroup("\"required\": true")), "required alone still wins over a missing flag");
		assertEquals(GroupSelectionMode.RECOMMENDED, selectionOf(mappedGroup("\"defaultSelected\": true")));
		assertEquals(GroupSelectionMode.OPTIONAL, selectionOf(mappedGroup("\"required\": false, \"default-selected\": false")));
		assertEquals(GroupSelectionMode.OPTIONAL, selectionOf(mappedGroup("\"displayName\": \"Extra\"")), "a group without the pair starts unchecked");
	}

	@Test
	void selectionValuesParseInAnyCaseAndWinOverTheLegacyPair() {
		assertEquals(GroupSelectionMode.RECOMMENDED, selectionOf(mappedGroup("\"selection\": \"recommended\"")));
		assertEquals(GroupSelectionMode.OPTIONAL, selectionOf(mappedGroup("\"selection\": \"OPTIONAL\", \"required\": true, \"default-selected\": true")), "selection wins over the legacy pair");
	}

	@Test
	void unknownSelectionValueFailsLoudly() {
		assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup("\"selection\": \"recommnded\"")));
	}

	@Test
	void nonStringSelectionAndNonBooleanLegacyFlagsFailLoudly() {
		assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup("\"selection\": null")));
		assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup("\"selection\": {}")));
		assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup("\"required\": \"yes\"")), "\"yes\" must not silently read as false and drop a required group");
	}

	@Test
	void packLevelServerSideExclusionFalseSetsPackDefaultAndPreservesGroupOverride() {
		ServerConfigJsons.ServerConfigFieldsV3 config = HumanConfigMigration.mapServer(JsonParser.parseString("""
				{"autoExcludeServerSideMods": false, "modpack": {"General": {"main": {}, "kept": {"auto-exclude-server-side-mods": "PLATFORMS"}}}}
				""").getAsJsonObject());
		assertEquals(ServerSideModExclusion.DISABLED, config.modpack.autoExcludeServerSideMods);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.groups.get("kept").autoExcludeServerSideMods);
	}

	@Test
	void packLevelServerSideExclusionTrueLeavesPackAtMetadata() {
		ServerConfigJsons.ServerConfigFieldsV3 config = HumanConfigMigration
				.mapServer(JsonParser.parseString("{\"auto-exclude-server-side-mods\": true, \"modpack\": {\"General\": {\"main\": {}}}}").getAsJsonObject());
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.autoExcludeServerSideMods);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
	}

	@Test
	void parsesBareUrlsGlobsTripleQuotesBomAndColonlessObjects() {
		String conf = "\uFEFF# header comment\r\n"
				+ "nag-clickable-link: https://modrinth.com/project/automodpack\r\n"
				+ "note: \"\"\"multi\nline \"quoted\"\"\"\"\"\" # trailing\r\n"
				+ "modpack {\r\n"
				+ "  name: \"My Pack\"\r\n"
				+ "  General {\r\n"
				+ "    main {\r\n"
				+ "      from-server: [mods/*.jar, !kubejs/server_scripts/**, \"**/*.{tmp,disabled,bak}\"]\r\n"
				+ "      bind-port: -1\r\n"
				+ "      enabled: true\r\n"
				+ "    }\r\n"
				+ "  }\r\n"
				+ "}\r\n";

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
		assertThrows(ConfigTools.ConfigParseException.class,
				() -> LegacyConfParser.parse("a: 1\na: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
		assertThrows(ConfigTools.ConfigParseException.class,
				() -> LegacyConfParser.parse("a: 1 b: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 mappedGroup(String members) {
		return HumanConfigMigration.mapServer(JsonParser.parseString("{\"modpack\": {\"General\": {\"main\": {" + members + "}}}}").getAsJsonObject());
	}

	private static GroupSelectionMode selectionOf(ServerConfigJsons.ServerConfigFieldsV3 config) {
		return config.modpack.groups.get("main").selection;
	}
}
