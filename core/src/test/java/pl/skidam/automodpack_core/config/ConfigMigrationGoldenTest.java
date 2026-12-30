package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

/**
 * Pins every shipped legacy config shape to the exact canonical TOML it migrates into and to the normalized model that
 * read returns. These are characterization tests: the bytes and values are the contract a refactor must preserve.
 */
class ConfigMigrationGoldenTest {

	@TempDir
	Path dir;

	@Test
	void v4ServerJsonMigratesToPinnedTomlAndModel() throws Exception {
		Path json = dir.resolve("automodpack-server.json");
		Files.writeString(json, V4_SERVER_JSON, StandardCharsets.UTF_8);

		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();

		assertArrayEquals(V4_SERVER_TOML.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(server()));
		assertEquals("My Pack", config.modpack.name);
		assertEquals(Set.of("**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}"), config.modpack.exclude);
		assertEquals(Set.of("options.txt", "config/**"), config.modpack.editable);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.autoExcludeServerSideMods);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals(
				Set.of("mods/*.jar", "kubejs/**", "!kubejs/server_scripts/**"),
				config.modpack.groups.get("main").fromServer);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertEquals("0.0.0.0", config.bindAddress);
		assertEquals(25565, config.bindPort);
		assertEquals("play.example.com", config.advertisedEndpointHost);
		assertEquals(25565, config.advertisedEndpointPort);
		assertTrue(config.disableInternalTLS);
		assertTrue(config.acceptProxyProtocol);
		assertEquals(5, config.bandwidthLimit);
		assertFalse(config.validateSecrets);
		assertEquals(12, config.secretLifetime);
		assertFalse(config.nagUnModdedClients);
		assertEquals("install me", config.nagMessage);
		assertEquals("click me", config.nagClickableMessage);
		assertEquals("https://example.com", config.nagClickableLink);
		assertEquals("export", config.exportHttpDirectory);
		assertTrue(config.exportHttpIncludeAll);
		assertTrue(config.selfUpdater);
		assertFalse(config.advertiseVersionsToSync);
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-server.json.backup")));
		assertFalse(Files.exists(json));
	}

	@Test
	void v4ClientJsonMigratesToPinnedTomlAndModel() throws Exception {
		Path json = dir.resolve("automodpack-client.json");
		Files.writeString(json, V4_CLIENT_JSON, StandardCharsets.UTF_8);

		ClientConfigFieldsV3 config = TomlConfigs.read(dir.resolve("client.toml"), ClientConfigFieldsV3.class)
				.orElseThrow();

		assertArrayEquals(
				V4_CLIENT_TOML.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("client.toml")));
		assertFalse(config.updateSelectedModpackOnLaunch);
		assertTrue(config.selfUpdater);
		assertFalse(config.syncAutoModpackVersion);
		assertFalse(config.syncVersions);
		assertFalse(config.playMusic);
		assertFalse(config.showModpackSettingsButton);
		assertEquals(List.of("sodium", "iris"), config.pinnedModIds);
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-client.json.backup")));
		assertFalse(Files.exists(json));
	}

	@Test
	void v5RcServerConfMigratesToPinnedTomlAndModel() throws Exception {
		Path conf = dir.resolve("server.conf");
		Files.writeString(conf, V5_SERVER_CONF, StandardCharsets.UTF_8);

		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();

		assertArrayEquals(V5_SERVER_TOML.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(server()));
		assertEquals("RC Pack", config.modpack.name);
		assertEquals(ServerSideModExclusion.DISABLED, config.modpack.autoExcludeServerSideMods);
		assertTrue(
				config.modpack.categories.isEmpty(), "the lone legacy General category flattens into top-level groups");
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals(Set.of("mods/*.jar", "kubejs/**"), config.modpack.groups.get("main").fromServer);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("extras").selection);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.groups.get("extras").autoExcludeServerSideMods);
		assertEquals(Set.of("shaderpacks/**"), config.modpack.groups.get("extras").fromServer);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertEquals("0.0.0.0", config.bindAddress);
		assertEquals(25570, config.bindPort);
		assertEquals("play.example.org", config.advertisedEndpointHost);
		assertEquals(25571, config.advertisedEndpointPort);
		assertTrue(config.disableInternalTLS);
		assertTrue(config.acceptProxyProtocol);
		assertEquals(7, config.bandwidthLimit);
		assertFalse(config.validateSecrets);
		assertEquals(12, config.secretLifetime);
		assertFalse(config.nagUnModdedClients);
		assertEquals("install me", config.nagMessage);
		assertEquals("click me", config.nagClickableMessage);
		assertEquals("https://example.com", config.nagClickableLink);
		assertEquals("export", config.exportHttpDirectory);
		assertTrue(config.exportHttpIncludeAll);
		assertTrue(config.selfUpdater);
		assertFalse(config.advertiseVersionsToSync);
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));
	}

	@Test
	void v5RcClientConfMigratesToPinnedTomlAndModel() throws Exception {
		Path conf = dir.resolve("client.conf");
		Files.writeString(conf, V5_CLIENT_CONF, StandardCharsets.UTF_8);

		ClientConfigFieldsV3 config = TomlConfigs.read(dir.resolve("client.toml"), ClientConfigFieldsV3.class)
				.orElseThrow();

		assertArrayEquals(
				V5_CLIENT_TOML.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(dir.resolve("client.toml")));
		assertFalse(config.updateSelectedModpackOnLaunch);
		assertTrue(config.selfUpdater);
		assertFalse(config.syncAutoModpackVersion);
		assertFalse(config.syncVersions);
		assertFalse(config.playMusic);
		assertFalse(config.showModpackSettingsButton);
		assertEquals(List.of("sodium", "iris"), config.pinnedModIds);
		assertTrue(Files.isRegularFile(dir.resolve("client.conf.backup")));
		assertFalse(Files.exists(conf));
	}

	@Test
	void rc7ServerConfMigratesToPinnedTomlAndModel() throws Exception {
		Path conf = dir.resolve("server.conf");
		Files.writeString(conf, RC7_SERVER_CONF, StandardCharsets.UTF_8);

		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();

		assertArrayEquals(RC7_SERVER_TOML.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(server()));
		assertEquals("RC7 Pack", config.modpack.name);
		assertEquals(Set.of("visuals"), config.modpack.categories.keySet());
		assertEquals("Visuals", config.modpack.categories.get("visuals").name);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertEquals("", config.modpack.groups.get("main").category);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("shaders").selection);
		assertEquals("visuals", config.modpack.groups.get("shaders").category);
		assertEquals(Set.of("vanilla-shaders"), config.modpack.groups.get("shaders").conflicts);
		assertEquals(Set.of("shaderpacks/**"), config.modpack.groups.get("shaders").fromServer);
		assertEquals(GroupSelectionMode.OPTIONAL, config.modpack.groups.get("vanilla-shaders").selection);
		assertEquals("visuals", config.modpack.groups.get("vanilla-shaders").category);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));
	}

	private Path server() {
		return dir.resolve("server.toml");
	}

	private static final String V4_SERVER_JSON = """
			{
			  "DO_NOT_CHANGE_IT": 2,
			  "modpackName": "My Pack",
			  "syncedFiles": ["/mods/*.jar", "/kubejs/**", "!/kubejs/server_scripts/**"],
			  "allowEditsInFiles": ["/options.txt", "/config/**"],
			  "requireAutoModpackOnClient": true,
			  "addressToSend": "play.example.com",
			  "portToSend": 25565,
			  "requireMagicPackets": false,
			  "bindPort": 25565,
			  "modpackHost": true,
			  "generateModpackOnStart": false,
			  "requireModpack": true,
			  "nagUnModdedClients": false,
			  "nagMessage": "install me",
			  "nagClickableMessage": "click me",
			  "nagClickableLink": "https://example.com",
			  "bindAddress": "0.0.0.0",
			  "advertisedEndpointHost": "play.example.com",
			  "advertisedEndpointPort": 25566,
			  "disableInternalTLS": true,
			  "acceptProxyProtocol": true,
			  "bandwidthLimit": 5,
			  "validateSecrets": false,
			  "secretLifetime": 12,
			  "exportHttpDirectory": "export",
			  "exportHttpIncludeAll": true,
			  "selfUpdater": true,
			  "acceptedLoaders": ["fabric"],
			  "advertiseVersionsToSync": false,
			  "autoExcludeServerSideMods": "PLATFORMS",
			  "autoExcludeUnnecessaryFiles": true
			}
			""";

	private static final String V4_CLIENT_JSON = """
			{
			  "DO_NOT_CHANGE_IT": 2,
			  "selectedModpack": "My Pack",
			  "installedModpacks": {"My Pack": {}},
			  "allowRemoteNonModpackDeletions": true,
			  "updateSelectedModpackOnLaunch": false,
			  "selfUpdater": true,
			  "syncAutoModpackVersion": false,
			  "syncLoaderVersion": false,
			  "playMusic": false,
			  "showModpackSettingsButton": false,
			  "pinnedModIds": ["sodium", "iris"]
			}
			""";

	private static final String V5_SERVER_CONF = """
			# v5-rc server config
			modpack-host: true
			generate-modpack-on-start: false
			require-modpack: true
			self-updater: true
			accepted-loaders: [fabric, neoforge]
			advertise-versions-to-sync: false
			bind-address: 0.0.0.0
			bind-port: 25570
			advertised-endpoint-host: "play.example.org"
			advertised-endpoint-port: 25571
			disable-internal-tls: true
			accept-proxy-protocol: true
			bandwidth-limit: 7
			connection-mode: http
			validate-secrets: false
			secret-lifetime: 12
			nag-un-modded-clients: false
			nag-message: "install me"
			nag-clickable-message: "click me"
			nag-clickable-link: "https://example.com"
			export-http-directory: "export"
			export-http-include-all: true
			auto-exclude-server-side-mods: false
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
			""";

	private static final String V5_CLIENT_CONF = """
			# v5-rc client config
			update-selected-modpack-on-launch: false
			self-updater: true
			sync-automodpack-version: false
			sync-versions: false
			play-music: false
			show-modpack-settings-button: false
			pinned-mod-ids: [sodium, iris]
			""";

	private static final String RC7_SERVER_CONF = """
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
			""";

	private static final String V4_SERVER_TOML = """
			# AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs

			modpack-host = true
			generate-modpack-on-start = false
			require-automodpack = true
			self-updater = true
			# tell clients the pack Minecraft and loader versions
			advertise-versions-to-sync = false
			# delete the files of old pack versions after a publish
			auto-prune-storage = true
			# days to keep a pack version after a newer one replaced it (always keeps at least 5)
			auto-prune-days = 30

			# host-modpack/<id>/ is included in full. from-server pulls extra files from the server root. exclude and editable apply to every group; groups can extend or negate (!) them.
			[modpack]
			name = "My Pack"
			# DISABLED ships every jar. METADATA and PLATFORMS drop dedicated-server jars on a best-effort basis. PLATFORMS_STRICT also drops server-side jars, which players then lack in singleplayer.
			auto-exclude-server-side-mods = "PLATFORMS"
			exclude = ["**/.*", "**/.*/**", "**/*.{tmp,disabled,bak}"]
			editable = ["options.txt", "config/**"]

			# Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.
			[groups.main]
			from-server = ["mods/*.jar", "kubejs/**", "!kubejs/server_scripts/**"]
			selection = "REQUIRED"

			[network]
			# HOLEPUNCH uses the Minecraft port. MAGIC can share it or use bind-port. HTTP uses bind-port.
			connection-mode = "HTTP"
			bind-address = "0.0.0.0"
			bind-port = 25565
			advertised-host = "play.example.com"
			advertised-port = 25565
			# HTTP mode only: URL base path for both objects and documents (for example /my-pack)
			advertised-path = ""
			disable-internal-tls = true
			accept-proxy-protocol = true
			bandwidth-limit = 5
			# only a fallback: players always try Modrinth and CurseForge first, and this host sends those files only if a site fails or is far slower; false never sends them
			fallback-downloads = true

			[secrets]
			# require a login-issued download secret
			validate = false
			lifetime-hours = 12

			[nag]
			enabled = false
			message = "install me"
			clickable-message = "click me"
			clickable-link = "https://example.com"

			[export-http]
			directory = "export"
			include-all = true
			""";

	private static final String V4_CLIENT_TOML = """
			# AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs

			# fetch and apply the pack during launch
			update-selected-modpack-on-launch = false
			# experimental: load a pack when joining its server and unload it when leaving, with a mod that can load mods while the game runs, such as Hotwire
			load-packs-only-on-their-server = false
			self-updater = true
			sync-automodpack-version = false
			sync-versions = false
			play-music = false
			show-modpack-settings-button = false
			# share the pack made from this instance with players who join your worlds, while no modpack is active
			share-generated-modpack = true
			# automatically prune old timeline snapshots, old pack versions and unreachable cached files
			auto-prune-storage = true
			# days to keep a snapshot or pack version after a newer one replaced it (always keeps at least 10 snapshots and 5 versions)
			auto-prune-days = 30
			# mod ids that keep loading from this instance's own mods folder
			pinned-mod-ids = ["sodium", "iris"]
			""";

	private static final String V5_SERVER_TOML = """
			# AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs

			modpack-host = true
			generate-modpack-on-start = false
			require-automodpack = true
			self-updater = true
			# tell clients the pack Minecraft and loader versions
			advertise-versions-to-sync = false
			# delete the files of old pack versions after a publish
			auto-prune-storage = true
			# days to keep a pack version after a newer one replaced it (always keeps at least 5)
			auto-prune-days = 30

			# host-modpack/<id>/ is included in full. from-server pulls extra files from the server root. exclude and editable apply to every group; groups can extend or negate (!) them.
			[modpack]
			name = "RC Pack"
			# DISABLED ships every jar. METADATA and PLATFORMS drop dedicated-server jars on a best-effort basis. PLATFORMS_STRICT also drops server-side jars, which players then lack in singleplayer.
			auto-exclude-server-side-mods = "DISABLED"
			exclude = []
			editable = []

			# Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.
			[groups.main]
			from-server = ["mods/*.jar", "kubejs/**"]
			selection = "REQUIRED"

			[groups.extras]
			auto-exclude-server-side-mods = "PLATFORMS"
			from-server = ["shaderpacks/**"]
			selection = "RECOMMENDED"

			[network]
			# HOLEPUNCH uses the Minecraft port. MAGIC can share it or use bind-port. HTTP uses bind-port.
			connection-mode = "HTTP"
			bind-address = "0.0.0.0"
			bind-port = 25570
			advertised-host = "play.example.org"
			advertised-port = 25571
			# HTTP mode only: URL base path for both objects and documents (for example /my-pack)
			advertised-path = ""
			disable-internal-tls = true
			accept-proxy-protocol = true
			bandwidth-limit = 7
			# only a fallback: players always try Modrinth and CurseForge first, and this host sends those files only if a site fails or is far slower; false never sends them
			fallback-downloads = true

			[secrets]
			# require a login-issued download secret
			validate = false
			lifetime-hours = 12

			[nag]
			enabled = false
			message = "install me"
			clickable-message = "click me"
			clickable-link = "https://example.com"

			[export-http]
			directory = "export"
			include-all = true
			""";

	private static final String V5_CLIENT_TOML = """
			# AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs

			# fetch and apply the pack during launch
			update-selected-modpack-on-launch = false
			# experimental: load a pack when joining its server and unload it when leaving, with a mod that can load mods while the game runs, such as Hotwire
			load-packs-only-on-their-server = false
			self-updater = true
			sync-automodpack-version = false
			sync-versions = false
			play-music = false
			show-modpack-settings-button = false
			# share the pack made from this instance with players who join your worlds, while no modpack is active
			share-generated-modpack = true
			# automatically prune old timeline snapshots, old pack versions and unreachable cached files
			auto-prune-storage = true
			# days to keep a snapshot or pack version after a newer one replaced it (always keeps at least 10 snapshots and 5 versions)
			auto-prune-days = 30
			# mod ids that keep loading from this instance's own mods folder
			pinned-mod-ids = ["sodium", "iris"]
			""";

	private static final String RC7_SERVER_TOML = """
			# AutoModpack configuration. Docs: https://moddedmc.wiki/en/project/automodpack/docs

			modpack-host = true
			generate-modpack-on-start = true
			require-automodpack = true
			self-updater = false
			# tell clients the pack Minecraft and loader versions
			advertise-versions-to-sync = true
			# delete the files of old pack versions after a publish
			auto-prune-storage = true
			# days to keep a pack version after a newer one replaced it (always keeps at least 5)
			auto-prune-days = 30

			# host-modpack/<id>/ is included in full. from-server pulls extra files from the server root. exclude and editable apply to every group; groups can extend or negate (!) them.
			[modpack]
			name = "RC7 Pack"
			# DISABLED ships every jar. METADATA and PLATFORMS drop dedicated-server jars on a best-effort basis. PLATFORMS_STRICT also drops server-side jars, which players then lack in singleplayer.
			auto-exclude-server-side-mods = "METADATA"
			exclude = []
			editable = []

			[categories.visuals]
			name = "Visuals"

			# Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.
			[groups.main]
			from-server = ["mods/*.jar"]
			selection = "REQUIRED"

			[groups.shaders]
			category = "visuals"
			conflicts = ["vanilla-shaders"]
			from-server = ["shaderpacks/**"]
			selection = "RECOMMENDED"

			[groups.vanilla-shaders]
			category = "visuals"

			[network]
			# HOLEPUNCH uses the Minecraft port. MAGIC can share it or use bind-port. HTTP uses bind-port.
			connection-mode = "HOLEPUNCH"
			bind-address = ""
			bind-port = -1
			advertised-host = ""
			advertised-port = -1
			# HTTP mode only: URL base path for both objects and documents (for example /my-pack)
			advertised-path = ""
			disable-internal-tls = false
			accept-proxy-protocol = false
			bandwidth-limit = 0
			# only a fallback: players always try Modrinth and CurseForge first, and this host sends those files only if a site fails or is far slower; false never sends them
			fallback-downloads = true

			[secrets]
			# require a login-issued download secret
			validate = true
			lifetime-hours = 336

			[nag]
			enabled = true
			message = "Install the AutoModpack mod to get this server's modpack!"
			clickable-message = "Click here to get the AutoModpack!"
			clickable-link = "https://modrinth.com/mod/automodpack"

			[export-http]
			directory = ""
			include-all = false
			""";
}
