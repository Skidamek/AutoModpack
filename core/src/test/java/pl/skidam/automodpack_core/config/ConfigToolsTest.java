package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.AddressHelpers;

/** JSON read/write discipline, strict value parsing, and the state and history file set-aside rules. */

class ConfigToolsTest {

	@TempDir
	Path dir;

	@Test
	void readDoesNotCreateOrRewriteConfiguration() throws Exception {
		Path missing = dir.resolve("missing.json");
		assertTrue(ConfigTools.read(missing, ClientConfigJsons.ClientConfigFieldsV3.class).isEmpty());
		assertFalse(Files.exists(missing));
		Path existing = Files.writeString(dir.resolve("selected.json"), "{\n  \"modpackId\": \"pack\"\n}\n", StandardCharsets.UTF_8);
		assertEquals("pack", ConfigTools.read(existing, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
		assertEquals("{\n  \"modpackId\": \"pack\"\n}\n", Files.readString(existing, StandardCharsets.UTF_8));
	}

	@Test
	void invalidJsonIsNotTreatedAsMissingConfiguration() throws Exception {
		Path config = Files.writeString(dir.resolve("invalid.json"), "{ invalid", StandardCharsets.UTF_8);
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class));
		assertEquals("{ invalid", Files.readString(config, StandardCharsets.UTF_8));
	}

	@Test
	void writeAtomicReplacesExistingConfigurationWithoutTemporaryLeftover() throws Exception {
		Path config = Files.writeString(dir.resolve("client.json"), "not-json", StandardCharsets.UTF_8);
		ClientConfigJsons.PendingInstallFields value = new ClientConfigJsons.PendingInstallFields();
		value.modpackId = "replacement";
		ConfigTools.writeAtomic(config, value);
		assertEquals("replacement", ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
		try (var files = Files.list(dir)) {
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
		Path path = dir.resolve("client.json");
		ConfigTools.writeAtomic(path, config);
		String serialized = Files.readString(path, StandardCharsets.UTF_8);
		assertFalse(serialized.contains("\"modpackConnections\""));
		assertFalse(serialized.contains("installedModpacks"));
	}

	@Test
	void connectionInfoCompletenessRequiresOriginEndpointAndMode() {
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
		assertThrows(ConfigTools.ConfigException.class,
				() -> ConfigTools.parse("{\"origin\":\"play.example.com\",\"endpoint\":\"downloads.example.com\"}", ConnectionJsons.ConnectionInfo.class));
	}

	@Test
	void durableEnumsAreExactWhileHumanMigrationForgivesCase() {
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"connection-mode\": \"holepunch\"}", ServerConfigFieldsV3.class));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse("{\"selection\": \"Recommended\"}", ServerConfigJsons.GroupDeclaration.class));
		assertEquals(ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunch"));
		assertEquals(ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "Holepunch"));
		assertEquals(GroupSelectionMode.RECOMMENDED, ConfigTools.enumConstant(GroupSelectionMode.class, "Recommended"));
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunchs"));
	}

	@Test
	void unknownTopLevelKeysAreCollectedAndRepeatedScansAgree() {
		String json = """
				{
				  "syncedfile": "typo",
				  "modpack": {"name": "pack"}
				}
				""";
		List<String> first = ConfigTools.unknownKeys(json, ServerConfigFieldsV3.class);
		assertEquals(List.of("syncedfile"), first);
		assertEquals(first, ConfigTools.unknownKeys(json, ServerConfigFieldsV3.class));
	}

	@Test
	void validSerializedConfigurationsHaveNoUnknownKeys() {
		assertTrue(ConfigTools.unknownKeys(ConfigTools.GSON.toJson(new ServerConfigFieldsV3()), ServerConfigFieldsV3.class).isEmpty());
		assertTrue(ConfigTools.unknownKeys(ConfigTools.GSON.toJson(new ClientConfigJsons.ClientConfigFieldsV3()), ClientConfigJsons.ClientConfigFieldsV3.class).isEmpty());
	}

	@Test
	void wrongTypedValueFailsLoudlyWithoutTouchingTheFile() throws Exception {
		Path config = Files.writeString(dir.resolve("server-config.json"), "{\"bind-port\": \"x\"}", StandardCharsets.UTF_8);
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.read(config, ServerConfigFieldsV3.class));
		assertEquals("{\"bind-port\": \"x\"}", Files.readString(config, StandardCharsets.UTF_8));
	}

	@ParameterizedTest(name = "reject {0}")
	@MethodSource("nonIntegralJson")
	void integralFieldsRejectLiteralsTheStreamReaderRejects(String json, Class<?> holder) {
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse(json, holder));
	}

	static Stream<Arguments> nonIntegralJson() {
		return Stream.of(Arguments.of("{\"value\": 1.5}", IntHolder.class), Arguments.of("{\"value\": 2147483648}", IntHolder.class),
				Arguments.of("{\"value\": 99999999999}", IntHolder.class), Arguments.of("{\"value\": NaN}", IntHolder.class), Arguments.of("{\"value\": 1.5}", LongHolder.class),
				Arguments.of("{\"value\": true}", IntHolder.class));
	}

	@Test
	void integralFieldsAcceptIntegralSpellingsAndStrings() {
		assertEquals(3, ConfigTools.parse("{\"value\": 3}", IntHolder.class).value);
		assertEquals(1, ConfigTools.parse("{\"value\": 1.0}", IntHolder.class).value);
		assertEquals(100, ConfigTools.parse("{\"value\": 1e2}", IntHolder.class).value);
		assertEquals(5, ConfigTools.parse("{\"value\": \"5\"}", IntHolder.class).value);
		assertEquals(9007199254740993L, ConfigTools.parse("{\"value\": 9007199254740993}", LongHolder.class).value);
	}

	@Test
	void unknownEnumNamesFailLoudlyAndValidOnesParse() {
		ConfigTools.ConfigException failure = assertThrows(ConfigTools.ConfigException.class,
				() -> ConfigTools.parse("{\"reasons\":[\"GONE_REASON\",\"REPLACED_BY_UPSTREAM\"]}", EnumHolder.class));
		assertTrue(String.valueOf(failure.getCause().getMessage()).contains("Unknown RestartReason value 'GONE_REASON'"), failure.getMessage());
		assertEquals(List.of(UpdatePlan.RestartReason.SELECTED_MODPACK, UpdatePlan.RestartReason.CHANGED_GROUP_SELECTION),
				ConfigTools.parse("{\"reasons\":[\"SELECTED_MODPACK\",\"CHANGED_GROUP_SELECTION\"]}", EnumHolder.class).reasons);
	}

	@Test
	void readStateAbsorbsUnknownKeysAndSetsUnusableContentAside() throws Exception {
		Path path = Files.writeString(dir.resolve("state.json"), "{\"value\":3,\"retired\":true}", StandardCharsets.UTF_8);
		assertEquals(3, ConfigTools.readState(path, StateDocument.class, "Test state", StateDocument::validated).orElseThrow().value);
		assertEquals("{\"value\":3,\"retired\":true}", Files.readString(path, StandardCharsets.UTF_8));
		assertTrue(leftovers("state.json.corrupt-").isEmpty());
		Files.writeString(path, "{\"value\": -1}", StandardCharsets.UTF_8);
		assertTrue(ConfigTools.readState(path, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(path));
		List<Path> aside = leftovers("state.json.corrupt-");
		assertEquals(1, aside.size());
		assertEquals("{\"value\": -1}", Files.readString(aside.get(0)));
		Files.writeString(path, "{\"value\": 3}", StandardCharsets.UTF_8);
		assertEquals(3, ConfigTools.readState(path, StateDocument.class, "Test state", StateDocument::validated).orElseThrow().value);
	}

	@Test
	void readStateSetsANonRegularPathAsideAsUnusableContent() throws Exception {
		Path path = Files.createDirectory(dir.resolve("state.json"));
		assertTrue(ConfigTools.readState(path, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(path));
		assertEquals(1, leftovers("state.json.corrupt-").size());
	}

	@Test
	void readStateTreatsAMissingPathAsAbsentWithoutCreatingIt() throws Exception {
		Path missing = dir.resolve("missing-state.json");
		assertTrue(ConfigTools.readState(missing, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(missing));
	}

	@Test
	void readUniqueFailsEveryBootInPlaceUntilAHumanMovesTheHistory() throws Exception {
		Path unusable = Files.writeString(dir.resolve("history.json"), "{\"value\": -1}", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated));
		assertEquals("{\"value\": -1}", Files.readString(unusable, StandardCharsets.UTF_8));
		assertTrue(leftovers("history.json.corrupt-").isEmpty());
		assertThrows(IOException.class, () -> ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated));
		Files.delete(unusable);
		assertTrue(ConfigTools.readUnique(unusable, StateDocument.class, "Test history", StateDocument::validated).isEmpty());
	}

	@Test
	void readUniqueFailsInPlaceOnANonRegularPathWithoutTouchingIt() throws Exception {
		Path path = Files.createDirectory(dir.resolve("history.json"));
		assertThrows(IOException.class, () -> ConfigTools.readUnique(path, StateDocument.class, "Test history", StateDocument::validated));
		assertTrue(Files.isDirectory(path));
		assertTrue(leftovers("history.json.corrupt-").isEmpty());
	}

	@Test
	void readStateSetsInvalidUtf8AsideWhileReadUniqueFailsInPlace() throws Exception {
		byte[] invalid = {(byte) 0xC3, 0x28};
		Path state = Files.write(dir.resolve("state.json"), invalid);
		assertTrue(ConfigTools.readState(state, StateDocument.class, "Test state", StateDocument::validated).isEmpty());
		assertFalse(Files.exists(state));
		List<Path> aside = leftovers("state.json.corrupt-");
		assertEquals(1, aside.size());
		assertArrayEquals(invalid, Files.readAllBytes(aside.get(0)));
		Path history = Files.write(dir.resolve("history.json"), invalid);
		assertThrows(IOException.class, () -> ConfigTools.readUnique(history, StateDocument.class, "Test history", StateDocument::validated));
		assertArrayEquals(invalid, Files.readAllBytes(history));
		assertTrue(leftovers("history.json.corrupt-").isEmpty());
	}

	@Test
	void deserializesTypedTrustEntriesInKnownHostsState() {
		String fingerprint = "ab".repeat(32);
		ConnectionJsons.KnownHostsFields trust = ConfigTools.GSON.fromJson("{\"hosts\":{\"play.example.com\":\"" + fingerprint + "\"}}", ConnectionJsons.KnownHostsFields.class);
		assertEquals(fingerprint, trust.hosts.get("play.example.com").fingerprint);
		assertEquals("TOFU", trust.hosts.get("play.example.com").reason);
		assertTrue(ConfigTools.GSON.toJson(trust).contains("\"reason\": \"TOFU\""));
	}

	private List<Path> leftovers(String prefix) throws IOException {
		try (var entries = Files.list(dir)) {
			return entries.filter(path -> path.getFileName().toString().startsWith(prefix)).toList();
		}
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
