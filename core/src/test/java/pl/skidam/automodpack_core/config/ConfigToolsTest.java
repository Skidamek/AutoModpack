package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.AddressHelpers;

class ConfigToolsTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void readDoesNotCreateOrRewriteConfiguration() throws Exception {
		Path missing = temporaryDirectory.resolve("missing.json");
		assertTrue(ConfigTools.read(missing, ClientConfigJsons.ClientConfigFieldsV3.class).isEmpty());
		assertFalse(Files.exists(missing));

		Path existing = temporaryDirectory.resolve("selected.json");
		String json = "{\n  \"modpackId\": \"pack\"\n}\n";
		Files.writeString(existing, json, StandardCharsets.UTF_8);

		assertEquals("pack", ConfigTools.read(existing, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
		assertEquals(json, Files.readString(existing, StandardCharsets.UTF_8));
	}

	@Test
	void invalidJsonIsNotTreatedAsMissingConfiguration() throws Exception {
		Path config = temporaryDirectory.resolve("invalid.json");
		Files.writeString(config, "{ invalid", StandardCharsets.UTF_8);

		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class));
		assertEquals("{ invalid", Files.readString(config, StandardCharsets.UTF_8));
	}

	@Test
	void readOrCreateOnlyWritesDefaultsWhenAbsent() throws Exception {
		Path config = temporaryDirectory.resolve("client.json");

		ClientConfigJsons.PendingInstallFields created = ConfigTools.readOrCreate(config, ClientConfigJsons.PendingInstallFields.class, ClientConfigJsons.PendingInstallFields::new);
		assertEquals("", created.modpackId);
		assertTrue(Files.isRegularFile(config));

		String existing = "{\"modpackId\":\"preserve\"}";
		Files.writeString(config, existing, StandardCharsets.UTF_8);
		assertEquals("preserve", ConfigTools.readOrCreate(config, ClientConfigJsons.PendingInstallFields.class, ClientConfigJsons.PendingInstallFields::new).modpackId);
		assertEquals(existing, Files.readString(config, StandardCharsets.UTF_8));
	}

	@Test
	void writeAtomicReplacesExistingConfiguration() throws Exception {
		Path config = temporaryDirectory.resolve("client.json");
		Files.writeString(config, "not-json", StandardCharsets.UTF_8);

		ClientConfigJsons.PendingInstallFields value = new ClientConfigJsons.PendingInstallFields();
		value.modpackId = "replacement";
		ConfigTools.writeAtomic(config, value);

		assertEquals("replacement", ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
		try (var files = Files.list(temporaryDirectory)) {
			assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".tmp")));
		}
	}

	@Test
	void keepsConnectionStateOutOfTheUserConfig() throws Exception {
		String configJson = """
				{
				  "play-music": true,
				  "installedModpacks": {
				    "pack": {
				      "serverAddress": "Play.Example.com",
				      "hostAddress": "[2001:0DB8:0:0:0:0:0:1]:24444",
				      "connectionMode": "MAGIC"
				    }
				  }
				}
				""";
		ClientConfigJsons.ClientConfigFieldsV3 config = ConfigTools.parse(configJson, ClientConfigJsons.ClientConfigFieldsV3.class);

		assertTrue(config.playMusic);

		Path path = temporaryDirectory.resolve("client.json");
		ConfigTools.writeAtomic(path, config);
		String serialized = Files.readString(path, StandardCharsets.UTF_8);
		assertFalse(serialized.contains("\"modpackConnections\""));
		assertFalse(serialized.contains("installedModpacks"));
	}

	@Test
	void connectionInfoCompletenessRequiresOriginAndEndpoint() {
		ConnectionJsons.ConnectionInfo connectionInfo = new ConnectionJsons.ConnectionInfo();
		assertFalse(connectionInfo.isComplete());

		connectionInfo.origin = AddressHelpers.parseOrigin("play.example.com");
		assertFalse(connectionInfo.isComplete());

		connectionInfo.endpoint = AddressHelpers.parseEndpoint("downloads.example.com:24444");
		assertFalse(connectionInfo.isComplete());

		connectionInfo.connectionMode = ModpackConnectionMode.HTTP;
		assertTrue(connectionInfo.isComplete());
	}

	@Test
	void connectionSchemaRejectsEndpointWithoutPort() {
		String invalid = "{\"origin\":\"play.example.com\",\"endpoint\":\"downloads.example.com\"}";
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse(invalid, ConnectionJsons.ConnectionInfo.class));
	}

	@Test
	void unknownEnumNamesFailLoudlyInsteadOfYieldingNulls() {
		String json = "{\"reasons\":[\"GONE_REASON\",\"REPLACED_BY_UPSTREAM\"]}";

		ConfigTools.ConfigException failure = assertThrows(ConfigTools.ConfigException.class,
				() -> ConfigTools.parse(json, EnumHolder.class));

		assertTrue(String.valueOf(failure.getCause().getMessage()).contains("Unknown RestartReason value 'GONE_REASON'"), failure.getMessage());
	}

	@Test
	void validEnumNamesStillParseIntoLists() {
		EnumHolder holder = ConfigTools.parse("{\"reasons\":[\"SELECTED_MODPACK\",\"CHANGED_GROUP_SELECTION\"]}", EnumHolder.class);

		assertEquals(List.of(UpdatePlan.RestartReason.SELECTED_MODPACK, UpdatePlan.RestartReason.CHANGED_GROUP_SELECTION), holder.reasons);
	}

	@Test
	void durableEnumsAreExactWhileTheHumanParserForgivesCase() {
		// Durable state is a tripwire: a stored "holepunch" where it wrote "HOLEPUNCH" is corruption and must fail.
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"connection-mode\": \"holepunch\"}", ServerConfigJsons.ServerConfigFieldsV3.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"selection\": \"Recommended\"}", ServerConfigJsons.GroupDeclaration.class));

		// A human types configs by hand, so the human-facing reader forgives case without forgiving membership.
		assertEquals(ModpackConnectionMode.HOLEPUNCH, ConfigTools.parseHuman("{\"connection-mode\": \"holepunch\"}", ServerConfigJsons.ServerConfigFieldsV3.class).connectionMode);
		assertEquals(GroupSelectionMode.RECOMMENDED, ConfigTools.parseHuman("{\"selection\": \"Recommended\"}", ServerConfigJsons.GroupDeclaration.class).selection);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunch"));
		assertEquals(ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "Holepunch"));
		assertEquals(GroupSelectionMode.RECOMMENDED, ConfigTools.enumConstant(GroupSelectionMode.class, "Recommended"));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunchs"));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parseHuman("{\"connection-mode\": \"holepunchs\"}", ServerConfigJsons.ServerConfigFieldsV3.class));
	}

	@Test
	void unknownTopLevelAndNestedKeysAreCollected() {
		String json = """
				{
				  "syncedfile": "typo",
				  "modpack": {
				    "unknown-pack-opt": true,
				    "categories": {
				      "shaders": {
				        "bogus-cat": 1
				      }
				    },
				    "groups": {
				      "main": {"syncedfile": "typo"},
				      "extra": {"displayName": "Extra", "bogus": true}
				    }
				  }
				}
				""";

		assertEquals(List.of("syncedfile", "modpack.unknown-pack-opt", "modpack.categories.shaders.bogus-cat", "modpack.groups.main.syncedfile",
				"modpack.groups.extra.displayName", "modpack.groups.extra.bogus"), ConfigTools.unknownKeys(json, ServerConfigJsons.ServerConfigFieldsV3.class));
	}

	@Test
	void repeatedUnknownKeyScansAgreeDespiteTheCachedFieldMaps() {
		String json = """
				{
				  "syncedfile": "typo",
				  "modpack": {
				    "groups": {
				      "main": {"syncedfile": "typo"},
				      "extra": {"displayName": "Extra", "bogus": true}
				    }
				  }
				}
				""";

		List<String> first = ConfigTools.unknownKeys(json, ServerConfigJsons.ServerConfigFieldsV3.class);
		List<String> second = ConfigTools.unknownKeys(json, ServerConfigJsons.ServerConfigFieldsV3.class);
		assertEquals(List.of("syncedfile", "modpack.groups.main.syncedfile", "modpack.groups.extra.displayName", "modpack.groups.extra.bogus"), first);
		assertEquals(first, second);
	}

	@Test
	void validSerializedConfigurationsHaveNoUnknownKeys() {
		assertTrue(ConfigTools.unknownKeys(ConfigTools.GSON.toJson(new ServerConfigJsons.ServerConfigFieldsV3()), ServerConfigJsons.ServerConfigFieldsV3.class).isEmpty());
		assertTrue(ConfigTools.unknownKeys(ConfigTools.GSON.toJson(new ClientConfigJsons.ClientConfigFieldsV3()), ClientConfigJsons.ClientConfigFieldsV3.class).isEmpty());
	}

	@Test
	void wrongTypedValueFailsLoudlyWithoutTouchingTheFile() throws Exception {
		Path config = temporaryDirectory.resolve("server-config.json");
		String json = "{\"bind-port\": \"x\"}";
		Files.writeString(config, json, StandardCharsets.UTF_8);

		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.readOrCreate(config, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new));
		assertEquals(json, Files.readString(config, StandardCharsets.UTF_8));
	}

	@Test
	void integralFieldsRejectLiteralsTheStreamReaderRejects() {
		// The tree reader Gson 2.8.9 ships would silently narrow these through a double; a corrupt config must fail loudly instead.
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": 1.5}", IntHolder.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": 2147483648}", IntHolder.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": 99999999999}", IntHolder.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": NaN}", IntHolder.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": 1.5}", LongHolder.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"value\": true}", IntHolder.class));

		assertEquals(3, ConfigTools.parse("{\"value\": 3}", IntHolder.class).value);
		assertEquals(1, ConfigTools.parse("{\"value\": 1.0}", IntHolder.class).value);
		assertEquals(100, ConfigTools.parse("{\"value\": 1e2}", IntHolder.class).value);
		assertEquals(5, ConfigTools.parse("{\"value\": \"5\"}", IntHolder.class).value);
		assertEquals(9007199254740993L, ConfigTools.parse("{\"value\": 9007199254740993}", LongHolder.class).value);
	}

	@Test
	void readStateAbsorbsUnknownKeysWithoutRewritingOrSettingAside() throws Exception {
		Path path = temporaryDirectory.resolve("state.json");
		String json = "{\"value\":3,\"retired\":true}";
		Files.writeString(path, json, StandardCharsets.UTF_8);

		assertEquals(3, ConfigTools.readState(path, StateDocument.class, "Test state", StateDocument::validated).orElseThrow().value);
		assertEquals(json, Files.readString(path, StandardCharsets.UTF_8));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(0, leftovers.filter(entry -> entry.getFileName().toString().contains(".corrupt-")).count());
		}
	}

	@Test
	void readCachedDeletesUnusableContentWithoutSettingItAside() throws Exception {
		Path missing = temporaryDirectory.resolve("missing.json");
		assertTrue(ConfigTools.readCached(missing, StateDocument.class, "Test cache", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(missing));

		Path unusable = temporaryDirectory.resolve("cache.json");
		Files.writeString(unusable, "{\"value\": -1}", StandardCharsets.UTF_8);
		assertTrue(ConfigTools.readCached(unusable, StateDocument.class, "Test cache", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(unusable));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(0, leftovers.filter(entry -> entry.getFileName().toString().contains(".corrupt-")).count());
		}

		Path directory = temporaryDirectory.resolve("cache-dir.json");
		Files.createDirectory(directory);
		assertTrue(ConfigTools.readCached(directory, StateDocument.class, "Test cache", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(directory));
	}

	@Test
	void readStateTreatsUnusableContentAsAbsentAndSetsItAside() throws Exception {
		Path missing = temporaryDirectory.resolve("missing.json");
		assertTrue(ConfigTools.readState(missing, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(missing));

		Path unusable = temporaryDirectory.resolve("state.json");
		Files.writeString(unusable, "{\"value\": -1}", StandardCharsets.UTF_8);
		assertTrue(ConfigTools.readState(unusable, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(unusable));
		try (var leftovers = Files.list(temporaryDirectory)) {
			List<Path> aside = leftovers.filter(path -> path.getFileName().toString().startsWith("state.json.corrupt-")).toList();
			assertEquals(1, aside.size());
			assertEquals("{\"value\": -1}", Files.readString(aside.get(0)));
		}

		Files.writeString(unusable, "{\"value\": 3}", StandardCharsets.UTF_8);
		assertEquals(3, ConfigTools.readState(unusable, StateDocument.class, "Test state", StateDocument::validated).orElseThrow().value);
	}

	@Test
	void readStateSetsANonRegularPathAsideAsUnusableContent() throws Exception {
		Path directory = temporaryDirectory.resolve("state.json");
		Files.createDirectory(directory);

		assertTrue(ConfigTools.readState(directory, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(directory));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(1, leftovers.filter(path -> path.getFileName().toString().startsWith("state.json.corrupt-")).count());
		}
	}

	@Test
	void readUniqueFailsEveryBootInPlaceUntilAHumanMovesTheHistory() throws Exception {
		Path unusable = temporaryDirectory.resolve("history.json");
		Files.writeString(unusable, "{\"value\": -1}", StandardCharsets.UTF_8);

		assertThrows(IOException.class, () -> ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated));
		// The evidence stays where the owner wrote it, so the next boot fails with the same cause instead of reading empty history.
		assertEquals("{\"value\": -1}", Files.readString(unusable, StandardCharsets.UTF_8));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(0, leftovers.filter(path -> path.getFileName().toString().startsWith("history.json.corrupt-")).count());
		}
		assertThrows(IOException.class, () -> ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated));

		// Deleting the file is the explicit human decision; only then does the path read as never written.
		Files.delete(unusable);
		assertTrue(ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated).isEmpty());
	}

	@Test
	void readUniqueFailsInPlaceOnANonRegularPathWithoutTouchingIt() throws Exception {
		Path directory = temporaryDirectory.resolve("history.json");
		Files.createDirectory(directory);

		assertThrows(IOException.class, () -> ConfigTools.readUnique(directory, StateDocument.class, "Test history", StateDocument::validated));
		assertTrue(Files.isDirectory(directory));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertEquals(0, leftovers.filter(path -> path.getFileName().toString().startsWith("history.json.corrupt-")).count());
		}
	}

	@Test
	void deserializesTypedTrustEntriesInKnownHostsState() {
		String fingerprint = "ab".repeat(32);
		ConnectionJsons.KnownHostsFields trust = ConfigTools.GSON.fromJson("{\"hosts\":{\"play.example.com\":\"" + fingerprint + "\"}}", ConnectionJsons.KnownHostsFields.class);

		assertEquals(fingerprint, trust.hosts.get("play.example.com").fingerprint);
		assertEquals("TOFU", trust.hosts.get("play.example.com").reason);
		assertTrue(ConfigTools.GSON.toJson(trust).contains("\"reason\": \"TOFU\""));
	}

	public static class StateDocument {
		public int value;

		public static StateDocument validated(StateDocument document) {
			if (document.value < 0) throw new IllegalArgumentException("Test state value is invalid");
			return document;
		}
	}

	public static class EnumHolder {
		public List<UpdatePlan.RestartReason> reasons;
	}

	public static class IntHolder {
		public int value;
	}

	public static class LongHolder {
		public long value;
	}
}
