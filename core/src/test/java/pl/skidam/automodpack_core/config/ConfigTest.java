package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.auth.OriginTrustStore;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.ServerListFile;

/** Human config stores: JSON read/write discipline, TOML reconcile saves, legacy migrations, bootstrap, and the wire docs. */

class ConfigTest {

	private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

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

	@Test
	void freshGenerationIsCanonicalTomlWithTablesCommentsAndLiteralGlobs() throws IOException {
		ServerConfigFieldsV3 config = TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.startsWith("# "), text);
		for (String table : List.of("[network]", "[secrets]", "[nag]", "[export-http]", "[modpack]", "[groups.main]")) assertTrue(text.contains(table), text);
		assertFalse(text.contains("[groups]\n"), "the section comment must not force an empty header:\n" + text);
		assertTrue(text.contains("# Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.\n[groups.main]"), text);
		assertFalse(text.contains("[modpack.groups"), text);
		assertFalse(text.contains("[categories"), text);
		assertTrue(text.contains("from-server = [\"mods/*.jar\", \"kubejs/**\", \"emotes/*\"]"), text);
		assertFalse(text.contains("name = \"Core\""), "the main group must not ship a name the admin never wrote:\n" + text);
		assertTrue(text.contains("selection = \"REQUIRED\""), text);
		assertTrue(text.indexOf("[modpack]") < text.indexOf("[groups.main]") && text.indexOf("[groups.main]") < text.indexOf("[network]"),
				"sections must run [modpack], [groups.*], then [network]:\n" + text);
		assertTrue(text.contains("auto-exclude-server-side-mods = \"METADATA\""), text);
		assertFalse(text.contains("default-selected"), text);
		assertEquals("", config.modpack.name);
		assertEquals("", config.modpack.groups.get("main").name);
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.autoExcludeServerSideMods);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
	}

	@Test
	void saveKeepsBytesWhenModelMatchesAndIsIdempotent() throws IOException {
		TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		byte[] generated = Files.readAllBytes(server());
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertArrayEquals(generated, Files.readAllBytes(server()), "an unchanged model rewrites nothing");
		config.bindPort = 25577;
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		byte[] once = Files.readAllBytes(server());
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertArrayEquals(once, Files.readAllBytes(server()));
		assertTrue(new String(once, StandardCharsets.UTF_8).contains("bind-port = 25577"));
	}

	@Test
	void saveSplicesOnlyTheChangedValueAndKeepsCommentsAndCrlf() throws IOException {
		String userFile = "# my server config\r\nmodpack-host = true # keep this note\r\n\r\n[network]\r\nbind-port = 25565\r\n";
		Files.write(server(), userFile.getBytes(StandardCharsets.UTF_8));
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertTrue(config.modpackHost);
		assertEquals(25565, config.bindPort);
		config.bindPort = 25566;
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("# my server config\r\n"), "banner comment lost:\n" + text);
		assertTrue(text.contains("modpack-host = true # keep this note\r\n"), "trailing comment lost:\n" + text);
		assertTrue(text.contains("bind-port = 25566\r\n"), "value not spliced:\n" + text);
		assertFalse(text.contains("25565"), "old value still present:\n" + text);
	}

	@Test
	void saveEnsuresMissingDeclaredFieldsButDoesNotRestoreDeletedComments() throws IOException {
		Path minimal = dir.resolve("minimal.toml");
		Files.write(minimal, "modpack-host = false\r\n\r\n[network]\r\nbind-port = 25565\r\n".getBytes(StandardCharsets.UTF_8));
		ServerConfigFieldsV3 config = TomlConfigs.read(minimal, ServerConfigFieldsV3.class).orElseThrow();
		assertTrue(config.advertiseVersionsToSync);
		TomlConfigs.save(minimal, config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(minimal, StandardCharsets.UTF_8);
		assertTrue(text.contains("advertise-versions-to-sync = true"), text);
		assertTrue(text.contains("# tell clients the pack Minecraft and loader versions"), text);
		assertTrue(text.contains("modpack-host = false"), "existing value disturbed:\n" + text);
		TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String withoutComments = Files.readString(server(), StandardCharsets.UTF_8).replaceAll("(?m)^[ \\t]*# require a login-issued download secret\\R", "")
				.replaceAll("(?m)^[ \\t]*# host-modpack/<id>/ is included in full.*\\R", "");
		Files.writeString(server(), withoutComments, StandardCharsets.UTF_8);
		TomlConfigs.save(server(), TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String after = Files.readString(server(), StandardCharsets.UTF_8);
		assertFalse(after.contains("require a login-issued download secret"), after);
		assertFalse(after.contains("host-modpack/<id>/ is included in full"), after);
		assertTrue(after.contains("validate = true"), after);
		assertTrue(after.contains("from-server ="), after);
	}

	@Test
	void creatingDeclaresMainWhileAReadOfAGroupLessDocumentInventsNone() throws IOException {
		ServerConfigFieldsV3 created = TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertEquals(Set.of("main"), created.modpack.groups.keySet());
		assertTrue(Files.readString(server(), StandardCharsets.UTF_8).contains("[groups.main]"));
		Path other = dir.resolve("group-less.toml");
		Files.writeString(other, "[modpack]\nname = \"x\"\n", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(other, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("x", config.modpack.name);
		assertTrue(config.modpack.groups.isEmpty(), "the document is authoritative: no [groups] means no groups");
		assertEquals(Set.copyOf(ServerConfigJsons.FACTORY_EXCLUDE), Set.copyOf(config.modpack.exclude));
		assertEquals(Set.copyOf(ServerConfigJsons.FACTORY_EDITABLE), Set.copyOf(config.modpack.editable));
		TomlConfigs.save(other, config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertFalse(Files.readString(other, StandardCharsets.UTF_8).contains("[groups.main]"), "a save must not add a group nobody declared");
	}

	@Test
	void corruptFileFailsLoudlyWithPositionOnReadAndSave() throws IOException {
		Files.writeString(server(), "modpack-host = true  bind-port = 1\n", StandardCharsets.UTF_8);
		ConfigTools.ConfigParseException readError = assertThrows(ConfigTools.ConfigParseException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));
		assertTrue(readError.getMessage().contains("line 1:"), readError.getMessage());
		ConfigTools.ConfigParseException saveError = assertThrows(ConfigTools.ConfigParseException.class,
				() -> TomlConfigs.save(server(), new ServerConfigFieldsV3(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new));
		assertTrue(saveError.getMessage().contains("corrupt"), saveError.getMessage());
	}

	@Test
	void unknownKeysWarnButSurviveSavesAndArrayElementsTheModelDroppedDisappear() throws IOException {
		Files.write(server(), "modpack-host = true\nsome-future-option = true\n".getBytes(StandardCharsets.UTF_8));
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertTrue(Files.readString(server(), StandardCharsets.UTF_8).contains("some-future-option = true"));
		Files.writeString(server(), "[groups.main]\nfrom-server = ['mods/*.jar', 'kubejs/**']\n", StandardCharsets.UTF_8);
		config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		config.modpack.groups.get("main").fromServer = Set.of("mods/*.jar");
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("mods/*.jar"), "kept rule lost:\n" + text);
		assertFalse(text.contains("kubejs/**"), "removed rule resurrected:\n" + text);
		assertEquals(Set.of("mods/*.jar"), TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow().modpack.groups.get("main").fromServer);
	}

	@Test
	void humanEnumsForgiveCaseAndSaveCanonically() throws IOException {
		String mixed = """
				[network]
				connection-mode = "holepunch"
				[modpack]
				auto-exclude-server-side-mods = "platforms"
				[categories.shaders]
				pick = "at_most_one"
				[groups.main]
				category = "shaders"
				selection = "recommended"
				auto-exclude-server-side-mods = "metadata"
				""";
		Files.writeString(server(), mixed, StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(ModpackConnectionMode.HOLEPUNCH, config.connectionMode);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.autoExcludeServerSideMods);
		assertEquals(CategoryPickMode.AT_MOST_ONE, config.modpack.categories.get("shaders").pick);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("main").selection);
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(mixed, Files.readString(server(), StandardCharsets.UTF_8));
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		for (String canonical : List.of("connection-mode = \"HOLEPUNCH\"", "pick = \"AT_MOST_ONE\"", "selection = \"RECOMMENDED\"", "auto-exclude-server-side-mods = \"PLATFORMS\"",
				"auto-exclude-server-side-mods = \"METADATA\""))
			assertTrue(text.contains(canonical), text);
		for (String lower : List.of("\"holepunch\"", "\"at_most_one\"", "\"recommended\"", "\"platforms\"", "\"metadata\"")) assertFalse(text.contains(lower), text);
		assertThrows(ConfigTools.ConfigParseException.class, () -> {
			Files.writeString(server(), "[network]\nconnection-mode = \"holepunchs\"\n", StandardCharsets.UTF_8);
			TomlConfigs.read(server(), ServerConfigFieldsV3.class);
		});
	}

	@Test
	void categoryAndGroupTablesRoundTripSparselyAndConflictsStayOmittedWhenEmpty() throws IOException {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		ModpackJsons.CompleteModpackContentFields.CategoryFields shaders = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		shaders.name = "Shaders";
		shaders.pick = CategoryPickMode.AT_MOST_ONE;
		config.modpack.categories.put("shaders", shaders);
		ServerConfigJsons.GroupDeclaration bsl = new ServerConfigJsons.GroupDeclaration();
		bsl.name = "BSL Shaders";
		bsl.category = "shaders";
		bsl.selection = GroupSelectionMode.RECOMMENDED;
		bsl.conflicts = Set.of("zoom");
		config.modpack.groups.put("bsl", bsl);
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("[categories.shaders]"), text);
		assertTrue(text.contains("[groups.bsl]"), text);
		assertTrue(text.contains("conflicts = [\"zoom\"]"), text);
		assertFalse(text.contains("[groups.bsl]\nname = \"BSL Shaders\"\ndescription"), "blank description should stay omitted sparsely:\n" + text);
		assertFalse(text.contains("[groups.main]\nselection = \"REQUIRED\"\nconflicts"), "an empty conflict list must stay omitted:\n" + text);
		ServerConfigFieldsV3 reread = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("Shaders", reread.modpack.categories.get("shaders").name);
		assertEquals(CategoryPickMode.AT_MOST_ONE, reread.modpack.categories.get("shaders").pick);
		assertEquals(GroupSelectionMode.RECOMMENDED, reread.modpack.groups.get("bsl").selection);
		assertEquals(Set.of("zoom"), reread.modpack.groups.get("bsl").conflicts);
		assertTrue(reread.modpack.groups.get("main").conflicts.isEmpty());
		assertNull(reread.modpack.groups.get("bsl").autoExcludeServerSideMods);
	}

	@Test
	void insertImportedGroupsAppendsLosslesslyAndSaveSynchronizesCategoriesAndGroups() throws IOException {
		String existing = "# header comment\r\nmodpack-host = true\r\n\r\n[groups.main]\r\nselection = \"REQUIRED\" # keep inline\r\n";
		Files.writeString(server(), existing, StandardCharsets.UTF_8);
		Map<String, ServerConfigJsons.GroupDeclaration> imported = new LinkedHashMap<>();
		ServerConfigJsons.GroupDeclaration extras = new ServerConfigJsons.GroupDeclaration();
		extras.selection = GroupSelectionMode.OPTIONAL;
		imported.put("extras", extras);
		imported.put("main", new ServerConfigJsons.GroupDeclaration());
		TomlConfigs.insertImportedGroups(server(), imported);
		String afterImport = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(afterImport.contains("# header comment\r\n"), afterImport);
		assertTrue(afterImport.contains("selection = \"REQUIRED\" # keep inline"), afterImport);
		assertTrue(afterImport.contains("[groups.extras]"), afterImport);
		ServerConfigFieldsV3 reread = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(GroupSelectionMode.REQUIRED, reread.modpack.groups.get("main").selection, "existing main must not be overwritten");
		assertEquals(GroupSelectionMode.OPTIONAL, reread.modpack.groups.get("extras").selection);
		String initial = """
				# keep banner
				modpack-host = true
				[categories.shaders]
				name = "Shaders" # keep category note
				pick = "AT_MOST_ONE"
				[categories.obsolete]
				name = "Obsolete"
				[groups.main]
				selection = "REQUIRED" # keep group note
				[groups.legacy]
				selection = "OPTIONAL"
				""";
		Files.writeString(server(), initial, StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		config.modpack.categories.remove("obsolete");
		config.modpack.groups.remove("legacy");
		ModpackJsons.CompleteModpackContentFields.CategoryFields lighting = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		lighting.name = "Lighting";
		lighting.pick = CategoryPickMode.EXACTLY_ONE;
		config.modpack.categories.put("lighting", lighting);
		ServerConfigJsons.GroupDeclaration iris = new ServerConfigJsons.GroupDeclaration();
		iris.name = "Iris";
		iris.category = "shaders";
		iris.selection = GroupSelectionMode.RECOMMENDED;
		config.modpack.groups.put("iris", iris);
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String after = Files.readString(server(), StandardCharsets.UTF_8);
		for (String kept : List.of("# keep banner", "name = \"Shaders\" # keep category note", "selection = \"REQUIRED\" # keep group note", "[categories.lighting]", "[groups.iris]"))
			assertTrue(after.contains(kept), after);
		assertFalse(after.contains("[categories.obsolete]"), after);
		assertFalse(after.contains("[groups.legacy]"), after);
		reread = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(CategoryPickMode.EXACTLY_ONE, reread.modpack.categories.get("lighting").pick);
		assertEquals(GroupSelectionMode.RECOMMENDED, reread.modpack.groups.get("iris").selection);
	}

	@Test
	void preservesRuleOrderAndNormalizesPostedPathsWithoutDroppingNegations() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.modpack.exclude = new LinkedHashSet<>(List.of("/logs/*.log", "!/logs/keep.log"));
		config.modpack.editable = new LinkedHashSet<>(List.of("//options.txt", "!/config/locked.json"));
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(List.of("/mods/*.jar", "/automodpack/host-modpack/main/extra", "!kubejs/server_scripts/**", "!/kubejs/assets/**"));
		group.exclude = new LinkedHashSet<>(List.of("/automodpack/host-modpack/main/secret.bin", "!/automodpack/host-modpack/main/keep.bin"));
		group.editable = new LinkedHashSet<>(List.of("//config/**"));
		config.modpack.groups = new LinkedHashMap<>(Map.of("main", group));
		ConfigUtils.normalizeServerConfig(config);
		assertEquals(List.of("logs/*.log", "!logs/keep.log"), List.copyOf(config.modpack.exclude));
		assertEquals(List.of("options.txt", "!config/locked.json"), List.copyOf(config.modpack.editable));
		assertEquals(List.of("mods/*.jar", "!kubejs/server_scripts/**", "!kubejs/assets/**"), List.copyOf(group.fromServer));
		assertEquals(List.of("secret.bin", "!keep.bin"), List.copyOf(group.exclude));
		assertEquals(List.of("config/**"), List.copyOf(group.editable));
	}

	@Test
	void hostModpackRulesStripOnlyTheirOwnGroupPrefix() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(List.of("automodpack/host-modpack/main/extra", "!automodpack/host-modpack/main/skip/**"));
		group.exclude = new LinkedHashSet<>(List.of("automodpack/host-modpack/main/**", "automodpack/host-modpack/other/**", "/automodpack/host-modpack/main",
				"automodpack/host-modpack/main/**/**", "automodpack/host-modpack/main/**/*"));
		config.modpack.groups = new LinkedHashMap<>(Map.of("main", group));
		ConfigUtils.normalizeServerConfig(config);
		assertEquals(List.of(), List.copyOf(group.fromServer), "own-group synced rules are redundant: the directory is included in full");
		assertEquals(List.of("automodpack/host-modpack/other/**"), List.copyOf(group.exclude), "only whole-directory remainders collapse; a foreign group stays verbatim");
	}

	@Test
	void nullGroupAndCategoryDeclarationsAreInvalid() {
		ServerConfigFieldsV3 nullCategory = new ServerConfigFieldsV3();
		nullCategory.modpack.categories = new LinkedHashMap<>();
		nullCategory.modpack.categories.put("broken", null);
		assertThrows(ConfigTools.ConfigParseException.class, () -> ConfigUtils.normalizeServerConfig(nullCategory));
		ServerConfigFieldsV3 nullGroup = new ServerConfigFieldsV3();
		Map<String, ServerConfigJsons.GroupDeclaration> groups = new LinkedHashMap<>();
		groups.put("main", null);
		nullGroup.modpack.groups = groups;
		assertThrows(ConfigTools.ConfigParseException.class, () -> ConfigUtils.normalizeServerConfig(nullGroup));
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
		assertEquals(Set.of("mods/*.jar", "kubejs/**", "!kubejs/server_scripts/**"), config.modpack.groups.get("main").fromServer);
		assertEquals(Set.of("options.txt", "config/**"), config.modpack.editable);
		assertTrue(config.requireModpack);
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
		assertEquals(Set.of("fabric", "neoforge"), config.acceptedLoaders);
		assertEquals(GroupSelectionMode.REQUIRED, config.modpack.groups.get("main").selection);
		assertNull(config.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.DISABLED, config.modpack.autoExcludeServerSideMods);
		assertEquals(Set.of("mods/*.jar", "kubejs/**"), config.modpack.groups.get("main").fromServer);
		assertEquals(GroupSelectionMode.RECOMMENDED, config.modpack.groups.get("extras").selection);
		assertEquals(ServerSideModExclusion.PLATFORMS, config.modpack.groups.get("extras").autoExcludeServerSideMods);
		assertTrue(config.modpack.categories.isEmpty(), "lone legacy General category flattens into top-level groups");
		assertTrue(Files.isRegularFile(dir.resolve("server.conf.backup")));
		assertFalse(Files.exists(conf));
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
		assertEquals("", migrated.modpack.groups.get("main").category, "all-REQUIRED legacy category flattens to uncategorized");
		assertFalse(migrated.modpack.categories.containsKey("core-mods"));
		assertEquals("visual-extras", migrated.modpack.groups.get("shaders").category);
		assertEquals("Visual Extras!", migrated.modpack.categories.get("visual-extras").name);
		assertEquals(Set.of("old"), migrated.modpack.groups.get("shaders").conflicts);
	}

	@Test
	void migratesV5Rc7CategoriesAndConflictsIntoTheToml() throws Exception {
		Path toml = server();
		Path conf = dir.resolve("server.conf");
		Files.writeString(conf, """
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
				""", StandardCharsets.UTF_8);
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
		assertEquals(Set.of("vanilla-shaders"), TomlConfigs.read(toml, ServerConfigFieldsV3.class).orElseThrow().modpack.groups.get("shaders").conflicts);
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
		assertTrue(Files.isRegularFile(dir.resolve("automodpack-client.json.backup")));
		assertFalse(Files.exists(dir.resolve("client").resolve("selected.json")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("legacySelections")
	void legacyGroupBooleansAndSelectionValuesMapOntoTheEnum(String members, GroupSelectionMode expected) {
		assertEquals(expected, selectionOf(mappedGroup(members)));
	}

	static Stream<Arguments> legacySelections() {
		return Stream.of(Arguments.of("\"required\": true, \"default-selected\": true", GroupSelectionMode.REQUIRED),
				Arguments.of("\"required\": true, \"default-selected\": false", GroupSelectionMode.REQUIRED), Arguments.of("\"required\": true", GroupSelectionMode.REQUIRED),
				Arguments.of("\"defaultSelected\": true", GroupSelectionMode.RECOMMENDED), Arguments.of("\"required\": false, \"default-selected\": false", GroupSelectionMode.OPTIONAL),
				Arguments.of("\"displayName\": \"Extra\"", GroupSelectionMode.OPTIONAL), Arguments.of("\"selection\": \"recommended\"", GroupSelectionMode.RECOMMENDED),
				Arguments.of("\"selection\": \"OPTIONAL\", \"required\": true, \"default-selected\": true", GroupSelectionMode.OPTIONAL));
	}

	@Test
	void invalidLegacySelectionShapesFailLoudly() {
		for (String members : List.of("\"selection\": \"recommnded\"", "\"selection\": null", "\"selection\": {}", "\"required\": \"yes\""))
			assertThrows(ConfigTools.ConfigParseException.class, () -> selectionOf(mappedGroup(members)), members);
	}

	@Test
	void packLevelServerSideExclusionMapsOntoTheDefaultAndPreservesGroupOverride() {
		ServerConfigFieldsV3 disabled = HumanConfigMigration.mapServer(
				JsonParser.parseString("{\"autoExcludeServerSideMods\": false, \"modpack\": {\"General\": {\"main\": {}, \"kept\": {\"auto-exclude-server-side-mods\": \"PLATFORMS\"}}}}")
						.getAsJsonObject());
		assertEquals(ServerSideModExclusion.DISABLED, disabled.modpack.autoExcludeServerSideMods);
		assertNull(disabled.modpack.groups.get("main").autoExcludeServerSideMods);
		assertEquals(ServerSideModExclusion.PLATFORMS, disabled.modpack.groups.get("kept").autoExcludeServerSideMods);
		ServerConfigFieldsV3 metadata = HumanConfigMigration
				.mapServer(JsonParser.parseString("{\"auto-exclude-server-side-mods\": true, \"modpack\": {\"General\": {\"main\": {}}}}").getAsJsonObject());
		assertEquals(ServerSideModExclusion.METADATA, metadata.modpack.autoExcludeServerSideMods);
		assertNull(metadata.modpack.groups.get("main").autoExcludeServerSideMods);
	}

	@Test
	void requireMagicPacketsFalseWithDedicatedBindPortIsHttp() throws Exception {
		Files.writeString(dir.resolve("automodpack-server.json"), "{\"modpackName\":\"Http Pack\",\"syncedFiles\":[\"/mods/*.jar\"],\"requireMagicPackets\":false,\"bindPort\":25590}", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertEquals(ModpackConnectionMode.HTTP, config.connectionMode);
		assertEquals(25590, config.bindPort);
	}

	@Test
	void parsesBareUrlsGlobsTripleQuotesBomAndColonlessObjects() {
		String conf = "\uFEFF# header comment\r\n" + "nag-clickable-link: https://modrinth.com/project/automodpack\r\n"
				+ "note: \"\"\"multi\nline \"quoted\"\"\"\"\"\" # trailing\r\n" + "modpack {\r\n" + "  name: \"My Pack\"\r\n" + "  General {\r\n" + "    main {\r\n"
				+ "      from-server: [mods/*.jar, !kubejs/server_scripts/**, \"**/*.{tmp,disabled,bak}\"]\r\n" + "      bind-port: -1\r\n" + "      enabled: true\r\n"
				+ "    }\r\n" + "  }\r\n" + "}\r\n";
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
		assertThrows(ConfigTools.ConfigParseException.class, () -> LegacyConfParser.parse("a: 1\na: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
		assertThrows(ConfigTools.ConfigParseException.class, () -> LegacyConfParser.parse("a: 1 b: 2\n".getBytes(StandardCharsets.UTF_8), "server.conf"));
	}

	@Test
	void installRequiresAndPreservesConnectionMode() {
		String secret = Secrets.generateSecret().secret();
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools.parse("""
				{
				  "origin": "Play.Example.com",
				  "fingerprint": "01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef",
				  "modpackId": "abc1234",
				  "endpoint": "Downloads.Example.com:25564",
				  "connectionMode": "HOLEPUNCH",
				  "secret": "%s",
				  "serverName": "Cool Pack"
				}
				""".formatted(secret), ConnectionJsons.KnownHostsBootstrapFields.class);
		BootstrapConfig.Validated validated = BootstrapConfig.validate(fields);
		assertEquals("play.example.com:25565", AddressHelpers.formatAddress(validated.origin()));
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(validated.endpoint()));
		assertEquals(FINGERPRINT, validated.fingerprint());
		assertEquals("abc1234", validated.modpackId());
		assertEquals(ModpackConnectionMode.HOLEPUNCH, validated.connectionMode());
		assertEquals(secret, validated.secret());
		assertEquals("Cool Pack", validated.serverName());
	}

	@Test
	void httpBootstrapValidatesAndInstallsWithoutSecretWhileOriginAloneDoesNotInstall() {
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools.parse("""
				{"origin": "Play.Example.com", "modpackId": "abc1234", "endpoint": "Downloads.Example.com:25564", "connectionMode": "HTTP"}
				""", ConnectionJsons.KnownHostsBootstrapFields.class);
		BootstrapConfig.Validated validated = BootstrapConfig.validate(fields);
		assertEquals("play.example.com:25565", AddressHelpers.formatAddress(validated.origin()));
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(validated.endpoint()));
		assertEquals(ModpackConnectionMode.HTTP, validated.connectionMode());
		assertTrue(validated.installsModpack());
		assertFalse(validated.hasSecret());
		assertNull(validated.fingerprint());
		ConnectionJsons.KnownHostsBootstrapFields installed = BootstrapConfig.install(validated.origin(), null, validated.modpackId(), validated.endpoint(), ModpackConnectionMode.HTTP, null);
		assertEquals(ModpackConnectionMode.HTTP, installed.connectionMode);
		assertNull(installed.secret);
		assertNull(installed.serverName);
		ConnectionJsons.KnownHostsBootstrapFields originOnly = new ConnectionJsons.KnownHostsBootstrapFields();
		originOnly.origin = "play.example.com";
		BootstrapConfig.Validated bare = BootstrapConfig.validate(originOnly);
		assertNull(bare.fingerprint());
		assertFalse(bare.installsModpack());
		assertNull(bare.serverName());
	}

	@Test
	void validateRejectsMixedUnsafeAndIncompleteBootstrapForms() {
		ConnectionJsons.KnownHostsBootstrapFields pinWithSecret = new ConnectionJsons.KnownHostsBootstrapFields();
		pinWithSecret.origin = "play.example.com";
		pinWithSecret.fingerprint = FINGERPRINT;
		pinWithSecret.secret = Secrets.generateSecret().secret();
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(pinWithSecret));
		ConnectionJsons.KnownHostsBootstrapFields anonymous = new ConnectionJsons.KnownHostsBootstrapFields();
		anonymous.origin = "play.example.com";
		anonymous.fingerprint = FINGERPRINT;
		anonymous.modpackId = "abc1234";
		anonymous.endpoint = "downloads.example.com:25564";
		anonymous.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		anonymous.secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[Secrets.BYTE_LENGTH]);
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(anonymous));
		ConnectionJsons.KnownHostsBootstrapFields noMode = new ConnectionJsons.KnownHostsBootstrapFields();
		noMode.origin = "play.example.com";
		noMode.fingerprint = FINGERPRINT;
		noMode.modpackId = "abc1234";
		noMode.endpoint = "downloads.example.com:25564";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(noMode));
		ConnectionJsons.KnownHostsBootstrapFields mixed = new ConnectionJsons.KnownHostsBootstrapFields();
		mixed.origin = "play.example.com";
		mixed.fingerprint = FINGERPRINT;
		mixed.modpackId = "abc1234";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(mixed));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("endpointCases")
	void resolveEndpointFollowsTheModeAndAdvertisedOverride(String expected, String origin, ServerConfigFieldsV3 config, ModpackConnectionMode mode) {
		assertEquals(expected, AddressHelpers.formatAddress(BootstrapConfig.resolveEndpoint(AddressHelpers.parseOrigin(origin), config, null, mode)));
	}

	static Stream<Arguments> endpointCases() {
		ServerConfigFieldsV3 bound = new ServerConfigFieldsV3();
		bound.bindPort = 25567;
		ServerConfigFieldsV3 httpBound = new ServerConfigFieldsV3();
		httpBound.bindPort = 25568;
		ServerConfigFieldsV3 advertised = new ServerConfigFieldsV3();
		advertised.advertisedEndpointHost = " Downloads.Example.com ";
		advertised.advertisedEndpointPort = 25564;
		advertised.bindPort = 25568;
		ServerConfigFieldsV3 ipv6Advertised = new ServerConfigFieldsV3();
		ipv6Advertised.advertisedEndpointHost = "2001:DB8::1";
		ipv6Advertised.advertisedEndpointPort = 25564;
		return Stream.of(Arguments.of("play.example.com:25566", "play.example.com:25566", new ServerConfigFieldsV3(), ModpackConnectionMode.HOLEPUNCH),
				Arguments.of("play.example.com:25567", "play.example.com:25566", bound, ModpackConnectionMode.MAGIC),
				Arguments.of("play.example.com:25566", "play.example.com:25566", new ServerConfigFieldsV3(), ModpackConnectionMode.MAGIC),
				Arguments.of("play.example.com:25568", "play.example.com:25566", httpBound, ModpackConnectionMode.HTTP),
				Arguments.of("downloads.example.com:25564", "play.example.com:25566", advertised, ModpackConnectionMode.HTTP),
				Arguments.of("downloads.example.com:25564", "play.example.com:25566", advertised, ModpackConnectionMode.HOLEPUNCH),
				Arguments.of("[::1]:25566", "[::1]:25566", new ServerConfigFieldsV3(), ModpackConnectionMode.HOLEPUNCH),
				Arguments.of("[2001:db8::1]:25564", "[::1]:25566", ipv6Advertised, ModpackConnectionMode.HOLEPUNCH));
	}

	@Test
	void resolveEndpointRequiresBindPortForHttpAndPrefersAnExplicitEndpoint() {
		assertThrows(IllegalArgumentException.class,
				() -> BootstrapConfig.resolveEndpoint(AddressHelpers.parseOrigin("play.example.com"), new ServerConfigFieldsV3(), null, ModpackConnectionMode.HTTP));
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(BootstrapConfig.resolveEndpoint(AddressHelpers.parseOrigin("play.example.com"), new ServerConfigFieldsV3(),
				"Downloads.Example.com:25564", ModpackConnectionMode.HTTP)));
	}

	@Test
	void importsInstallFileThenDeletesIt() throws Exception {
		Path game = Files.createDirectory(dir.resolve("game"));
		Path data = Files.createDirectory(dir.resolve("data"));
		ClientStorage storage = TestDataRoot.open(game, data);
		String secret = Secrets.generateSecret().secret();
		ConnectionJsons.KnownHostsBootstrapFields fields = BootstrapConfig.install(AddressHelpers.parseOrigin("play.example.com"), FINGERPRINT, "abc1234",
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, secret, "Pack Server");
		ConfigTools.writeAtomic(storage.bootstrapFile(), fields);
		storage.writePendingInstall("oldpack1");
		BootstrapInstaller.Receipt receipt = BootstrapInstaller.importIfPresent(storage, new ClientConfigJsons.ClientConfigFieldsV3()).orElseThrow();
		assertFalse(Files.exists(storage.bootstrapFile()));
		assertEquals("abc1234", storage.pendingInstallId());
		assertTrue(receipt.bootstrap().hasSecret());
		assertEquals("SEED", OriginTrustStore.get(storage, AddressHelpers.parseOrigin("play.example.com")).reason);
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(ConnectionStore.getConnection(storage, "abc1234").endpoint));
		assertEquals(secret, ConnectionStore.getClientSecret(storage, "abc1234", AddressHelpers.parseOrigin("play.example.com")).secret());
		List<ServerListFile.Entry> servers = ServerListFile.read(game.resolve("servers.dat"));
		assertEquals(1, servers.size());
		assertEquals("Pack Server", servers.get(0).name());
		assertEquals("play.example.com:25565", servers.get(0).ip());
	}

	@Test
	void ignoresInstanceRootDropFileAndLeavesMissingOrOriginOnlyFilesAlone() throws Exception {
		Path game = Files.createDirectory(dir.resolve("root-game"));
		Path data = Files.createDirectory(dir.resolve("root-data"));
		ClientStorage storage = TestDataRoot.open(game, data);
		ConnectionJsons.KnownHostsBootstrapFields evil = new ConnectionJsons.KnownHostsBootstrapFields();
		evil.origin = "evil.example.com";
		ConfigTools.writeAtomic(game.resolve("automodpack-bootstrap.json"), evil);
		assertTrue(BootstrapInstaller.importIfPresent(storage, new ClientConfigJsons.ClientConfigFieldsV3()).isEmpty());
		assertTrue(Files.exists(game.resolve("automodpack-bootstrap.json")));
		assertNull(OriginTrustStore.get(storage, AddressHelpers.parseOrigin("evil.example.com")));
		Path originGame = Files.createDirectory(dir.resolve("origin-game"));
		ClientStorage originStorage = TestDataRoot.open(originGame, Files.createDirectory(dir.resolve("origin-data")));
		ConnectionJsons.KnownHostsBootstrapFields origin = new ConnectionJsons.KnownHostsBootstrapFields();
		origin.origin = "play.example.com";
		ConfigTools.writeAtomic(originStorage.bootstrapFile(), origin);
		BootstrapInstaller.Receipt receipt = BootstrapInstaller.importIfPresent(originStorage, new ClientConfigJsons.ClientConfigFieldsV3()).orElseThrow();
		assertFalse(receipt.bootstrap().hasFingerprint());
		assertNull(OriginTrustStore.get(originStorage, AddressHelpers.parseOrigin("play.example.com")));
		assertFalse(Files.exists(originGame.resolve("servers.dat")));
		Path missingGame = Files.createDirectory(dir.resolve("missing-game"));
		ClientStorage missingStorage = TestDataRoot.open(missingGame, Files.createDirectory(dir.resolve("missing-data")));
		assertTrue(BootstrapInstaller.importIfPresent(missingStorage, new ClientConfigJsons.ClientConfigFieldsV3()).isEmpty());
	}

	@Test
	void connectDataRoundTripsAndDropsSentinels() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		config.advertisedEndpointHost = "";
		config.advertisedEndpointPort = -1;
		WireJsons.RouteFields route = WireJsons.RouteFields.fromServerConfig(config);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, route.mode);
		assertNull(route.host);
		assertNull(route.port);
		WireJsons.ConnectDataFields data = new WireJsons.ConnectDataFields("5.0.0-rc.8", "1.21.1", Set.of("fabric"), true, false, route, new Secrets.Secret("tok", 1234L));
		WireJsons.ConnectDataFields parsed = WireJsons.ConnectDataFields.fromJson(data.toJson());
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.v);
		assertEquals("5.0.0-rc.8", parsed.amVersion);
		assertEquals("1.21.1", parsed.mcVersion);
		assertEquals(Set.of("fabric"), parsed.accepts);
		assertTrue(parsed.require);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, parsed.route.mode);
		assertNull(parsed.route.host);
		assertEquals("tok", parsed.secret.secret());
	}

	@Test
	void unknownModeOrAbsenceFailsStrictParsing() {
		assertThrows(ConfigTools.ConfigParseException.class, () -> WireJsons.ConnectDataFields.fromJson("{\"v\":1,\"route\":{\"mode\":\"BOGUS\"}}"));
		assertThrows(ConfigTools.ConfigParseException.class, () -> WireJsons.AdvertiseFields.fromJson("{\"v\":1,\"absence\":\"BOGUS\"}"));
	}

	@Test
	void advertiseRoundTrips() {
		WireJsons.AdvertiseFields ad = new WireJsons.AdvertiseFields();
		ad.amVersion = "5.0.0-rc.8";
		ad.pack = new WireJsons.PackSummaryFields("pack-id", "My Pack", 42, 9999L);
		ad.target = new WireJsons.TargetFields("1.21.1", "fabric", "0.16.10");
		ad.require = true;
		ad.route = new WireJsons.RouteFields(ModpackConnectionMode.HOLEPUNCH, null, null);
		ad.generation = "token-1";
		WireJsons.AdvertiseFields parsed = WireJsons.AdvertiseFields.fromJson(ad.toJson());
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.v);
		assertEquals("pack-id", parsed.pack.id);
		assertEquals(42, parsed.pack.files);
		assertEquals(9999L, parsed.pack.bytes);
		assertEquals("1.21.1", parsed.target.mc);
		assertNull(parsed.absence);
		WireJsons.AdvertiseFields absent = new WireJsons.AdvertiseFields();
		absent.absence = PackAbsence.Kind.NEVER_PUBLISHED;
		assertEquals(PackAbsence.Kind.NEVER_PUBLISHED, WireJsons.AdvertiseFields.fromJson(absent.toJson()).absence);
	}

	private Path server() {
		return dir.resolve("server.toml");
	}

	private List<Path> leftovers(String prefix) throws IOException {
		try (var entries = Files.list(dir)) {
			return entries.filter(path -> path.getFileName().toString().startsWith(prefix)).toList();
		}
	}

	private static ServerConfigFieldsV3 mappedGroup(String members) {
		return HumanConfigMigration.mapServer(JsonParser.parseString("{\"modpack\": {\"General\": {\"main\": {" + members + "}}}}").getAsJsonObject());
	}

	private static GroupSelectionMode selectionOf(ServerConfigFieldsV3 config) {
		return config.modpack.groups.get("main").selection;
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
