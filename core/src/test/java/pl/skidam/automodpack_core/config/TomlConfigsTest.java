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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

/** Canonical TOML generation, reconcile saves, and sparse category and group tables. */

class TomlConfigsTest {

	@TempDir
	Path dir;

	@Test
	void freshGenerationIsCanonicalTomlWithTablesCommentsAndLiteralGlobs() throws IOException {
		ServerConfigFieldsV3 config = TomlConfigs
				.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.startsWith("# "), text);
		for (String table : List.of("[network]", "[secrets]", "[nag]", "[export-http]", "[modpack]", "[groups.main]")) {
			assertTrue(text.contains(table), text);
		}
		assertFalse(text.contains("[groups]\n"), "the section comment must not force an empty header:\n" + text);
		assertTrue(
				text.contains(
						"# Each group maps 1:1 to host-modpack/<id>/. selection: REQUIRED, RECOMMENDED, OPTIONAL, AUTOMATIC.\n[groups.main]"),
				text);
		assertFalse(text.contains("[modpack.groups"), text);
		assertFalse(text.contains("[categories"), text);
		assertTrue(text.contains("from-server = [\"mods/*.jar\", \"kubejs/**\", \"emotes/*\"]"), text);
		assertFalse(
				text.contains("name = \"Core\""),
				"the main group must not ship a name the admin never wrote:\n" + text);
		assertTrue(text.contains("selection = \"REQUIRED\""), text);
		assertTrue(
				text.indexOf("[modpack]") < text.indexOf("[groups.main]")
						&& text.indexOf("[groups.main]") < text.indexOf("[network]"),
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
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		assertArrayEquals(generated, Files.readAllBytes(server()), "an unchanged model rewrites nothing");
		config.bindPort = 25577;
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		byte[] once = Files.readAllBytes(server());
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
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
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("# my server config\r\n"), "banner comment lost:\n" + text);
		assertTrue(text.contains("modpack-host = true # keep this note\r\n"), "trailing comment lost:\n" + text);
		assertTrue(text.contains("bind-port = 25566\r\n"), "value not spliced:\n" + text);
		assertFalse(text.contains("25565"), "old value still present:\n" + text);
	}

	@Test
	void saveEnsuresMissingDeclaredFieldsButDoesNotRestoreDeletedComments() throws IOException {
		Path minimal = dir.resolve("minimal.toml");
		Files.write(
				minimal,
				"modpack-host = false\r\n\r\n[network]\r\nbind-port = 25565\r\n".getBytes(StandardCharsets.UTF_8));
		ServerConfigFieldsV3 config = TomlConfigs.read(minimal, ServerConfigFieldsV3.class).orElseThrow();
		assertTrue(config.advertiseVersionsToSync);
		TomlConfigs.save(minimal, config, ServerConfigFieldsV3.class);
		String text = Files.readString(minimal, StandardCharsets.UTF_8);
		assertTrue(text.contains("advertise-versions-to-sync = true"), text);
		assertTrue(text.contains("# tell clients the pack Minecraft and loader versions"), text);
		assertTrue(text.contains("modpack-host = false"), "existing value disturbed:\n" + text);
		TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String withoutComments = Files.readString(server(), StandardCharsets.UTF_8)
				.replaceAll("(?m)^[ \\t]*# require a login-issued download secret\\R", "")
				.replaceAll("(?m)^[ \\t]*# host-modpack/<id>/ is included in full.*\\R", "");
		Files.writeString(server(), withoutComments, StandardCharsets.UTF_8);
		TomlConfigs.save(
				server(), TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow(),
				ServerConfigFieldsV3.class);
		String after = Files.readString(server(), StandardCharsets.UTF_8);
		assertFalse(after.contains("require a login-issued download secret"), after);
		assertFalse(after.contains("host-modpack/<id>/ is included in full"), after);
		assertTrue(after.contains("validate = true"), after);
		assertTrue(after.contains("from-server ="), after);
	}

	@Test
	void creatingDeclaresMainWhileAReadOfAGroupLessDocumentInventsNone() throws IOException {
		ServerConfigFieldsV3 created = TomlConfigs
				.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertEquals(Set.of("main"), created.modpack.groups.keySet());
		assertTrue(Files.readString(server(), StandardCharsets.UTF_8).contains("[groups.main]"));
		Path other = dir.resolve("group-less.toml");
		Files.writeString(other, "[modpack]\nname = \"x\"\n", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(other, ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("x", config.modpack.name);
		assertTrue(config.modpack.groups.isEmpty(), "the document is authoritative: no [groups] means no groups");
		assertEquals(Set.copyOf(ServerConfigJsons.FACTORY_EXCLUDE), Set.copyOf(config.modpack.exclude));
		assertEquals(Set.copyOf(ServerConfigJsons.FACTORY_EDITABLE), Set.copyOf(config.modpack.editable));
		TomlConfigs.save(other, config, ServerConfigFieldsV3.class);
		assertFalse(
				Files.readString(other, StandardCharsets.UTF_8).contains("[groups.main]"),
				"a save must not add a group nobody declared");
	}

	@Test
	void corruptFileFailsLoudlyWithPositionOnReadAndSave() throws IOException {
		Files.writeString(server(), "modpack-host = true  bind-port = 1\n", StandardCharsets.UTF_8);
		ConfigTools.ConfigParseException readError = assertThrows(
				ConfigTools.ConfigParseException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));
		assertTrue(readError.getMessage().contains("line 1:"), readError.getMessage());
		ConfigTools.ConfigParseException saveError = assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> TomlConfigs.save(server(), new ServerConfigFieldsV3(), ServerConfigFieldsV3.class));
		assertTrue(saveError.getMessage().contains("corrupt"), saveError.getMessage());
	}

	@Test
	void unknownKeysWarnButSurviveSavesAndArrayElementsTheModelDroppedDisappear() throws IOException {
		Files.write(server(), "modpack-host = true\nsome-future-option = true\n".getBytes(StandardCharsets.UTF_8));
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		assertTrue(Files.readString(server(), StandardCharsets.UTF_8).contains("some-future-option = true"));
		Files.writeString(
				server(), "[groups.main]\nfrom-server = ['mods/*.jar', 'kubejs/**']\n", StandardCharsets.UTF_8);
		config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		config.modpack.groups.get("main").fromServer = Set.of("mods/*.jar");
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("mods/*.jar"), "kept rule lost:\n" + text);
		assertFalse(text.contains("kubejs/**"), "removed rule resurrected:\n" + text);
		assertEquals(
				Set.of("mods/*.jar"),
				TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow().modpack.groups
						.get("main").fromServer);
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
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		for (String canonical : List.of(
				"connection-mode = \"HOLEPUNCH\"", "pick = \"AT_MOST_ONE\"", "selection = \"RECOMMENDED\"",
				"auto-exclude-server-side-mods = \"PLATFORMS\"", "auto-exclude-server-side-mods = \"METADATA\"")) {
			assertTrue(text.contains(canonical), text);
		}
		for (String lower : List
				.of("\"holepunch\"", "\"at_most_one\"", "\"recommended\"", "\"platforms\"", "\"metadata\"")) {
			assertFalse(text.contains(lower), text);
		}
	}

	@Test
	void readReturnsANormalizedModelWithoutACallerStep() throws IOException {
		Files.writeString(server(), """
				[modpack]
				exclude = ["/logs/*.log", "!/logs/keep.log"]
				[groups.main]
				from-server = ["/mods/*.jar", "/automodpack/host-modpack/main/extra", "!kubejs/server_scripts/**"]
				exclude = ["/automodpack/host-modpack/main/secret.bin", "/automodpack/host-modpack/other/**"]
				""", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(List.of("logs/*.log", "!logs/keep.log"), List.copyOf(config.modpack.exclude));
		assertEquals(
				List.of("mods/*.jar", "!kubejs/server_scripts/**"),
				List.copyOf(config.modpack.groups.get("main").fromServer),
				"own-group rules are redundant and are dropped by read");
		assertEquals(
				List.of("secret.bin", "automodpack/host-modpack/other/**"),
				List.copyOf(config.modpack.groups.get("main").exclude));
		assertEquals(ModpackConnectionMode.HOLEPUNCH, config.connectionMode);
		assertEquals(ServerSideModExclusion.METADATA, config.modpack.autoExcludeServerSideMods);
	}

	@Test
	void readNormalizesEveryRuleListWithoutDroppingNegations() throws IOException {
		Files.writeString(
				server(),
				"""
						[modpack]
						exclude = ["/logs/*.log", "!/logs/keep.log"]
						editable = ["//options.txt", "!/config/locked.json"]
						[groups.main]
						from-server = ["/mods/*.jar", "/automodpack/host-modpack/main/extra", "!kubejs/server_scripts/**", "!/kubejs/assets/**"]
						exclude = ["/automodpack/host-modpack/main/secret.bin", "!/automodpack/host-modpack/main/keep.bin"]
						editable = ["//config/**"]
						""",
				StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(List.of("logs/*.log", "!logs/keep.log"), List.copyOf(config.modpack.exclude));
		assertEquals(List.of("options.txt", "!config/locked.json"), List.copyOf(config.modpack.editable));
		assertEquals(
				List.of("mods/*.jar", "!kubejs/server_scripts/**", "!kubejs/assets/**"),
				List.copyOf(config.modpack.groups.get("main").fromServer));
		assertEquals(List.of("secret.bin", "!keep.bin"), List.copyOf(config.modpack.groups.get("main").exclude));
		assertEquals(List.of("config/**"), List.copyOf(config.modpack.groups.get("main").editable));
	}

	@Test
	void readNormalizesEndpointPathsHidesDocumentsPathByDefaultAndRejectsTraversal() throws IOException {
		TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		String fresh = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(fresh.contains("advertised-path = \"\""), fresh);
		assertFalse(fresh.contains("advertised-documents-path"), "documents path stays hidden on fresh server.toml");

		Files.writeString(server(), """
				[network]
				connection-mode = "HTTP"
				advertised-path = "my-pack/"
				advertised-documents-path = "v/1.4.0-12/"
				""", StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals("/my-pack", config.advertisedEndpointPath);
		assertEquals("/v/1.4.0-12", config.advertisedDocumentsPath);

		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String saved = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(saved.contains("advertised-path = \"/my-pack\""), saved);
		assertTrue(saved.contains("advertised-documents-path = \"/v/1.4.0-12\""), saved);

		Files.writeString(server(), """
				[network]
				advertised-path = "../escape"
				""", StandardCharsets.UTF_8);
		assertThrows(
				ConfigTools.ConfigParseException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));

		Files.writeString(server(), """
				[network]
				advertised-documents-path = "../escape"
				""", StandardCharsets.UTF_8);
		assertThrows(
				ConfigTools.ConfigParseException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));
	}

	@Test
	void readDropsWholeDirectoryOwnGroupRulesAndKeepsForeignGroupsVerbatim() throws IOException {
		Files.writeString(
				server(),
				"""
						[groups.main]
						from-server = ["automodpack/host-modpack/main/extra", "!automodpack/host-modpack/main/skip/**"]
						exclude = ["automodpack/host-modpack/main/**", "automodpack/host-modpack/other/**", "/automodpack/host-modpack/main", "automodpack/host-modpack/main/**/**", "automodpack/host-modpack/main/**/*"]
						""",
				StandardCharsets.UTF_8);
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(
				List.of(), List.copyOf(config.modpack.groups.get("main").fromServer),
				"own-group synced rules are redundant: the directory is included in full");
		assertEquals(
				List.of("automodpack/host-modpack/other/**"), List.copyOf(config.modpack.groups.get("main").exclude),
				"only whole-directory remainders collapse; a foreign group stays verbatim");
	}

	@Test
	void saveRejectsNullCategoryAndGroupDeclarations() {
		ServerConfigFieldsV3 nullCategory = new ServerConfigFieldsV3();
		nullCategory.modpack.categories = new LinkedHashMap<>();
		nullCategory.modpack.categories.put("broken", null);
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> TomlConfigs.save(dir.resolve("null-category.toml"), nullCategory, ServerConfigFieldsV3.class));
		ServerConfigFieldsV3 nullGroup = new ServerConfigFieldsV3();
		Map<String, ServerConfigJsons.GroupDeclaration> groups = new LinkedHashMap<>();
		groups.put("main", null);
		nullGroup.modpack.groups = groups;
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> TomlConfigs.save(dir.resolve("null-group.toml"), nullGroup, ServerConfigFieldsV3.class));
	}

	@Test
	void unknownHumanEnumFailsLoudly() throws IOException {
		Files.writeString(server(), "[network]\nconnection-mode = \"holepunchs\"\n", StandardCharsets.UTF_8);
		ConfigTools.ConfigParseException error = assertThrows(
				ConfigTools.ConfigParseException.class, () -> TomlConfigs.read(server(), ServerConfigFieldsV3.class));
		assertTrue(error.getMessage().contains("holepunchs"), error.getMessage());
	}

	@Test
	void categoryAndGroupTablesRoundTripSparselyAndConflictsStayOmittedWhenEmpty() throws IOException {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		CategoryFields shaders = new CategoryFields();
		shaders.name = "Shaders";
		shaders.pick = CategoryPickMode.AT_MOST_ONE;
		config.modpack.categories.put("shaders", shaders);
		ServerConfigJsons.GroupDeclaration bsl = new ServerConfigJsons.GroupDeclaration();
		bsl.name = "BSL Shaders";
		bsl.category = "shaders";
		bsl.selection = GroupSelectionMode.RECOMMENDED;
		bsl.conflicts = Set.of("zoom");
		config.modpack.groups.put("bsl", bsl);
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String text = Files.readString(server(), StandardCharsets.UTF_8);
		assertTrue(text.contains("[categories.shaders]"), text);
		assertTrue(text.contains("[groups.bsl]"), text);
		assertTrue(text.contains("conflicts = [\"zoom\"]"), text);
		assertFalse(
				text.contains("[groups.bsl]\nname = \"BSL Shaders\"\ndescription"),
				"blank description should stay omitted sparsely:\n" + text);
		assertFalse(
				text.contains("[groups.main]\nselection = \"REQUIRED\"\nconflicts"),
				"an empty conflict list must stay omitted:\n" + text);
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
		assertEquals(
				GroupSelectionMode.REQUIRED, reread.modpack.groups.get("main").selection,
				"existing main must not be overwritten");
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
		CategoryFields lighting = new CategoryFields();
		lighting.name = "Lighting";
		lighting.pick = CategoryPickMode.EXACTLY_ONE;
		config.modpack.categories.put("lighting", lighting);
		ServerConfigJsons.GroupDeclaration iris = new ServerConfigJsons.GroupDeclaration();
		iris.name = "Iris";
		iris.category = "shaders";
		iris.selection = GroupSelectionMode.RECOMMENDED;
		config.modpack.groups.put("iris", iris);
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		String after = Files.readString(server(), StandardCharsets.UTF_8);
		for (String kept : List.of(
				"# keep banner", "name = \"Shaders\" # keep category note",
				"selection = \"REQUIRED\" # keep group note", "[categories.lighting]", "[groups.iris]")) {
			assertTrue(after.contains(kept), after);
		}
		assertFalse(after.contains("[categories.obsolete]"), after);
		assertFalse(after.contains("[groups.legacy]"), after);
		reread = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertEquals(CategoryPickMode.EXACTLY_ONE, reread.modpack.categories.get("lighting").pick);
		assertEquals(GroupSelectionMode.RECOMMENDED, reread.modpack.groups.get("iris").selection);
	}

	@Test
	void forceUpdateByRejoinStaysOutOfTheGeneratedFileButIsReadAndKeptWhenSet() throws IOException {
		TomlConfigs.readOrCreate(server(), ServerConfigFieldsV3.class, ServerConfigFieldsV3::new);
		assertFalse(Files.readString(server()).contains("force-update-by-rejoin"), "the hidden key is never generated");
		ServerConfigFieldsV3 config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertFalse(config.forceUpdateByRejoin);

		Files.writeString(server(), "force-update-by-rejoin = true\n" + Files.readString(server()));
		config = TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow();
		assertTrue(config.forceUpdateByRejoin);

		config.forceUpdateByRejoin = false;
		TomlConfigs.save(server(), config, ServerConfigFieldsV3.class);
		assertTrue(Files.readString(server()).contains("force-update-by-rejoin = false"), "an admin's key stays put");
		assertFalse(TomlConfigs.read(server(), ServerConfigFieldsV3.class).orElseThrow().forceUpdateByRejoin);
	}

	private Path server() {
		return dir.resolve("server.toml");
	}
}
