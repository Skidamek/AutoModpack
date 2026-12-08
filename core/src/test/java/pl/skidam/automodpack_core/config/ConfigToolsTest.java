package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import com.google.gson.JsonSyntaxException;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.update.UpdatePlan;

/** JSON read/write discipline and strict value parsing. */

class ConfigToolsTest {

	@TempDir
	Path dir;

	@Test
	void readDoesNotCreateOrRewriteConfiguration() throws Exception {
		Path missing = dir.resolve("missing.json");
		assertTrue(ConfigTools.read(missing, ClientConfigJsons.ClientConfigFieldsV3.class).isEmpty());
		assertFalse(Files.exists(missing));
		Path existing = Files
				.writeString(dir.resolve("selected.json"), "{\n  \"modpackId\": \"pack\"\n}\n", StandardCharsets.UTF_8);
		assertEquals(
				"pack",
				ConfigTools.read(existing, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
		assertEquals("{\n  \"modpackId\": \"pack\"\n}\n", Files.readString(existing, StandardCharsets.UTF_8));
	}

	@Test
	void invalidJsonIsNotTreatedAsMissingConfiguration() throws Exception {
		Path config = Files.writeString(dir.resolve("invalid.json"), "{ invalid", StandardCharsets.UTF_8);
		assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class));
		assertEquals("{ invalid", Files.readString(config, StandardCharsets.UTF_8));
	}

	@Test
	void durableWriteReplacesExistingConfigurationWithoutTemporaryLeftover() throws Exception {
		Path config = Files.writeString(dir.resolve("client.json"), "not-json", StandardCharsets.UTF_8);
		ClientConfigJsons.PendingInstallFields value = new ClientConfigJsons.PendingInstallFields();
		value.modpackId = "replacement";
		Durable.unique(config, ClientConfigJsons.PendingInstallFields.class, "Client config").write(value);
		assertEquals(
				"replacement",
				ConfigTools.read(config, ClientConfigJsons.PendingInstallFields.class).orElseThrow().modpackId);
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
		ClientConfigJsons.ClientConfigFieldsV3 config = ConfigTools
				.parse(configJson, ClientConfigJsons.ClientConfigFieldsV3.class);
		assertTrue(config.playMusic);
		Path path = dir.resolve("client.json");
		Durable.unique(path, ClientConfigJsons.ClientConfigFieldsV3.class, "Client config").write(config);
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
		assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.parse(
						"{\"origin\":\"play.example.com\",\"endpoint\":\"downloads.example.com\"}",
						ConnectionJsons.ConnectionInfo.class));
	}

	@Test
	void durableEnumsAreExactWhileHumanMigrationForgivesCase() {
		assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.parse("{\"connectionMode\": \"holepunch\"}", ServerConfigFieldsV3.class));
		assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.parse("{\"selection\": \"Recommended\"}", ServerConfigJsons.GroupDeclaration.class));
		assertEquals(
				ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunch"));
		assertEquals(
				ModpackConnectionMode.HOLEPUNCH, ConfigTools.enumConstant(ModpackConnectionMode.class, "Holepunch"));
		assertEquals(GroupSelectionMode.RECOMMENDED, ConfigTools.enumConstant(GroupSelectionMode.class, "Recommended"));
		assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.enumConstant(ModpackConnectionMode.class, "holepunchs"));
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
		assertTrue(
				ConfigTools.unknownKeys(ConfigTools.GSON.toJson(new ServerConfigFieldsV3()), ServerConfigFieldsV3.class)
						.isEmpty());
		assertTrue(
				ConfigTools
						.unknownKeys(
								ConfigTools.GSON.toJson(new ClientConfigJsons.ClientConfigFieldsV3()),
								ClientConfigJsons.ClientConfigFieldsV3.class)
						.isEmpty());
	}

	@Test
	void wrongTypedValueFailsLoudlyWithoutTouchingTheFile() throws Exception {
		Path config = Files
				.writeString(dir.resolve("server-config.json"), "{\"bindPort\": \"x\"}", StandardCharsets.UTF_8);
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.read(config, ServerConfigFieldsV3.class));
		assertEquals("{\"bindPort\": \"x\"}", Files.readString(config, StandardCharsets.UTF_8));
	}

	@ParameterizedTest(name = "reject {0}")
	@MethodSource("nonIntegralJson")
	void integralFieldsRejectLiteralsTheStreamReaderRejects(String json, Class<?> holder) {
		assertThrows(ConfigTools.ConfigException.class, () -> ConfigTools.parse(json, holder));
	}

	static Stream<Arguments> nonIntegralJson() {
		return Stream.of(
				Arguments.of("{\"value\": 1.5}", IntHolder.class),
				Arguments.of("{\"value\": 2147483648}", IntHolder.class),
				Arguments.of("{\"value\": 99999999999}", IntHolder.class),
				Arguments.of("{\"value\": NaN}", IntHolder.class), Arguments.of("{\"value\": 1.5}", LongHolder.class),
				Arguments.of("{\"value\": true}", IntHolder.class));
	}

	@Test
	void compactGsonRejectsLiteralsTheStreamReaderRejects() {
		assertThrows(
				JsonSyntaxException.class, () -> ConfigTools.COMPACT.fromJson("{\"value\": 1.5}", IntHolder.class));
		assertThrows(
				JsonSyntaxException.class,
				() -> ConfigTools.COMPACT.fromJson("{\"value\": 2147483648}", IntHolder.class));
		assertThrows(
				JsonSyntaxException.class, () -> ConfigTools.COMPACT.fromJson("{\"value\": true}", IntHolder.class));
		assertEquals(3, ConfigTools.COMPACT.fromJson("{\"value\": 3}", IntHolder.class).value);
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
		ConfigTools.ConfigException failure = assertThrows(
				ConfigTools.ConfigException.class,
				() -> ConfigTools.parse("{\"reasons\":[\"GONE_REASON\",\"REPLACED_BY_UPSTREAM\"]}", EnumHolder.class));
		assertTrue(
				String.valueOf(failure.getCause().getMessage()).contains("Unknown RestartReason value 'GONE_REASON'"),
				failure.getMessage());
		assertEquals(
				List.of(UpdatePlan.RestartReason.SELECTED_MODPACK, UpdatePlan.RestartReason.CHANGED_GROUP_SELECTION),
				ConfigTools.parse(
						"{\"reasons\":[\"SELECTED_MODPACK\",\"CHANGED_GROUP_SELECTION\"]}", EnumHolder.class).reasons);
	}

	@Test
	void deserializesTypedTrustEntriesInKnownHostsState() {
		String fingerprint = "ab".repeat(32);
		ConnectionJsons.KnownHostsFields trust = ConfigTools.GSON.fromJson(
				"{\"hosts\":{\"play.example.com\":\"" + fingerprint + "\"}}", ConnectionJsons.KnownHostsFields.class);
		assertEquals(fingerprint, trust.hosts.get("play.example.com").fingerprint);
		assertEquals("TOFU", trust.hosts.get("play.example.com").reason);
		assertTrue(ConfigTools.GSON.toJson(trust).contains("\"reason\": \"TOFU\""));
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
