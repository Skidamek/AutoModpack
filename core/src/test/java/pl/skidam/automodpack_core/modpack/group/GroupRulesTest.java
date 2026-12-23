package pl.skidam.automodpack_core.modpack.group;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.host.HostRole;
import pl.skidam.automodpack_core.host.HostSource;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.SelectedTreeComposer;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackContentType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;

/** Group catalogue rules: validation, selection resolution, composition, path policy, persistence, and host-source choice. */

class GroupRulesTest {

	private static final String HASH_A = "86f7e437faa5a7fce15d1ddcb9eaeaea377667b8";

	private static final String HASH_B = "e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98";

	@TempDir
	Path temporaryDirectory;

	@Test
	void mergedFilesArePublishedWhereOlderClientsCannotTakeThemForWholeFiles() {
		GroupManifest manifest = new GroupManifest(
				"abc1234", "Pack", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(),
				Map.of(
						"main",
						new GroupManifest.Group(
								"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(),
								new TreeMap<>(
										Map.of(
												"config/whole.toml",
												new GroupManifest.GroupFile(3, false, HASH_A, null), "options.txt",
												new GroupManifest.GroupFile(5, true, true, HASH_B, null))))));
		ModpackJsons.CompleteModpackContentFields fields = ConfigTools.COMPACT.fromJson(
				ConfigTools.COMPACT.toJson(manifest.toFields()), ModpackJsons.CompleteModpackContentFields.class);
		assertEquals(manifest, GroupManifestValidator.validate(fields));

		// 5.0.0-rc.10 reads only "files" and compares the content token of what it read with the published one
		var group = fields.groups.get("main");
		var merges = group.merges;
		group.merges = null;
		assertEquals(Set.of("config/whole.toml"), group.files.keySet());
		assertNotEquals(
				ContentTree.fromManifest(manifest).token(),
				ContentTree.fromManifest(GroupManifestValidator.validate(fields)).token());
		assertFalse(ConfigTools.COMPACT.toJson(fields).contains("merges"), "a pack without them stays as it was");

		group.merges = merges;
		group.files.putAll(merges);
		assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(fields));
	}

	record Rejection(String name, Consumer<ModpackJsons.CompleteModpackContentFields> mutate, String message) {}

	static Stream<Rejection> rejections() {
		return Stream.of(new Rejection("missing selection mode", fields -> {
			var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.files = Map.of("mods/example.jar", file("a"));
			fields.groups = groups("main", group);
		}, "missing its selection mode"), new Rejection("empty category", fields -> {
			fields.categories = categories("empty", category("Empty", CategoryPickMode.ANY));
			fields.groups = groups("main", group(file("a")));
		}, "has no groups"), new Rejection("unknown group category", fields -> {
			var group = group(file("a"));
			group.category = "missing";
			fields.groups = groups("main", group);
		}, "references unknown category"), new Rejection("required group in exclusive category", fields -> {
			fields.categories = categories("shaders", category("Shaders", CategoryPickMode.AT_MOST_ONE));
			var group = group(file("a"));
			group.category = "shaders";
			group.selection = GroupSelectionMode.REQUIRED;
			fields.groups = groups("shader-a", group);
		}, "cannot use selection REQUIRED"), new Rejection("automatic group in exclusive category", fields -> {
			fields.categories = categories("shaders", category("Shaders", CategoryPickMode.AT_MOST_ONE));
			var group = group(file("a"));
			group.category = "shaders";
			group.selection = GroupSelectionMode.AUTOMATIC;
			fields.groups = groups("shader-a", group);
		}, "cannot use selection AUTOMATIC"),
				new Rejection(
						"different co-selectable variants",
						fields -> fields.groups = groups("main", group(file("a")), "visuals", group(file("b"))),
						"differs between co-selectable groups"),
				new Rejection("conflicting recommended defaults", fields -> {
					fields.categories = categories("shaders", category("Shaders", CategoryPickMode.AT_MOST_ONE));
					var first = group(file("a"));
					first.category = "shaders";
					first.selection = GroupSelectionMode.RECOMMENDED;
					var second = group(file("b"));
					second.category = "shaders";
					second.selection = GroupSelectionMode.RECOMMENDED;
					fields.groups = groups("first", first, "second", second);
				}, "multiple RECOMMENDED defaults"), new Rejection("automatic different file via activator", fields -> {
					var auto = group(file("a"));
					auto.selection = GroupSelectionMode.AUTOMATIC;
					var consumer = group(file("b"));
					consumer.requires = Set.of("auto");
					fields.groups = groups("auto", auto, "consumer", consumer);
				}, "differs between co-selectable groups"),
				new Rejection("required mutual conflict through exclusive category", fields -> {
					fields.categories = categories("mode", category("Mode", CategoryPickMode.EXACTLY_ONE));
					var main = group(file("a"));
					main.selection = GroupSelectionMode.REQUIRED;
					var modeA = group(file("a"));
					modeA.category = "mode";
					modeA.selection = GroupSelectionMode.RECOMMENDED;
					var modeB = group(file("b"));
					modeB.category = "mode";
					modeB.selection = GroupSelectionMode.OPTIONAL;
					main.requires = Set.of("mode-a", "mode-b");
					fields.groups = groups("main", main, "mode-a", modeA, "mode-b", modeB);
				}, null), new Rejection("required group blocked by unavailable dependency", fields -> {
					var dependency = group(file("a"));
					dependency.compatiblePlatforms = Set.of("windows");
					var required = group(file("a"));
					required.selection = GroupSelectionMode.REQUIRED;
					required.requires = Set.of("dependency");
					fields.groups = groups("dependency", dependency, "required", required);
				}, "requires incompatible groups"), new Rejection("absolute path", fields -> {
					var group = group(file("a"));
					group.files = Map.of("C:/escape.jar", file("a"));
					fields.groups = groups("main", group);
				}, "Unsafe logical path"), new Rejection("drive-qualified path", fields -> {
					var group = group(file("a"));
					group.files = Map.of("C:escape.jar", file("a"));
					fields.groups = groups("main", group);
				}, "Unsafe logical path"), new Rejection("reserved metadata path in any case", fields -> {
					var group = group(file("a"));
					group.files = Map.of("AUTOMODPACK-CONTENT.JSON", file("a"));
					fields.groups = groups("main", group);
				}, "reserves AutoModpack metadata path"), new Rejection("unknown dependency", fields -> {
					var group = group(file("a"));
					group.requires = Set.of("missing");
					fields.groups = groups("main", group);
				}, "requires missing group 'missing'"), new Rejection("unsafe path", fields -> {
					var group = group(file("a"));
					group.files = Map.of("../escape", file("a"));
					fields.groups = groups("main", group);
				}, "Unsafe logical path"),
				new Rejection(
						"live basename collision",
						fields -> fields.groups = groups(
								"main", groupAt("mods/main.jar", fileOfType("mod")), "visuals",
								groupAt("mods/nested/main.jar", fileOfType("mod"))),
						"share a basename in the live mods directory"),
				new Rejection("file-directory conflict in one group", fields -> {
					var group = group(fileOfType("mod"));
					group.files = Map.of("outside", fileOfType("mod"), "outside/nested.jar", fileOfType("mod"));
					fields.groups = groups("main", group);
				}, "cannot be an ancestor"),
				new Rejection(
						"co-selectable file-directory conflict",
						fields -> fields.groups = groups(
								"main", groupAt("outside", fileOfType("mod")), "visuals",
								groupAt("outside/nested.jar", fileOfType("mod"))),
						"cannot be an ancestor"),
				new Rejection("windows illegal and reserved components", fields -> {
					var group = group(file("a"));
					group.compatiblePlatforms = Set.of("windows");
					group.files = Map.of("mods/CON.txt", file("a"), "config/bad?.json", file("a"));
					fields.groups = groups("main", group);
				}, null), new Rejection("different content in an ANY category", fields -> {
					fields.categories = categories("bundle", category("Bundle", CategoryPickMode.ANY));
					var first = group(file("a"));
					first.category = "bundle";
					var second = group(file("b"));
					second.category = "bundle";
					fields.groups = groups("first", first, "second", second);
				}, "differs between co-selectable groups"), new Rejection("self conflict", fields -> {
					var group = group(file("a"));
					group.conflicts = Set.of("main");
					fields.groups = groups("main", group);
				}, "cannot conflict with itself"), new Rejection("unknown conflict target", fields -> {
					var group = group(file("a"));
					group.conflicts = Set.of("missing");
					fields.groups = groups("main", group);
				}, "conflicts with missing group 'missing'"),
				new Rejection("two conflicting recommended defaults", fields -> {
					var first = group(file("a"));
					first.selection = GroupSelectionMode.RECOMMENDED;
					first.conflicts = Set.of("second");
					var second = groupAt("mods/second.jar", file("b"));
					second.selection = GroupSelectionMode.RECOMMENDED;
					fields.groups = groups("first", first, "second", second);
				}, null), new Rejection("declared-only platform impossible requirement", fields -> {
					var app = group(file("a"));
					app.selection = GroupSelectionMode.REQUIRED;
					app.compatiblePlatforms = Set.of("android");
					app.requires = Set.of("win-lib");
					var winLib = group(file("a"));
					winLib.compatiblePlatforms = Set.of("windows");
					fields.groups = groups("app", app, "win-lib", winLib);
				}, "android"), new Rejection("blank platform name", fields -> {
					var group = group(file("a"));
					group.compatiblePlatforms = Set.of("   ");
					fields.groups = groups("main", group);
				}, null));
	}

	@ParameterizedTest(name = "rejects {0}")
	@MethodSource("rejections")
	void validatorRejects(Rejection rejection) {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		rejection.mutate().accept(fields);
		GroupValidationException failure = assertThrows(
				GroupValidationException.class, () -> GroupManifestValidator.validate(fields), rejection.name());
		if (rejection.message() != null) {
			assertTrue(failure.getMessage().contains(rejection.message()), failure.getMessage());
		}
	}

	static Stream<String> badIdentifiers() {
		return Stream.of("", "   ", "Main", "padded ", "my.group", "../bad", "con", "nul", "com1", "x".repeat(65));
	}

	@ParameterizedTest(name = "rejects identifier [{0}]")
	@MethodSource("badIdentifiers")
	void validatorRejectsInvalidGroupAndCategoryIdentifiers(String bad) {
		ModpackJsons.CompleteModpackContentFields badGroup = catalogue();
		badGroup.groups = groups(bad, group(file("a")));
		assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(badGroup), "group:" + bad);
		ModpackJsons.CompleteModpackContentFields badCategory = catalogue();
		badCategory.categories = categories(bad, category("Bad", CategoryPickMode.ANY));
		var group = group(file("a"));
		group.category = bad;
		badCategory.groups = groups("main", group);
		assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(badCategory), "cat:" + bad);
	}

	@Test
	void validatorRejectsReservedRootsAndLiveRootSpellings() {
		for (String path : List.of("saves/world.dat", "logs/latest.log", "screenshots/image.png")) {
			ModpackJsons.CompleteModpackContentFields fields = catalogue();
			fields.groups = groups("main", groupAt(path, fileOfType("other")));
			assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(fields), path);
		}
		for (String path : List.of(
				"mods", "config", "shaderpacks", "resourcepacks", "MODS/example.jar", "Config/example.jar",
				"ShaderPacks/example.jar", "ResourcePacks/example.jar")) {
			ModpackJsons.CompleteModpackContentFields fields = catalogue();
			fields.groups = groups("main", groupAt(path, fileOfType("mod")));
			assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(fields), path);
		}
	}

	@ParameterizedTest(name = "accepts {0}")
	@MethodSource("acceptances")
	void validatorAccepts(String name, Consumer<ModpackJsons.CompleteModpackContentFields> mutate) {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		mutate.accept(fields);
		assertDoesNotThrow(() -> GroupManifestValidator.validate(fields), name);
	}

	static Stream<Arguments> acceptances() {
		return Stream.of(
				Arguments.of(
						"different exclusive variants",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							fields.categories = categories(
									"shaders", category("Shaders", CategoryPickMode.AT_MOST_ONE));
							var first = group(file("a"));
							first.category = "shaders";
							var second = group(file("b"));
							second.category = "shaders";
							fields.groups = groups("first", first, "second", second);
						}),
				Arguments.of(
						"optional requiring a non-default exclusive member",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							fields.categories = categories(
									"shaders", category("Shaders", CategoryPickMode.EXACTLY_ONE));
							var bsl = group(file("a"));
							bsl.category = "shaders";
							bsl.selection = GroupSelectionMode.RECOMMENDED;
							var comp = group(file("b"));
							comp.category = "shaders";
							comp.selection = GroupSelectionMode.OPTIONAL;
							var addon = group(file("b"));
							addon.requires = Set.of("comp");
							fields.groups = groups("bsl", bsl, "comp", comp, "addon", addon);
						}),
				Arguments.of(
						"optional blocked by an unavailable dependency",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							var dependency = group(file("a"));
							dependency.compatiblePlatforms = Set.of("windows");
							var optional = group(file("a"));
							optional.requires = Set.of("dependency");
							fields.groups = groups("dependency", dependency, "optional", optional);
						}),
				Arguments.of(
						"same basename outside the live mods directory",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> fields.groups = groups(
								"main", groupAt("mods/main.jar", fileOfType("mod")), "resourcepack",
								groupAt("resourcepacks/main.jar", fileOfType("mod")), "shaderpack",
								groupAt("shaderpacks/main.jar", fileOfType("mod")))),
				Arguments.of(
						"file-directory paths in exclusive groups",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							fields.categories = categories("pair", category("Pair", CategoryPickMode.AT_MOST_ONE));
							var first = groupAt("outside", fileOfType("mod"));
							first.category = "pair";
							var second = groupAt("outside/nested.jar", fileOfType("mod"));
							second.category = "pair";
							fields.groups = groups("first", first, "second", second);
						}),
				Arguments.of(
						"dependency crossing back into an exclusive category",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							fields.categories = categories("mode", category("Mode", CategoryPickMode.EXACTLY_ONE));
							var first = group(file("a"));
							first.category = "mode";
							first.selection = GroupSelectionMode.RECOMMENDED;
							var second = group(file("a"));
							second.category = "mode";
							second.selection = GroupSelectionMode.OPTIONAL;
							var wrapper = group(file("a"));
							wrapper.requires = Set.of("second");
							fields.groups = groups("first", first, "second", second, "wrapper", wrapper);
						}),
				Arguments.of(
						"overlapping files between conflicting groups",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							var first = group(file("a"));
							first.conflicts = Set.of("second");
							fields.groups = groups("first", first, "second", group(file("b")));
						}),
				Arguments.of(
						"optional conflicting with a recommended default",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							var recommended = group(file("a"));
							recommended.selection = GroupSelectionMode.RECOMMENDED;
							var optional = groupAt("mods/optional.jar", file("b"));
							optional.conflicts = Set.of("recommended");
							fields.groups = groups("recommended", recommended, "optional", optional);
						}),
				Arguments.of(
						"optional whose automatic dependency conflicts",
						(Consumer<ModpackJsons.CompleteModpackContentFields>) fields -> {
							var core = groupAt("mods/core.jar", file("a"));
							core.selection = GroupSelectionMode.REQUIRED;
							var engine = groupAt("mods/engine.jar", file("a"));
							engine.selection = GroupSelectionMode.AUTOMATIC;
							var recommended = groupAt("mods/recommended.jar", file("a"));
							recommended.selection = GroupSelectionMode.RECOMMENDED;
							recommended.conflicts = Set.of("engine");
							var optional = groupAt("mods/optional.jar", file("b"));
							optional.selection = GroupSelectionMode.OPTIONAL;
							optional.requires = Set.of("engine");
							fields.groups = groups(
									"main", core, "engine", engine, "recommended", recommended, "optional", optional);
						}));
	}

	@Test
	void validatorAcceptsOnlyModFilesAtNonReservedPathsAndGenericFilesInsideMods() {
		for (String path : List.of(
				"mods/example.jar", "resourcepacks/example.jar", "shaderpacks/example.jar", "config/example.jar",
				"outside/example.jar")) {
			ModpackJsons.CompleteModpackContentFields fields = catalogue();
			fields.groups = groups("main", groupAt(path, fileOfType("mod")));
			assertDoesNotThrow(() -> GroupManifestValidator.validate(fields), path);
		}
		ModpackJsons.CompleteModpackContentFields generic = catalogue();
		generic.groups = groups("main", groupAt("mods/README.txt", fileOfType("other")));
		assertDoesNotThrow(() -> GroupManifestValidator.validate(generic));
	}

	@Test
	void validatorKeepsDeclarationOrderThroughValidateSerializeAndParse() {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		fields.categories = categories(
				"visuals", category("Visuals", CategoryPickMode.ANY), "extras",
				category("Extras", CategoryPickMode.ANY));
		var z = group(file("a"));
		z.category = "visuals";
		var a = group(file("a"));
		a.category = "visuals";
		var main = group(file("a"));
		main.category = "extras";
		fields.groups = groups("z-shaders", z, "a-packs", a, "main", main);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		assertEquals(List.of("visuals", "extras"), new ArrayList<>(manifest.categories().keySet()));
		assertEquals(List.of("z-shaders", "a-packs", "main"), new ArrayList<>(manifest.groups().keySet()));
		var roundTripped = GroupManifestValidator.validate(manifest.toFields()).toFields();
		assertEquals(List.of("visuals", "extras"), new ArrayList<>(roundTripped.categories.keySet()));
		assertEquals(List.of("z-shaders", "a-packs", "main"), new ArrayList<>(roundTripped.groups.keySet()));
		var parsed = ConfigTools
				.parse(ConfigTools.GSON.toJson(fields), ModpackJsons.CompleteModpackContentFields.class);
		assertEquals(List.of("z-shaders", "a-packs", "main"), new ArrayList<>(parsed.groups.keySet()));
	}

	@Test
	void validatorCarriesCategoryAndPlatformMetadataAndIsDeterministic() {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		fields.categories = categories("visuals", category("Visuals", CategoryPickMode.AT_MOST_ONE));
		var main = group(file("a"));
		main.category = "visuals";
		main.compatiblePlatforms = Set.of("Android");
		fields.groups = groups("main", main);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		assertEquals("visuals", manifest.groups().get("main").category());
		assertEquals("Visuals", manifest.categoryDisplayName("visuals"));
		assertTrue(manifest.groups().get("main").supports(ClientPlatform.parse("android")));
		assertFalse(manifest.groups().get("main").supports(ClientPlatform.LINUX));
		assertEquals(manifest, GroupManifestValidator.validate(fields));
		assertEquals(manifest.groups(), GroupManifestValidator.validateForPublish(fields).groups());
		ModpackJsons.CompleteModpackContentFields uncategorized = catalogue();
		uncategorized.groups = groups("main", group(file("a")));
		assertEquals("", GroupManifestValidator.validate(uncategorized).groups().get("main").category());
	}

	@Test
	void validatorAcceptsIdenticalSharedFilesAndPreservesDeclarationOrder() {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		fields.groups = groups("visuals", group(file("a")), "main", group(file("a")));
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		assertEquals(List.of("visuals", "main"), new ArrayList<>(manifest.groups().keySet()));
		assertEquals(
				ConfigTools.GSON.toJson(manifest.toFields()),
				ConfigTools.GSON.toJson(GroupManifestValidator.validate(manifest.toFields()).toFields()));
	}

	@Test
	void validatorAcceptsAGroupWithALeftoverTypeField() {
		var file = ConfigTools.GSON.fromJson(
				"{\"size\":\"1\",\"type\":\"other\",\"editable\":false,\"sha1\":\"" + HASH_A + "\"}",
				ModpackJsons.CompleteModpackContentFields.GroupFileFields.class);
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		fields.groups = groups("main", groupAt("mods/example.jar", file));
		assertDoesNotThrow(() -> GroupManifestValidator.validate(fields));
	}

	@Test
	void validatorAcceptsWindowsCaseAliasOnlyForLinuxAndRefusesBroaderCaseFoldOnPublish() {
		ModpackJsons.CompleteModpackContentFields windows = catalogue();
		var windowsGroup = group(file("a"));
		windowsGroup.compatiblePlatforms = Set.of("windows");
		windowsGroup.files = Map.of("mods/A.jar", file("a"), "mods/a.jar", file("a"));
		windows.groups = groups("main", windowsGroup);
		assertThrows(GroupValidationException.class, () -> GroupManifestValidator.validate(windows));
		ModpackJsons.CompleteModpackContentFields linux = catalogue();
		var linuxGroup = group(file("a"));
		linuxGroup.compatiblePlatforms = Set.of("linux");
		linuxGroup.files = Map.of("mods/A.jar", file("a"), "mods/a.jar", file("a"));
		linux.groups = groups("main", linuxGroup);
		assertDoesNotThrow(() -> GroupManifestValidator.validate(linux));
		ModpackJsons.CompleteModpackContentFields published = catalogue();
		var publishGroup = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		publishGroup.selection = GroupSelectionMode.REQUIRED;
		publishGroup.files = Map
				.of("config/stra\u00DFe.toml", fileOfType("config"), "config/strasse.toml", fileOfType("config"));
		published.groups = groups("main", publishGroup);
		GroupManifestValidator.validate(published);
		GroupValidationException failure = assertThrows(
				GroupValidationException.class, () -> GroupManifestValidator.validateForPublish(published));
		assertTrue(
				failure.getMessage().contains("config/stra\u00DFe.toml")
						&& failure.getMessage().contains("config/strasse.toml")
						&& failure.getMessage().contains("case-insensitive filesystems would make them one file"),
				failure.getMessage());
	}

	@Test
	void validatorRefusesPublishingIntoCrashReportsWhileAnOldPackStillLoads() {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				"crash-reports/old.txt",
				new ModpackJsons.CompleteModpackContentFields.GroupFileFields("4", false, "1".repeat(40), "0"));
		fields.groups = Map.of("main", group);
		GroupValidationException refused = assertThrows(
				GroupValidationException.class, () -> GroupManifestValidator.validateForPublish(fields));
		assertTrue(refused.getMessage().contains("crash-reports/old.txt"));
		assertEquals(
				4L,
				GroupManifestValidator.validate(fields)
						.groups()
						.get("main")
						.files()
						.get("crash-reports/old.txt")
						.size());
	}

	@Test
	void validatorReportsEveryAncestorConflictOfANestedAndAliasedCatalogue() {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		fields.categories = categories("pair", category("Pair", CategoryPickMode.AT_MOST_ONE));
		var trunk = group(fileOfType("mod"));
		trunk.compatiblePlatforms = Set.of("linux");
		trunk.files = Map.of(
				"outside/t", fileOfType("mod"), "outside/t/u", fileOfType("mod"), "outside/t/u/v.jar",
				fileOfType("mod"));
		var fork1 = groupAt("outside/k", fileOfType("mod"));
		fork1.compatiblePlatforms = Set.of("linux");
		var fork2 = groupAt("outside/k", fileOfType("mod"));
		fork2.compatiblePlatforms = Set.of("linux");
		var fork3 = groupAt("outside/k/z.jar", fileOfType("mod"));
		fork3.compatiblePlatforms = Set.of("linux");
		var exclusive = groupAt("outside/e", fileOfType("mod"));
		exclusive.category = "pair";
		exclusive.compatiblePlatforms = Set.of("linux");
		var leaf = groupAt("outside/e/f.jar", fileOfType("mod"));
		leaf.category = "pair";
		leaf.compatiblePlatforms = Set.of("linux");
		fields.groups = groups(
				"trunk", trunk, "fork1", fork1, "fork2", fork2, "fork3", fork3, "exclusive", exclusive, "leaf", leaf);
		GroupValidationException failure = assertThrows(
				GroupValidationException.class, () -> GroupManifestValidator.validate(fields));
		assertEquals(
				List.of(
						"linux: file path 'outside/k' cannot be an ancestor of 'outside/k/z.jar' in co-selectable groups 'fork1' and 'fork3'",
						"linux: file path 'outside/k' cannot be an ancestor of 'outside/k/z.jar' in co-selectable groups 'fork2' and 'fork3'",
						"linux: file path 'outside/t' cannot be an ancestor of 'outside/t/u' in group 'trunk'",
						"linux: file path 'outside/t' cannot be an ancestor of 'outside/t/u/v.jar' in group 'trunk'",
						"linux: file path 'outside/t/u' cannot be an ancestor of 'outside/t/u/v.jar' in group 'trunk'"),
				failure.errors());
	}

	@Test
	void validatorAcceptsAnOsScopedRequiredGroupOnEveryCoveredPlatform() {
		ModpackJsons.CompleteModpackContentFields fields = catalogue();
		var winCore = groupAt("mods/win-core.jar", file("b"));
		winCore.selection = GroupSelectionMode.REQUIRED;
		winCore.compatiblePlatforms = Set.of("windows");
		winCore.requires = Set.of("win-lib");
		var winLib = groupAt("mods/win-lib.jar", file("c"));
		winLib.compatiblePlatforms = Set.of("windows");
		fields.groups = groups("main", group(file("a")), "win-core", winCore, "win-lib", winLib);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		assertTrue(manifest.groups().get("win-core").supports(ClientPlatform.WINDOWS));
		assertFalse(manifest.groups().get("win-core").supports(ClientPlatform.LINUX));
	}

	@Test
	void recommendedArrivesSelectedAndRespectsAnExplicitOptOutAcrossEvolution() {
		GroupManifest manifest = manifest(
				Map.of(),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "default",
						group(GroupSelectionMode.RECOMMENDED, Set.of()), "optional",
						group(GroupSelectionMode.OPTIONAL, Set.of())));
		ResolvedSelection defaults = GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX);
		assertEquals(Set.of("main", "default"), defaults.selectedGroups());
		assertEquals(
				Set.of("main", "default"),
				GroupSelectionResolver.resolve(manifest, SelectionIntent.DEFAULTS, ClientPlatform.LINUX)
						.selectedGroups());
		GroupSelectionResolver.SelectionUpdate optedOut = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.DEFAULTS, "default", ClientPlatform.LINUX);
		assertEquals("", optedOut.error());
		assertEquals(Set.of("default"), optedOut.intent().disabled());
		assertEquals(Set.of("main"), optedOut.resolution().selectedGroups());
		GroupManifest evolved = manifest(
				Map.of(),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "default",
						group(GroupSelectionMode.RECOMMENDED, Set.of()), "new-rec",
						group(GroupSelectionMode.RECOMMENDED, Set.of())));
		assertEquals(
				Set.of("main", "new-rec"),
				GroupSelectionResolver.resolve(evolved, optedOut.intent(), ClientPlatform.LINUX).selectedGroups());
	}

	@Test
	void unavailableSavedEnablesAreReportedBlocksClearableAndNeverFatal() {
		GroupManifest.Group windows = new GroupManifest.Group(
				"Windows", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(ClientPlatform.WINDOWS),
				new TreeMap<>());
		GroupManifest.Group dependency = new GroupManifest.Group(
				"Dependency", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(ClientPlatform.WINDOWS),
				new TreeMap<>());
		GroupManifest.Group feature = new GroupManifest.Group(
				"Feature", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(Set.of("dependency")), Set.of(),
				new TreeMap<>());
		GroupManifest manifest = manifest(
				Map.of(), Map.of("windows", windows, "dependency", dependency, "feature", feature));
		ResolvedSelection platform = GroupSelectionResolver
				.resolve(manifest, SelectionIntent.ofEnabled(Set.of("windows")), ClientPlatform.LINUX);
		assertEquals(
				Set.of(), platform.selectedGroups(), "the pick cannot install here, so the projection leaves it out");
		assertEquals(Set.of("windows"), platform.requestedUnavailableGroups());
		assertEquals(Set.of("windows", "dependency"), platform.unavailableGroups());
		assertFalse(
				GroupSelectionResolver.toggleGroup(manifest, SelectionIntent.DEFAULTS, "windows", ClientPlatform.LINUX)
						.error()
						.isEmpty());
		ResolvedSelection blocked = GroupSelectionResolver
				.resolve(manifest, SelectionIntent.ofEnabled(Set.of("feature")), ClientPlatform.LINUX);
		assertEquals(Set.of(), blocked.selectedGroups());
		assertEquals(Set.of("feature"), blocked.requestedUnavailableGroups());
		assertEquals(GroupSelection.Status.BLOCKED, blocked.resolution("feature").status());
		assertEquals(Set.of("dependency"), blocked.resolution("feature").relatedGroups());
		GroupSelectionResolver.SelectionUpdate refused = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.DEFAULTS, "feature", ClientPlatform.LINUX);
		assertTrue(refused.error().contains("feature") && refused.error().contains("dependency"), refused.error());
		GroupSelectionResolver.SelectionUpdate cleared = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.ofEnabled(Set.of("feature")), "feature", ClientPlatform.LINUX);
		assertEquals("", cleared.error());
		assertEquals(Set.of(), cleared.intent().enabled());
		assertEquals(Set.of(), cleared.resolution().selectedGroups());
		assertEquals(Set.of(), cleared.turnedOff(), "a group that never installed has no turn-off notice");
		GroupManifest onlyUnsupported = manifest(Map.of(), Map.of("windows", windows));
		ResolvedSelection plain = GroupSelectionResolver.resolveDefault(onlyUnsupported, ClientPlatform.LINUX);
		assertEquals(Set.of("windows"), plain.unavailableGroups());
		assertTrue(plain.requestedUnavailableGroups().isEmpty());
	}

	@Test
	void dependenciesActivateAutomaticallyAndUncheckingCascadesWhileRequiredRefuses() {
		GroupManifest manifest = manifest(
				Map.of(),
				Map.of(
						"shader-base", group(GroupSelectionMode.AUTOMATIC, Set.of()), "iris",
						group(GroupSelectionMode.OPTIONAL, Set.of("shader-base")), "main",
						group(GroupSelectionMode.REQUIRED, Set.of())));
		assertEquals(
				Set.of("main"), GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX).selectedGroups());
		GroupSelectionResolver.SelectionUpdate enabled = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.DEFAULTS, "iris", ClientPlatform.LINUX);
		assertEquals(Set.of("main", "iris", "shader-base"), enabled.resolution().selectedGroups());
		assertEquals(Set.of("shader-base"), enabled.resolution().dependencyGroups());
		assertEquals(Set.of("iris"), enabled.resolution().resolution("shader-base").relatedGroups());
		GroupSelectionResolver.SelectionUpdate disabled = GroupSelectionResolver
				.toggleGroup(manifest, enabled.intent(), "iris", ClientPlatform.LINUX);
		assertEquals(Set.of("main"), disabled.resolution().selectedGroups());
		GroupManifest cascade = manifest(
				Map.of(),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "base",
						group(GroupSelectionMode.OPTIONAL, Set.of()), "addon",
						group(GroupSelectionMode.OPTIONAL, Set.of("base"))));
		GroupSelectionResolver.SelectionUpdate turnedOff = GroupSelectionResolver
				.toggleGroup(cascade, SelectionIntent.ofEnabled(Set.of("base", "addon")), "base", ClientPlatform.LINUX);
		assertEquals("", turnedOff.error());
		assertEquals(Set.of("main"), turnedOff.resolution().selectedGroups());
		assertEquals(Set.of("addon"), turnedOff.turnedOff());
		GroupSelectionResolver.SelectionUpdate tryMain = GroupSelectionResolver
				.toggleGroup(cascade, SelectionIntent.DEFAULTS, "main", ClientPlatform.LINUX);
		assertFalse(tryMain.error().isEmpty());
		assertEquals(SelectionIntent.DEFAULTS, tryMain.intent());
	}

	@Test
	void coreLockedDependencyStaysLockedWhenAnOptionalGroupReachesItFirst() {
		GroupManifest manifest = manifest(
				Map.of(),
				Map.of(
						"z-core", group(GroupSelectionMode.REQUIRED, Set.of("y-bridge")), "y-bridge",
						group(GroupSelectionMode.OPTIONAL, Set.of("b-mid")), "b-mid",
						group(GroupSelectionMode.OPTIONAL, Set.of("leaf")), "leaf",
						group(GroupSelectionMode.OPTIONAL, Set.of()), "a-opt",
						group(GroupSelectionMode.OPTIONAL, Set.of("b-mid"))));
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("a-opt"));
		ResolvedSelection resolved = GroupSelectionResolver.resolve(manifest, intent, ClientPlatform.LINUX);
		assertEquals(Set.of("z-core", "y-bridge", "b-mid", "leaf"), resolved.requiredGroups());
		for (String locked : List.of("y-bridge", "b-mid", "leaf")) {
			GroupSelectionResolver.SelectionUpdate refused = GroupSelectionResolver
					.toggleGroup(manifest, intent, locked, ClientPlatform.LINUX);
			assertTrue(refused.error().contains("Always included"), locked + ": " + refused.error());
		}
	}

	@Test
	void exclusiveCategoriesEnforceAtMostOneAndExactlyOne() {
		GroupManifest manifest = manifest(
				Map.of(
						"shaders", new GroupManifest.Category("Shaders", "", CategoryPickMode.AT_MOST_ONE), "minimap",
						new GroupManifest.Category("Minimap", "", CategoryPickMode.EXACTLY_ONE)),
				Map.of(
						"bsl", categorized(GroupSelectionMode.RECOMMENDED, "shaders"), "complementary",
						categorized(GroupSelectionMode.OPTIONAL, "shaders"), "xaero",
						categorized(GroupSelectionMode.RECOMMENDED, "minimap"), "journeymap",
						categorized(GroupSelectionMode.OPTIONAL, "minimap")));
		assertEquals(
				Set.of("bsl", "xaero"),
				GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX).selectedGroups());
		GroupSelectionResolver.SelectionUpdate switchShader = GroupSelectionResolver
				.pickInCategory(manifest, SelectionIntent.DEFAULTS, "shaders", "complementary", ClientPlatform.LINUX);
		assertEquals("", switchShader.error());
		assertEquals(Set.of("complementary", "xaero"), switchShader.resolution().selectedGroups());
		GroupSelectionResolver.SelectionUpdate clearShader = GroupSelectionResolver
				.pickInCategory(manifest, switchShader.intent(), "shaders", "", ClientPlatform.LINUX);
		assertEquals("", clearShader.error());
		assertEquals(Set.of("xaero"), clearShader.resolution().selectedGroups());
		GroupSelectionResolver.SelectionUpdate tryClearMinimap = GroupSelectionResolver
				.pickInCategory(manifest, clearShader.intent(), "minimap", "", ClientPlatform.LINUX);
		assertFalse(tryClearMinimap.error().isEmpty());
		assertEquals(Set.of("xaero"), tryClearMinimap.resolution().selectedGroups());
		assertFalse(
				GroupSelectionResolver
						.setCategoryAll(manifest, SelectionIntent.DEFAULTS, "shaders", true, ClientPlatform.LINUX)
						.ok(),
				"bulk toggle is only for ANY categories");
	}

	@Test
	void resettingACategoryDropsOnlyItsOwnOverrides() {
		GroupManifest manifest = manifest(
				Map.of("extras", new GroupManifest.Category("Extras", "", CategoryPickMode.ANY)),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "zoom",
						categorized(GroupSelectionMode.OPTIONAL, "extras"), "minimap",
						categorized(GroupSelectionMode.RECOMMENDED, "extras"), "audio",
						group(GroupSelectionMode.OPTIONAL, Set.of())));
		SelectionIntent current = new SelectionIntent(Set.of("zoom", "audio"), Set.of("minimap"), ClientPlatform.LINUX);
		assertTrue(GroupSelectionResolver.categoryModified(manifest, current, "extras"));

		GroupSelectionResolver.SelectionUpdate reset = GroupSelectionResolver
				.resetCategory(manifest, current, "extras", ClientPlatform.LINUX);
		assertTrue(reset.ok(), reset.error());
		assertEquals(SelectionIntent.ofEnabled(Set.of("audio")), reset.intent());
		assertEquals(ClientPlatform.LINUX, reset.intent().platform());
		assertEquals(Set.of("main", "minimap", "audio"), reset.resolution().selectedGroups());
		assertFalse(GroupSelectionResolver.categoryModified(manifest, reset.intent(), "extras"));
	}

	@Test
	void setCategoryAllSelectsOrClearsOnlyCompatibleMembersAndSkipsBlockedDependencies() {
		GroupManifest.Group dependency = new GroupManifest.Group(
				"Dependency", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(ClientPlatform.WINDOWS),
				new TreeMap<>());
		GroupManifest.Group feature = new GroupManifest.Group(
				"Feature", "", "visuals", GroupSelectionMode.OPTIONAL, new TreeSet<>(Set.of("dependency")), Set.of(),
				new TreeMap<>());
		GroupManifest.Group plain = new GroupManifest.Group(
				"Plain", "", "visuals", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>());
		GroupManifest.Group recommended = new GroupManifest.Group(
				"Two", "", "visuals", GroupSelectionMode.RECOMMENDED, Set.of(), Set.of(ClientPlatform.LINUX), Map.of());
		GroupManifest.Group windows = new GroupManifest.Group(
				"Win", "", "visuals", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(ClientPlatform.WINDOWS), Map.of());
		GroupManifest manifest = manifest(
				Map.of("visuals", new GroupManifest.Category("Visuals", "", CategoryPickMode.ANY)),
				Map.of(
						"dependency", dependency, "feature", feature, "plain", plain, "two", recommended, "win",
						windows));
		GroupSelectionResolver.SelectionUpdate selectedAll = GroupSelectionResolver
				.setCategoryAll(manifest, SelectionIntent.DEFAULTS, "visuals", true, ClientPlatform.LINUX);
		assertEquals("", selectedAll.error());
		assertEquals(
				Set.of("plain", "two"), selectedAll.resolution().selectedGroups(),
				"select-all leaves out a member this platform cannot install");
		GroupSelectionResolver.SelectionUpdate clearedAll = GroupSelectionResolver.setCategoryAll(
				manifest, SelectionIntent.ofEnabled(Set.of("feature")), "visuals", false, ClientPlatform.LINUX);
		assertEquals("", clearedAll.error());
		assertEquals(Set.of(), clearedAll.intent().enabled(), "clear-all forgets a saved ask it could not install");
	}

	@Test
	void declaredOnlyAndMissingPlatformsSelectOnlyWhatTheyCanInstall() {
		ClientPlatform android = ClientPlatform.parse("android");
		GroupManifest.Group mobile = new GroupManifest.Group(
				"Mobile", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(android), new TreeMap<>());
		GroupManifest.Group desktop = new GroupManifest.Group(
				"Desktop", "", "", GroupSelectionMode.RECOMMENDED, new TreeSet<>(), Set.of(ClientPlatform.LINUX),
				new TreeMap<>());
		GroupManifest manifest = manifest(Map.of(), Map.of("mobile", mobile, "desktop", desktop));
		ResolvedSelection defaults = GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX);
		assertFalse(defaults.selectedGroups().contains("mobile"));
		assertEquals(GroupSelection.Status.UNAVAILABLE, defaults.resolution("mobile").status());
		assertEquals(Set.of("desktop"), defaults.selectedGroups());
		assertTrue(
				GroupSelectionResolver
						.resolve(manifest, new SelectionIntent(Set.of("mobile"), Set.of(), android), android)
						.selectedGroups()
						.contains("mobile"));
		GroupManifest any = manifest(
				Map.of(),
				Map.of(
						"any", group(GroupSelectionMode.RECOMMENDED, Set.of()), "windows",
						new GroupManifest.Group(
								"Windows", "", "", GroupSelectionMode.RECOMMENDED, new TreeSet<>(),
								Set.of(ClientPlatform.WINDOWS), new TreeMap<>())));
		ResolvedSelection noPlatform = GroupSelectionResolver.resolveDefault(any, null);
		assertEquals(Set.of("any"), noPlatform.selectedGroups());
		assertEquals(GroupSelection.Status.UNAVAILABLE, noPlatform.resolution("windows").status());
	}

	@Test
	void osScopedRequiredGroupInstallsOnlyOnItsPlatformWithoutError() {
		GroupManifest manifest = manifest(
				Map.of(),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "win-core",
						new GroupManifest.Group(
								"Windows Runtime", "", "", GroupSelectionMode.REQUIRED, Set.of(),
								Set.of(ClientPlatform.WINDOWS), Map.of())));
		ResolvedSelection windows = GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.WINDOWS);
		assertEquals(Set.of("main", "win-core"), windows.selectedGroups());
		assertEquals(Set.of("main", "win-core"), windows.requiredGroups());
		ResolvedSelection linux = GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX);
		assertEquals(Set.of("main"), linux.selectedGroups());
		assertEquals(GroupSelection.Status.UNAVAILABLE, linux.resolution("win-core").status());
		assertTrue(linux.unavailableGroups().contains("win-core"));
	}

	@Test
	void pairwiseConflictsAreSymmetricAndEnablingClearsTheChoosableOpponent() {
		GroupManifest.Group audio = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of(), Set.of("zoom"));
		GroupManifest.Group zoom = new GroupManifest.Group(
				"Zoomify", "", "", GroupSelectionMode.RECOMMENDED, Set.of(), Set.of(), Map.of());
		GroupManifest manifest = manifest(Map.of(), Map.of("audio", audio, "zoom", zoom));
		assertEquals(Set.of("zoom"), manifest.conflictsOf("audio"));
		assertEquals(Set.of("audio"), manifest.conflictsOf("zoom"));
		SelectionResolutionException failure = assertThrows(
				SelectionResolutionException.class, () -> GroupSelectionResolver
						.resolve(manifest, SelectionIntent.ofEnabled(Set.of("audio", "zoom")), ClientPlatform.LINUX));
		assertTrue(
				failure.errors().contains("Groups 'audio' and 'zoom' conflict with each other"),
				failure.errors().toString());
		for (String id : List.of("audio", "zoom")) {
			assertEquals(GroupSelection.Status.CONFLICT, failure.resolution().resolution(id).status());
			assertTrue(failure.resolution().resolution(id).reasons().contains(GroupSelection.Reason.PAIRWISE_CONFLICT));
		}
		assertEquals(Set.of("zoom"), failure.resolution().resolution("audio").relatedGroups());
		assertEquals(Set.of("audio"), failure.resolution().resolution("zoom").relatedGroups());
		assertEquals(
				Set.of("zoom"), GroupSelectionResolver.resolveDefault(manifest, ClientPlatform.LINUX).selectedGroups());
		GroupSelectionResolver.SelectionUpdate enabled = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.DEFAULTS, "audio", ClientPlatform.LINUX);
		assertEquals("", enabled.error());
		assertEquals(Set.of("audio"), enabled.resolution().selectedGroups());
		assertEquals(Set.of("zoom"), enabled.intent().disabled());
		assertEquals(Set.of("zoom"), enabled.turnedOff());
	}

	@Test
	void conflictWithARequiredGroupRefusesAndDependentOfConflictingAutomaticIsTurnedOff() {
		GroupManifest required = manifest(
				Map.of(),
				Map.of(
						"main", group(GroupSelectionMode.REQUIRED, Set.of()), "audio",
						new GroupManifest.Group(
								"Ambient Sounds", "", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of(),
								Set.of("main"))));
		GroupSelectionResolver.SelectionUpdate refused = GroupSelectionResolver
				.toggleGroup(required, SelectionIntent.DEFAULTS, "audio", ClientPlatform.LINUX);
		assertFalse(refused.error().isEmpty());
		assertTrue(refused.error().contains("Ambient Sounds") && refused.error().contains("required"), refused.error());
		assertEquals(SelectionIntent.DEFAULTS, refused.intent());
		assertEquals(Set.of("main"), refused.resolution().selectedGroups());
		GroupManifest manifest = manifest(
				Map.of("extras", new GroupManifest.Category("Extras", "", CategoryPickMode.ANY)),
				Map.of(
						"main",
						new GroupManifest.Group(
								"Core", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(), Map.of(), Set.of()),
						"engine",
						new GroupManifest.Group(
								"Engine", "", "", GroupSelectionMode.AUTOMATIC, Set.of(), Set.of(), Map.of(), Set.of()),
						"shaders",
						new GroupManifest.Group(
								"Shaders", "", "", GroupSelectionMode.RECOMMENDED, Set.of("engine"), Set.of(), Map.of(),
								Set.of()),
						"lite",
						new GroupManifest.Group(
								"Lite Mode", "", "extras", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of(),
								Set.of("engine"))));
		GroupSelectionResolver.SelectionUpdate toggled = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.DEFAULTS, "lite", ClientPlatform.LINUX);
		assertTrue(toggled.ok(), toggled.error());
		assertEquals(Set.of("main", "lite"), toggled.resolution().selectedGroups());
		assertEquals(Set.of("shaders"), toggled.turnedOff());
		assertTrue(toggled.turnedOffByConflict());
		GroupSelectionResolver.SelectionUpdate bulk = GroupSelectionResolver
				.setCategoryAll(manifest, SelectionIntent.DEFAULTS, "extras", true, ClientPlatform.LINUX);
		assertTrue(bulk.ok(), bulk.error());
		assertEquals(Set.of("main", "lite"), bulk.resolution().selectedGroups());
		assertEquals(Set.of("shaders"), bulk.turnedOff());
		assertTrue(bulk.turnedOffByConflict());
	}

	@Test
	void togglingAnUnavailableSavedEnableClearsItIncludingInsideAnExclusiveCategory() {
		GroupManifest manifest = manifest(
				Map.of("visuals", new GroupManifest.Category("Visuals", "", CategoryPickMode.AT_MOST_ONE)),
				Map.of(
						"linux",
						new GroupManifest.Group(
								"Linux Runtime", "", "", GroupSelectionMode.OPTIONAL, Set.of(),
								Set.of(ClientPlatform.LINUX), Map.of()),
						"windows",
						new GroupManifest.Group(
								"Windows Runtime", "", "", GroupSelectionMode.OPTIONAL, Set.of(),
								Set.of(ClientPlatform.WINDOWS), Map.of()),
						"shader",
						new GroupManifest.Group(
								"Windows Shaders", "", "visuals", GroupSelectionMode.OPTIONAL, Set.of(),
								Set.of(ClientPlatform.WINDOWS), Map.of())));
		GroupSelectionResolver.SelectionUpdate cleared = GroupSelectionResolver
				.toggleGroup(manifest, SelectionIntent.ofEnabled(Set.of("windows")), "windows", ClientPlatform.LINUX);
		assertEquals("", cleared.error());
		assertEquals(Set.of(), cleared.intent().enabled());
		assertEquals(Set.of(), cleared.resolution().selectedGroups());
		assertTrue(
				GroupSelectionResolver.resolve(manifest, cleared.intent(), ClientPlatform.LINUX)
						.selectedGroups()
						.isEmpty());
		assertFalse(
				GroupSelectionResolver.toggleGroup(manifest, SelectionIntent.DEFAULTS, "windows", ClientPlatform.LINUX)
						.error()
						.isEmpty());
		GroupSelectionResolver.SelectionUpdate exclusive = GroupSelectionResolver.toggleGroup(
				manifest, new SelectionIntent(Set.of("shader"), Set.of(), ClientPlatform.LINUX), "shader",
				ClientPlatform.LINUX);
		assertEquals("", exclusive.error());
		assertEquals(Set.of(), exclusive.intent().enabled());
		assertEquals(Set.of(), exclusive.resolution().selectedGroups());
	}

	@Test
	void switchingPlatformKeepsAPickThatOnlyAppliesToTheOtherOne() {
		GroupManifest manifest = manifest(
				Map.of(),
				Map.of(
						"windows",
						new GroupManifest.Group(
								"Windows", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(),
								Set.of(ClientPlatform.WINDOWS), new TreeMap<>())));
		GroupSelectionResolver.SelectionUpdate linux = GroupSelectionResolver.withPlatform(
				manifest, SelectionIntent.ofEnabled(Set.of("windows")), ClientPlatform.LINUX, ClientPlatform.LINUX);
		assertEquals("", linux.error());
		assertEquals(Set.of("windows"), linux.intent().enabled(), "the pick stays saved");
		assertEquals(Set.of(), linux.resolution().selectedGroups(), "but it cannot install here");
		GroupSelectionResolver.SelectionUpdate back = GroupSelectionResolver
				.withPlatform(manifest, linux.intent(), ClientPlatform.WINDOWS, ClientPlatform.WINDOWS);
		assertEquals("", back.error());
		assertEquals(Set.of("windows"), back.resolution().selectedGroups());
	}

	@Test
	void composerDeduplicatesSharedFileAndKeepsTargetIdentityWhenTheSelectionChanges() {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(1, false, HASH_A, null);
		GroupManifest manifest = manifest(Map.of("main", group(file), "visuals", group(file)));
		var both = SelectedTreeComposer.compose(
				manifest, GroupSelectionResolver
						.resolve(manifest, SelectionIntent.ofEnabled(Set.of("main", "visuals")), ClientPlatform.LINUX));
		var one = SelectedTreeComposer.compose(
				manifest, GroupSelectionResolver
						.resolve(manifest, SelectionIntent.ofEnabled(Set.of("visuals")), ClientPlatform.LINUX));
		assertEquals(1, both.list.size());
		assertEquals(1, one.list.size());
		assertEquals(Set.of("main", "visuals"), both.selectedGroups);
		PackDocument document = TestPacks.document(manifest);
		SelectedModpackTarget main = SelectedModpackTarget.prepare(
				TestPacks.head(manifest), null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		SelectedModpackTarget visuals = SelectedModpackTarget.prepare(
				TestPacks.head(manifest), null, SelectionIntent.ofEnabled(Set.of("visuals")), ClientPlatform.LINUX);
		assertEquals(document.contentToken(), main.flatTarget().contentToken);
		assertEquals(main.flatTarget().contentToken, visuals.flatTarget().contentToken);
		assertEquals(document.policySha1(), main.flatTarget().policySha1);
		assertNotEquals(main.flatTarget().selectedGroups, visuals.flatTarget().selectedGroups);
	}

	@Test
	void composerSelectsTheChosenVariantAndComposesAlternativeCatalogueObjects() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(1, false, HASH_A, null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(1, false, HASH_B, null);
		GroupManifest manifest = manifest(Map.of("first", group(first), "second", group(second)));
		var target = SelectedTreeComposer.compose(
				manifest, GroupSelectionResolver
						.resolve(manifest, SelectionIntent.ofEnabled(Set.of("second")), ClientPlatform.LINUX));
		assertEquals(second.sha1(), target.list.iterator().next().sha1);
		var all = SelectedTreeComposer.composeAll(manifest, null);
		assertEquals(Set.of(HASH_A, HASH_B), all.list.stream().map(item -> item.sha1).collect(Collectors.toSet()));
	}

	@Test
	void composerPreloadKeepsTheCompleteCatalogueWithoutChangingSelection() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(1, false, HASH_A, null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(1, false, HASH_B, null);
		GroupManifest manifest = new GroupManifest(
				"abc1234", "", "", "", "", "", Map.of(),
				new TreeMap<>(
						Map.of(
								"main",
								new GroupManifest.Group(
										"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
										new TreeMap<>(Map.of("config/first.txt", first))),
								"optional",
								new GroupManifest.Group(
										"", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(),
										new TreeMap<>(Map.of("config/second.txt", second))))));
		SelectedModpackTarget target = SelectedModpackTarget
				.prepareDefault(TestPacks.head(manifest), ClientPlatform.LINUX);
		assertEquals(2, target.completeTarget().list.size());
		assertNotEquals(Set.of("main", "optional"), target.flatTarget().selectedGroups);
	}

	@Test
	void selectionSummaryCountsASharedPathAndSharedContentOnce() {
		GroupManifest.GroupFile shared = new GroupManifest.GroupFile(7, false, HASH_A, null);
		GroupManifest.GroupFile own = new GroupManifest.GroupFile(11, false, HASH_B, null);
		GroupManifest byPath = manifest(
				Map.of(
						"main", fileGroup(Map.of("mods/shared.jar", shared)), "visuals",
						fileGroup(Map.of("mods/own.jar", own, "mods/shared.jar", shared))));
		assertEquals(new GroupSelectionSummary(18), GroupSelectionSummary.of(byPath, Set.of("main", "visuals")));
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(9, false, HASH_A, null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(9, false, HASH_A.toUpperCase(Locale.ROOT), null);
		GroupManifest byContent = manifest(
				Map.of(
						"main", fileGroup(Map.of("mods/first.jar", first)), "visuals",
						fileGroup(Map.of("mods/second.jar", second))));
		assertEquals(new GroupSelectionSummary(9), GroupSelectionSummary.of(byContent, Set.of("main", "visuals")));
	}

	@Test
	void composerReportsAnInvalidPersistedIntentWithStructuredResolution() throws Exception {
		GroupManifest.Category exclusive = new GroupManifest.Category("Shaders", "", CategoryPickMode.AT_MOST_ONE);
		GroupManifest.Group first = new GroupManifest.Group(
				"", "", "shaders", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>());
		GroupManifest.Group second = new GroupManifest.Group(
				"", "", "shaders", GroupSelectionMode.RECOMMENDED, new TreeSet<>(), Set.of(), new TreeMap<>());
		GroupManifest manifest = new GroupManifest(
				"abc1234", "", "", "", "", "", Map.of("shaders", exclusive),
				new TreeMap<>(Map.of("first", first, "second", second)));
		ClientSelectionStore store = new ClientSelectionStore(temporaryDirectory.resolve("selection.json"));
		SelectionIntent persisted = SelectionIntent.ofEnabled(Set.of("first", "second"));
		store.put(manifest.modpackId(), persisted);
		SelectionResolutionException failure = assertThrows(
				SelectionResolutionException.class,
				() -> SelectedModpackTarget.prepare(TestPacks.head(manifest), store, ClientPlatform.LINUX));
		assertEquals(persisted, failure.resolution().intent());
		assertTrue(failure.resolution().selectedGroups().isEmpty());
		assertEquals(GroupSelection.Status.CONFLICT, failure.resolution().resolution("first").status());
		assertEquals(GroupSelection.Status.CONFLICT, failure.resolution().resolution("second").status());
	}

	@Test
	void pathPolicyDistinguishesActiveModsAndRejectsNonCanonicalInput() {
		assertTrue(ModpackPathPolicy.isActiveMod("mods/main.jar"));
		assertTrue(ModpackPathPolicy.isActiveMod("mods/nested/main.jar"));
		assertFalse(ModpackPathPolicy.isActiveMod("mods/README.txt"));
		assertFalse(ModpackPathPolicy.isActiveMod("config/main.jar"));
		assertFalse(ModpackPathPolicy.isActiveMod("mods/../config/main.jar"));
		assertFalse(ModpackPathPolicy.isValidCanonicalPublishedPath("automodpack-bootstrap.json"));
		assertFalse(ModpackPathPolicy.isValidCanonicalPublishedPath("automodpack/automodpack-bootstrap.json"));
		for (String path : List.of(
				"/mods/main.jar", "mods/../config/main.jar", "mods//main.jar", "mods/./main.jar", "mods\\main.jar",
				"../mods/main.jar", "")) {
			assertFalse(ModpackPathPolicy.isActiveMod(path), path);
		}
		assertFalse(ModpackPathPolicy.isActiveMod(null));
	}

	@Test
	void pathPolicyCanonicalAndRawEntryPointsAgree() {
		for (String path : List.of(
				"mods/main.jar", "mods/MAIN.JAR", "mods/nested/main.jar", "mods/notes.txt", "config/main.json",
				"Mods/main.jar", "automodpack/state.json", "saves/world.dat", "options.txt",
				"mods/automodpack-generated.jar", "automodpack-bootstrap.json")) {
			LogicalPath.requireCanonical(path);
			assertEquals(ModpackPathPolicy.isActiveMod(path), ModpackPathPolicy.isActiveCanonicalMod(path));
		}
		assertEquals(LogicalPath.normalize("mods/automodpack-generated.jar"), ModpackPathPolicy.generatedBundlePath());
	}

	@Test
	void logicalPathNormalizesLikeTheDrivePrefixRegexAndResolvesWithinRoot() {
		String[] inputs = {null, "", "C", "C:", "C:/x", "c:/x", "z:/x", "1:/x", ":/x", "C:x", "/x", "//C:/x", "a\\b",
				"\u00C4:/x", "cc:/x", "cC:/x", "mods/x.jar", "a:/b/../c", "..\\x", "x/..", "C:/x\\y"};
		for (String input : inputs) {
			try {
				assertEquals(oldNormalize(input), LogicalPath.normalize(input), String.valueOf(input));
			} catch (RuntimeException expected) {
				assertThrows(expected.getClass(), () -> LogicalPath.normalize(input), String.valueOf(input));
			}
		}
		assertEquals(Path.of("root/mods/example.jar"), LogicalPath.resolve(Path.of("root"), "mods/example.jar"));
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "../outside"));
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "/mods/example.jar"));
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "mods/../example.jar"));
	}

	@Test
	void contentTypeLookupFollowsJarsAndPackTrees() {
		assertTrue(ModpackContentType.needsPlatformLookup("mods/a.jar"));
		assertTrue(ModpackContentType.needsPlatformLookup("shaderpacks/x.zip"));
		assertTrue(ModpackContentType.needsPlatformLookup("resourcepacks/x.zip"));
		assertTrue(ModpackContentType.needsPlatformLookup("mods/mezz_config-standalone.jar"));
		assertTrue(ModpackContentType.needsPlatformLookup("config/lib.JAR"));
		assertFalse(ModpackContentType.needsPlatformLookup("config/settings.json"));
		assertFalse(ModpackContentType.needsPlatformLookup("options.txt"));
		assertEquals(ModpackContentType.MOD, ModpackContentType.kindForPath("mods/a.jar"));
		assertEquals(ModpackContentType.SHADER, ModpackContentType.kindForPath("shaderpacks/x.zip"));
		assertEquals(ModpackContentType.RESOURCEPACK, ModpackContentType.kindForPath("resourcepacks/x.zip"));
		assertEquals(ModpackContentType.CONFIG, ModpackContentType.kindForPath("config/settings.json"));
		assertEquals(ModpackContentType.OTHER, ModpackContentType.kindForPath("kubejs/script.js"));
	}

	private static String oldNormalize(String path) {
		if (path == null || path.indexOf('\0') >= 0) throw new IllegalArgumentException("Invalid logical path");
		String normalized = path.replace('\\', '/');
		while (normalized.startsWith("/")) normalized = normalized.substring(1);
		if (normalized.matches("^[A-Za-z]:.*")) throw new IllegalArgumentException("Unsafe logical path: " + path);
		Path value = Path.of(normalized).normalize();
		if (value.isAbsolute() || normalized.isBlank() || value.startsWith("..")) {
			throw new IllegalArgumentException("Unsafe logical path: " + path);
		}
		return value.toString().replace('\\', '/');
	}

	@Test
	void selectionStoreRoundTripsEnabledDisabledAndPlatformVerbatim() throws Exception {
		Path path = temporaryDirectory.resolve("selection.json");
		ClientSelectionStore store = new ClientSelectionStore(path);
		SelectionIntent intent = new SelectionIntent(
				Set.of("optional", "stale-group"), Set.of("variant"), ClientPlatform.LINUX);
		store.put("abc1234", intent);
		assertEquals(intent, store.get("abc1234").orElseThrow());
		SelectionJsons.ClientSelectionStoreFields fields = ConfigTools
				.read(path, SelectionJsons.ClientSelectionStoreFields.class)
				.orElseThrow();
		SelectionJsons.SelectionFields selection = fields.selections.get("abc1234");
		assertEquals(List.of("optional", "stale-group"), selection.enabled);
		assertEquals(List.of("variant"), selection.disabled);
		assertEquals(ClientPlatform.LINUX, store.get("abc1234").orElseThrow().platform());
		store.put("abc1234", new SelectionIntent(Set.of("optional"), Set.of(), ClientPlatform.WINDOWS));
		assertEquals(ClientPlatform.WINDOWS, store.get("abc1234").orElseThrow().platform(), "the last consent wins");
		store.put("abc1234", SelectionIntent.ofEnabled(Set.of("removed-group")));
		assertEquals(
				Set.of("removed-group"), store.get("abc1234").orElseThrow().enabled(),
				"stale ids are the player's declaration and stay");
	}

	@Test
	void selectionStoreMigratesLegacyV1PreservingTheDesiredSelection() throws Exception {
		Path path = temporaryDirectory.resolve("selection.json");
		Files.writeString(path, """
				{
				  "DO_NOT_CHANGE_IT": 1,
				  "selections": {
				    "abc1234": {
				      "requestedGroups": ["zeta", "alpha", "alpha", "  "],
				      "requestedCategories": ["visuals"],
				      "excludedGroups": ["alpha", "beta", "beta"],
				      "platform": " LINUX "
				    }
				  }
				}
				""", StandardCharsets.UTF_8);
		LegacyGroupSelectionMigration.migrateClientSelections(path, policyLookup());
		ClientSelectionStore store = new ClientSelectionStore(path);
		SelectionIntent intent = store.get("abc1234").orElseThrow();
		assertEquals(Set.of("alpha", "zeta", "category-member"), intent.enabled());
		assertEquals(Set.of("beta"), intent.disabled(), "an excluded group that is also requested stays enabled");
		assertEquals(ClientPlatform.LINUX, intent.platform());
		String rewritten = Files.readString(path, StandardCharsets.UTF_8);
		SelectionJsons.ClientSelectionStoreFields fields = ConfigTools
				.parse(rewritten, SelectionJsons.ClientSelectionStoreFields.class);
		assertEquals(2, fields.schemaVersion);
		assertEquals(List.of("alpha", "category-member", "zeta"), fields.selections.get("abc1234").enabled);
		assertEquals(List.of("beta"), fields.selections.get("abc1234").disabled);
		assertEquals("linux", fields.selections.get("abc1234").platform);
		assertFalse(rewritten.contains("requestedCategories"), rewritten);
		assertEquals(intent, store.get("abc1234").orElseThrow());
	}

	@Test
	void selectionStoreCorruptContentIsSetAsideAndReadsAsNoSelection() throws Exception {
		Path path = temporaryDirectory.resolve("selection.json");
		Files.writeString(path, "{ not json", StandardCharsets.UTF_8);
		ClientSelectionStore store = new ClientSelectionStore(path);
		assertTrue(store.get("abc1234").isEmpty());
		assertFalse(Files.exists(path));
		try (var leftovers = Files.list(temporaryDirectory)) {
			assertTrue(
					leftovers.anyMatch(entry -> entry.getFileName().toString().startsWith("selection.json.corrupt-")));
		}
	}

	private static LegacyGroupSelectionMigration.PolicyLookup policyLookup() {
		GroupManifest manifest = new GroupManifest(
				"abc1234", "Test Pack", "", "fabric", "", "1.21.1",
				Map.of("visuals", new GroupManifest.Category("Visuals", "", CategoryPickMode.ANY)),
				Map.of(
						"category-member", new GroupManifest.Group(
								"Member", "", "visuals", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of())));
		return new LegacyGroupSelectionMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) {
				return manifest;
			}

			@Override
			public GroupManifest latest(String modpackId) {
				return manifest;
			}
		};
	}

	@Test
	void hostSourcePolicyServesOnlyTheOwnersGenerationOrASharedRelay() {
		assertEquals(new HostSource.Generated(), HostRole.select(EnvironmentType.SERVER, null, false));
		assertEquals(new HostSource.Generated(), HostRole.select(EnvironmentType.SERVER, "pack111", true));
		assertEquals(new HostSource.Generated(), HostRole.select(EnvironmentType.UNIVERSAL, "pack111", false));
		assertEquals(new HostSource.Generated(), HostRole.select(null, "pack111", false));
		assertEquals(new HostSource.Generated(), HostRole.select(EnvironmentType.CLIENT, null, true));
		assertEquals(new HostSource.Generated(), HostRole.select(EnvironmentType.CLIENT, " ", true));
		assertEquals(
				PackAbsence.Kind.GENERATED_NOT_SHARED,
				assertInstanceOf(HostSource.None.class, HostRole.select(EnvironmentType.CLIENT, null, false)).absence()
						.kind());
		assertEquals(new HostSource.Relay("pack111"), HostRole.select(EnvironmentType.CLIENT, "pack111", true));
		PackAbsence absence = assertInstanceOf(
				HostSource.None.class, HostRole.select(EnvironmentType.CLIENT, "pack111", false)).absence();
		assertEquals(PackAbsence.Kind.NOT_SHARED, absence.kind());
		assertTrue(absence.detail().contains("pack111"));
		HostRole unavailable = HostRole.unavailable("disk full");
		assertTrue(unavailable.generationRefusal().orElseThrow().contains("disk full"));
		assertEquals(PackAbsence.Kind.HOST_UNAVAILABLE, unavailable.absence().kind());
		assertTrue(unavailable.integrated());
	}

	static ModpackJsons.CompleteModpackContentFields catalogue() {
		var fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.groups = new LinkedHashMap<>();
		return fields;
	}

	private static ModpackJsons.CompleteModpackContentFields.CategoryFields category(
			String name,
			CategoryPickMode pick) {
		var category = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		category.name = name;
		category.pick = pick;
		return category;
	}

	private static ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group(
			ModpackJsons.CompleteModpackContentFields.GroupFileFields file) {
		return groupAt("mods/example.jar", file);
	}

	private static ModpackJsons.CompleteModpackContentFields.ModpackGroupFields groupAt(
			String path,
			ModpackJsons.CompleteModpackContentFields.GroupFileFields file) {
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.files = Map.of(path, file);
		return group;
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String content) {
		return fileOfType("mod", content.equals("a") ? HASH_A : HASH_B);
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields fileOfType(String type) {
		return fileOfType(type, HASH_A);
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields fileOfType(String type, String hash) {
		return new ModpackJsons.CompleteModpackContentFields.GroupFileFields("1", false, hash, null);
	}

	@SuppressWarnings("unchecked")

	private static Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups(Object... values) {
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups = new LinkedHashMap<>();
		for (int i = 0; i < values.length; i += 2) {
			groups.put(
					(String) values[i], (ModpackJsons.CompleteModpackContentFields.ModpackGroupFields) values[i + 1]);
		}
		return groups;
	}

	@SuppressWarnings("unchecked")

	private static Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories(Object... values) {
		Map<String, ModpackJsons.CompleteModpackContentFields.CategoryFields> categories = new LinkedHashMap<>();
		for (int i = 0; i < values.length; i += 2) {
			categories
					.put((String) values[i], (ModpackJsons.CompleteModpackContentFields.CategoryFields) values[i + 1]);
		}
		return categories;
	}

	private static GroupManifest manifest(
			Map<String, GroupManifest.Category> categories,
			Map<String, GroupManifest.Group> groups) {
		return new GroupManifest(
				"abc1234", "", "", "", "", "", new LinkedHashMap<>(categories), new LinkedHashMap<>(groups));
	}

	private static GroupManifest manifest(Map<String, GroupManifest.Group> groups) {
		return manifest(Map.of(), groups);
	}

	private static GroupManifest.Group group(GroupSelectionMode selection, Set<String> requires) {
		return new GroupManifest.Group("", "", "", selection, new TreeSet<>(requires), Set.of(), new TreeMap<>());
	}

	private static GroupManifest.Group group(GroupManifest.GroupFile file) {
		return fileGroup(Map.of("mods/example.jar", file));
	}

	private static GroupManifest.Group fileGroup(Map<String, GroupManifest.GroupFile> files) {
		return new GroupManifest.Group(
				"", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>(files));
	}

	private static GroupManifest.Group categorized(GroupSelectionMode selection, String category) {
		return new GroupManifest.Group("", "", category, selection, new TreeSet<>(), Set.of(), new TreeMap<>());
	}
}
