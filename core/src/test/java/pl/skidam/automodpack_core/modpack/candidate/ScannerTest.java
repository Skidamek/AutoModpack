package pl.skidam.automodpack_core.modpack.candidate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.host.ModpackCandidateScanner;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformSideVerdicts;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Candidate scanning rules, glob path rules, content-tree tokens, and the canonical digest encoder. */

class ScannerTest {

	@TempDir
	Path tempDir;

	@Test
	void classifiesModsByContentAndPacksByPath() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Path resourcepacks = Files.createDirectories(groups.resolve("main/resourcepacks"));
		Path shaderpacks = Files.createDirectories(groups.resolve("main/shaderpacks"));
		writeModJar(resourcepacks.resolve("mod-shaped.jar"));
		Files.writeString(resourcepacks.resolve("pack.zip"), "resource pack", StandardCharsets.UTF_8);
		Files.writeString(shaderpacks.resolve("shader.zip"), "shader pack", StandardCharsets.UTF_8);
		var files = scan(server, groups, Map.of("main", group())).manifest().groups().get("main").files();
		for (String path : List
				.of("resourcepacks/mod-shaped.jar", "resourcepacks/pack.zip", "shaderpacks/shader.zip")) {
			assertNotNull(files.get(path).murmur(), path);
		}
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(JarKind.class)
	void everyJarKindGetsAPlatformFingerprint(JarKind kind) throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path mods = Files.createDirectories(tempDir.resolve("groups/main/mods"));
		writeJar(mods.resolve("kind.jar"), kind);
		ServerConfigJsons.GroupDeclaration main = group();
		main.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		var file = scan(server, tempDir.resolve("groups"), Map.of("main", main)).manifest()
				.groups()
				.get("main")
				.files()
				.get("mods/kind.jar");
		assertNotNull(file);
		assertNotNull(file.murmur(), kind.name());
	}

	@Test
	void groupFolderShadowsSyncedSourceAndOneSourceCanBelongToMultipleGroups() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(server.resolve("config"));
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(server.resolve("config/example.txt"), "synced", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/example.txt"), "explicit", StandardCharsets.UTF_8);
		var candidate = scan(server, groups, Map.of("main", group("/config/**")));
		assertEquals(
				"config/example.txt", candidate.manifest().groups().get("main").files().keySet().iterator().next());
		assertEquals(8, candidate.manifest().groups().get("main").files().get("config/example.txt").size());
		assertEquals("", candidate.manifest().groups().get("main").category());
		Path sharedServer = Files.createDirectories(tempDir.resolve("shared-server"));
		Files.createDirectories(sharedServer.resolve("config"));
		Files.writeString(sharedServer.resolve("config/example.txt"), "shared", StandardCharsets.UTF_8);
		Path sharedGroups = Files.createDirectories(tempDir.resolve("shared-groups"));
		Map<String, ServerConfigJsons.GroupDeclaration> declarations = new LinkedHashMap<>();
		declarations.put("visuals", group("/config/**"));
		declarations.put("main", group("/config/**"));
		var shared = scan(sharedServer, sharedGroups, declarations);
		assertTrue(shared.manifest().groups().get("main").files().containsKey("config/example.txt"));
		assertTrue(shared.manifest().groups().get("visuals").files().containsKey("config/example.txt"));
		assertEquals(1, shared.objects().size());
	}

	@Test
	void declarationOrderSurvivesTheScanAndNothingToPublishIsACandidate() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = Files.createDirectories(tempDir.resolve("groups"));
		Files.createDirectories(server.resolve("config"));
		Files.writeString(server.resolve("config/example.txt"), "shared", StandardCharsets.UTF_8);
		var first = new LinkedHashMap<String, ServerConfigJsons.GroupDeclaration>();
		first.put("visuals", group("/config/**"));
		first.put("main", group("/config/**"));
		var second = new LinkedHashMap<String, ServerConfigJsons.GroupDeclaration>();
		second.put("main", group("/config/**"));
		second.put("visuals", group("/config/**"));
		assertEquals(List.of("visuals", "main"), List.copyOf(scan(server, groups, first).manifest().groups().keySet()));
		assertEquals(
				List.of("main", "visuals"), List.copyOf(scan(server, groups, second).manifest().groups().keySet()));
		Path emptyGroups = Files.createDirectories(tempDir.resolve("empty-groups"));
		var empty = scan(server, emptyGroups, Map.of("main", group()));
		assertEquals(1, empty.manifest().groups().size());
		assertEquals(0, empty.manifest().groups().get("main").files().size());
		assertNotNull(ContentTree.tokenOf(empty.manifest()));
	}

	@Test
	void mergeFilesThatCannotBeMergedStopTheScanAndLeaveNothingStaged() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Path main = Files.createDirectories(groups.resolve("main/config")).resolve("mod.conf");
		Path extra = Files.createDirectories(groups.resolve("extra/config")).resolve("mod.conf");
		Map<String, ServerConfigJsons.GroupDeclaration> declarations = new LinkedHashMap<>();
		for (String id : List.of("main", "extra")) {
			ServerConfigJsons.GroupDeclaration declaration = group();
			declaration.merge = Set.of("config/**");
			declarations.put(id, declaration);
		}

		Files.writeString(main, "{\"fov\": 70}", StandardCharsets.UTF_8);
		Files.writeString(extra, "{\"gamma\": 1}", StandardCharsets.UTF_8);
		ModpackCandidate mergeable = scan(server, groups, declarations);
		assertTrue(mergeable.manifest().groups().get("extra").files().get("config/mod.conf").merge());
		for (StagedObject object : mergeable.objects().values()) object.delete();

		Files.writeString(extra, "gamma=1\n", StandardCharsets.UTF_8);
		String together = assertThrows(CandidateBuildException.class, () -> scan(server, groups, declarations))
				.getMessage();
		assertTrue(together.contains("main, extra") && together.contains("config/mod.conf"), together);

		Files.writeString(extra, "just some prose\n", StandardCharsets.UTF_8);
		String alone = assertThrows(CandidateBuildException.class, () -> scan(server, groups, declarations))
				.getMessage();
		assertTrue(alone.contains("'extra'") && alone.contains("config/mod.conf"), alone);
		assertStagingEmpty(tempDir.resolve("staging"));
	}

	@Test
	void synchronizedRulesCannotScanOutsideTheServerRoot() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = Files.createDirectories(tempDir.resolve("groups"));
		Files.createDirectories(tempDir.resolve("outside"));
		Files.writeString(tempDir.resolve("outside/example.txt"), "outside", StandardCharsets.UTF_8);
		CandidateBuildException failure = assertThrows(
				CandidateBuildException.class, () -> scan(server, groups, Map.of("main", group("../outside/**"))));
		assertTrue(failure.getMessage().contains("escapes server root"));
	}

	@Test
	void excludedGroupFileStillShadowsTheSyncedSource() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(server.resolve("config"));
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(server.resolve("config/example.txt"), "synced", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("config/kept.txt"), "kept", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/example.txt"), "explicit", StandardCharsets.UTF_8);
		ServerConfigJsons.GroupDeclaration main = group("/config/**");
		main.exclude = new LinkedHashSet<>(List.of("config/example.txt"));
		var candidate = scan(server, groups, Map.of("main", main));
		assertTrue(candidate.manifest().groups().get("main").files().containsKey("config/kept.txt"));
		assertFalse(candidate.manifest().groups().get("main").files().containsKey("config/example.txt"));
		assertEquals(2, candidate.exclusions().size());
		for (ExcludedCandidate exclusion : candidate.exclusions()) {
			assertEquals(ExcludedCandidate.Reason.EXCLUDED_BY_RULE, exclusion.reason());
			assertEquals("config/example.txt", exclusion.source().logicalPath());
			assertEquals("excluded by config/example.txt", exclusion.message());
		}
	}

	@Test
	void expectedExclusionIsRecordedWithoutPartialFailure() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main/config"));
		Files.createFile(groups.resolve("main/config/aux.txt"));
		Files.writeString(groups.resolve("main/config/old.bak"), "backup", StandardCharsets.UTF_8);
		var candidate = scan(server, groups, Map.of("main", group()));
		assertEquals(1, candidate.exclusions().size());
		assertEquals(ExcludedCandidate.Reason.RESERVED_WINDOWS_NAME, candidate.exclusions().get(0).reason());
		assertEquals(
				Set.of("config/old.bak"), candidate.manifest().groups().get("main").files().keySet(),
				"only the reserved stem is dropped without rules");
	}

	@Test
	void reservedWindowsNamesAreExcludedWhereverTheyAppear() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main/config/CON"));
		Files.writeString(
				groups.resolve("main/config/CON/nested.txt"), "under a reserved directory name",
				StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/aux.tar.gz"), "reserved file stem", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/kept.txt"), "kept", StandardCharsets.UTF_8);
		var candidate = scan(server, groups, Map.of("main", group("/config/**")));
		assertTrue(candidate.manifest().groups().get("main").files().containsKey("config/kept.txt"));
		assertEquals(2, candidate.exclusions().size());
		for (ExcludedCandidate exclusion : candidate.exclusions()) {
			assertEquals(ExcludedCandidate.Reason.RESERVED_WINDOWS_NAME, exclusion.reason());
			assertTrue(exclusion.message().contains("Windows clients"));
		}
	}

	@Test
	void filesAnInstalledPackOwnsAreNeverGeneratedAsThisInstancesOwn() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(server.resolve("config"));
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(server.resolve("config/leftover.txt"), "from an installed pack", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("config/edited.txt"), "edited by the player", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("config/own.txt"), "the host's own", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("config/managed.txt"), "edited by the player", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/explicit.txt"), "from an installed pack", StandardCharsets.UTF_8);
		PackOwnedFiles owned = PackOwnedFiles.builder()
				.historic(
						"config/leftover.txt",
						HashUtils.sha1("from an installed pack".getBytes(StandardCharsets.UTF_8)))
				.historic(
						"config/edited.txt", HashUtils.sha1("as the pack shipped it".getBytes(StandardCharsets.UTF_8)))
				.historic(
						"config/explicit.txt",
						HashUtils.sha1("from an installed pack".getBytes(StandardCharsets.UTF_8)))
				.managed("config/managed.txt")
				.build();
		var modpack = new ServerConfigJsons.ModpackFields();
		modpack.exclude = Set.of();
		modpack.editable = Set.of();
		modpack.groups = Map.of("main", group("/config/**"));
		var request = new ModpackCandidateScanner.Request(
				"abc1234", "Test", "1", "fabric", "1", "1", server, groups, modpack, tempDir.resolve("staging"),
				Runnable::run, null, null, null, true, owned);
		var candidate = new ModpackCandidateScanner(null).scan(request);
		var files = candidate.manifest().groups().get("main").files();
		assertFalse(files.containsKey("config/leftover.txt"));
		assertTrue(
				files.containsKey("config/edited.txt"), "other bytes at a path a pack only once held are the host's");
		assertFalse(
				files.containsKey("config/managed.txt"),
				"a path an installed pack manages stays out whatever its bytes");
		assertTrue(files.containsKey("config/own.txt"));
		assertTrue(
				files.containsKey("config/explicit.txt"),
				"a file the host placed in a group folder is the host's choice");
		assertEquals(
				List.of(ExcludedCandidate.Reason.INSTALLED_PACK_FILE, ExcludedCandidate.Reason.INSTALLED_PACK_FILE),
				candidate.exclusions().stream().map(ExcludedCandidate::reason).toList());
		try (var staged = Files.list(tempDir.resolve("staging"))) {
			assertEquals(candidate.objects().size(), staged.count());
		}
	}

	@Test
	void excludeRulesLeaveGroupDirectoryContentOutAndCarveExceptionsOutOfSyncedRules() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/config/kept.txt"), "kept", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/pakku-params.json"), "params", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/pakku-cache.json"), "cache", StandardCharsets.UTF_8);
		ServerConfigJsons.GroupDeclaration main = group();
		main.exclude = new LinkedHashSet<>(List.of("pakku-*.json"));
		var files = scan(server, groups, Map.of("main", main)).manifest().groups().get("main").files();
		assertTrue(files.containsKey("config/kept.txt"));
		assertFalse(files.containsKey("pakku-params.json"));
		assertFalse(files.containsKey("pakku-cache.json"));
		Files.createDirectories(server.resolve("kubejs/server_scripts"));
		Files.writeString(server.resolve("kubejs/main.js"), "script", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("kubejs/server_scripts/secret.js"), "secret", StandardCharsets.UTF_8);
		ServerConfigJsons.GroupDeclaration synced = group("kubejs/**");
		synced.exclude = new LinkedHashSet<>(List.of("kubejs/server_scripts/**"));
		var candidate = scan(server, groups, Map.of("main", synced));
		assertTrue(candidate.manifest().groups().get("main").files().containsKey("kubejs/main.js"));
		assertFalse(candidate.manifest().groups().get("main").files().containsKey("kubejs/server_scripts/secret.js"));
		assertEquals(1, candidate.exclusions().size());
		assertEquals(ExcludedCandidate.Reason.EXCLUDED_BY_RULE, candidate.exclusions().get(0).reason());
	}

	@Test
	void negatedRulesSpareOnlyTheirOwnCopyAndKeepServerOwnedPaths() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(server.resolve("config"));
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(server.resolve("config/dup.txt"), "server build", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/dup.txt"), "client build", StandardCharsets.UTF_8);
		ServerConfigJsons.GroupDeclaration main = group("config/**", "!config/dup.txt");
		var candidate = scan(server, groups, Map.of("main", main));
		assertTrue(candidate.manifest().groups().get("main").files().containsKey("config/dup.txt"));
		assertEquals(
				0, candidate.exclusions().size(),
				"the synced copy is skipped but the group directory still provides the path");
		Files.createDirectories(groups.resolve("main/config/fancymenu"));
		Files.writeString(groups.resolve("main/config/options.txt"), "options", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/fancymenu/theme.txt"), "theme", StandardCharsets.UTF_8);
		ServerConfigJsons.GroupDeclaration editable = group();
		editable.editable = new LinkedHashSet<>(List.of("config/**", "!config/fancymenu/**"));
		var edited = scan(server, groups, Map.of("main", editable)).manifest().groups().get("main").files();
		assertTrue(edited.get("config/options.txt").editable());
		assertFalse(edited.get("config/fancymenu/theme.txt").editable());
	}

	@Test
	void negatedExclusionRulesAndEmptyFilesAndSeededJunkRulesBehave() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main/config"));
		Files.writeString(groups.resolve("main/pakku-params.json"), "params", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/pakku-keep.json"), "keep", StandardCharsets.UTF_8);
		Files.write(groups.resolve("main/config/marker"), new byte[0]);
		ServerConfigJsons.GroupDeclaration main = group();
		main.exclude = new LinkedHashSet<>(List.of("pakku-*.json", "!pakku-keep.json"));
		var candidate = scan(server, groups, Map.of("main", main));
		var files = candidate.manifest().groups().get("main").files();
		assertTrue(files.containsKey("pakku-keep.json"));
		assertFalse(files.containsKey("pakku-params.json"));
		assertEquals(1, candidate.exclusions().size());
		assertEquals("excluded by pakku-*.json", candidate.exclusions().get(0).message());
		assertTrue(files.containsKey("config/marker"));
		assertEquals(0L, files.get("config/marker").size());
		Path freshServer = Files.createDirectories(tempDir.resolve("fresh-server"));
		Path freshGroups = tempDir.resolve("fresh-groups");
		Files.createDirectories(freshGroups.resolve("main/config"));
		Files.writeString(freshGroups.resolve("main/config/old.bak"), "backup", StandardCharsets.UTF_8);
		Files.writeString(freshGroups.resolve("main/config/.gitkeep"), "keep", StandardCharsets.UTF_8);
		Files.writeString(freshGroups.resolve("main/config/kept.txt"), "kept", StandardCharsets.UTF_8);
		var fresh = scan(freshServer, freshGroups, new ServerConfigJsons.ServerConfigFieldsV3().modpack, null);
		var freshFiles = fresh.manifest().groups().get("main").files();
		assertTrue(freshFiles.containsKey("config/kept.txt"));
		assertFalse(freshFiles.containsKey("config/old.bak"));
		assertFalse(freshFiles.containsKey("config/.gitkeep"));
		assertEquals(2, fresh.exclusions().size());
		for (ExcludedCandidate exclusion : fresh.exclusions()) {
			assertEquals(ExcludedCandidate.Reason.EXCLUDED_BY_RULE, exclusion.reason());
		}
	}

	@Test
	void packWideExcludeEditableAndServerExclusionApplyUnlessGroupNegatesOrOverrides() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main/config"));
		Files.createDirectories(groups.resolve("extras/config"));
		Files.writeString(groups.resolve("main/config/skip.txt"), "skip", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("main/config/client.txt"), "client", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("extras/config/skip.txt"), "keep-me", StandardCharsets.UTF_8);
		Files.writeString(groups.resolve("extras/config/extra-client.txt"), "locked", StandardCharsets.UTF_8);
		writeModJar(groups.resolve("main/server.jar"), "server");
		writeModJar(groups.resolve("extras/server.jar"), "server");
		var modpack = new ServerConfigJsons.ModpackFields();
		modpack.autoExcludeServerSideMods = ServerSideModExclusion.METADATA;
		modpack.exclude = new LinkedHashSet<>(List.of("config/skip.txt"));
		modpack.editable = new LinkedHashSet<>(List.of("config/*.txt"));
		ServerConfigJsons.GroupDeclaration main = group();
		ServerConfigJsons.GroupDeclaration extras = group();
		extras.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		extras.exclude = new LinkedHashSet<>(List.of("!config/skip.txt"));
		extras.editable = new LinkedHashSet<>(List.of("!config/extra-client.txt"));
		modpack.groups = new LinkedHashMap<>(Map.of("main", main, "extras", extras));
		var candidate = scan(server, groups, modpack, null);
		var mainFiles = candidate.manifest().groups().get("main").files();
		var extrasFiles = candidate.manifest().groups().get("extras").files();
		assertFalse(mainFiles.containsKey("config/skip.txt"));
		assertFalse(mainFiles.containsKey("server.jar"));
		assertTrue(mainFiles.get("config/client.txt").editable());
		assertTrue(extrasFiles.containsKey("config/skip.txt"), "group ! negation overrides pack exclude");
		assertTrue(extrasFiles.containsKey("server.jar"), "group override DISABLED beats pack METADATA");
		assertFalse(extrasFiles.get("config/extra-client.txt").editable(), "group ! negation locks pack-editable file");
	}

	record Exclusion(
			String name,
			ServerSideModExclusion mode,
			JarKind kind,
			String environment,
			boolean present,
			String message) {}

	@ParameterizedTest(name = "{0}")
	@MethodSource("exclusions")
	void platformExclusionsFollowTheJarAndTheGroupRule(Exclusion exclusion) throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main"));
		Path jar = groups.resolve("main/example.jar");
		writeJar(jar, exclusion.kind());
		ServerConfigJsons.GroupDeclaration main = group();
		main.autoExcludeServerSideMods = exclusion.mode();
		PlatformSideVerdicts verdicts = exclusion.environment() == null ? null
				: modrinthAnswering(exclusion.environment(), jar);
		var candidate = scan(server, groups, Map.of("main", main), verdicts);
		boolean present = candidate.manifest().groups().get("main").files().containsKey("example.jar");
		assertEquals(exclusion.present(), present, exclusion.name());
		assertEquals(!present || exclusion.message() != null ? 1 : 0, candidate.exclusions().size(), exclusion.name());
		if (!present) {
			assertEquals(ExcludedCandidate.Reason.SERVER_SIDE_MOD, candidate.exclusions().get(0).reason());
			assertEquals(exclusion.message(), candidate.exclusions().get(0).message());
		}
	}

	static Stream<Arguments> exclusions() {
		return Stream.of(
				Arguments.of(
						new Exclusion(
								"fabric server environment", ServerSideModExclusion.METADATA, JarKind.FABRIC_SERVER,
								null, false, "detected as a server-side mod")),
				Arguments.of(
						new Exclusion(
								"forge ignore server version ships", ServerSideModExclusion.METADATA,
								JarKind.FORGE_IGNORE, null, true, null)),
				Arguments.of(
						new Exclusion(
								"forge match version never trusts the platform", ServerSideModExclusion.PLATFORMS,
								JarKind.FORGE_MATCH, "dedicated_server_only", true, null)),
				Arguments.of(
						new Exclusion(
								"nested jars withhold the display test", ServerSideModExclusion.PLATFORMS,
								JarKind.FORGE_NESTED_IGNORE, "dedicated_server_only", true, null)),
				Arguments.of(
						new Exclusion(
								"universal jar dedicated server only", ServerSideModExclusion.PLATFORMS, JarKind.FABRIC,
								"dedicated_server_only", false, "modrinth environment dedicated_server_only")),
				Arguments.of(
						new Exclusion(
								"server only environment stays", ServerSideModExclusion.PLATFORMS, JarKind.FABRIC,
								"server_only", true, null)),
				Arguments.of(
						new Exclusion(
								"strict drops server only", ServerSideModExclusion.PLATFORMS_STRICT, JarKind.FABRIC,
								"server_only", false, "modrinth environment server_only")),
				Arguments.of(
						new Exclusion(
								"strict drops client or server", ServerSideModExclusion.PLATFORMS_STRICT,
								JarKind.FABRIC, "client_or_server", false, "modrinth environment client_or_server")),
				Arguments.of(
						new Exclusion(
								"strict keeps client extras", ServerSideModExclusion.PLATFORMS_STRICT, JarKind.FABRIC,
								"server_only_client_optional", true, null)),
				Arguments.of(
						new Exclusion(
								"disabled keeps the metadata drop", ServerSideModExclusion.DISABLED,
								JarKind.FABRIC_SERVER, null, true, null)),
				Arguments.of(
						new Exclusion(
								"metadata keeps the platform verdict", null, JarKind.FABRIC, "dedicated_server_only",
								true, null)),
				Arguments.of(
						new Exclusion(
								"neoforge metadata keeps a server-declared side", ServerSideModExclusion.METADATA,
								JarKind.NEOFORGE_SERVER, null, true, null)),
				Arguments.of(
						new Exclusion(
								"neoforge platform drops a server-declared side", ServerSideModExclusion.PLATFORMS,
								JarKind.NEOFORGE_SERVER, "dedicated_server_only", false,
								"modrinth environment dedicated_server_only")));
	}

	@Test
	void platformExclusionDropsOnlyJarsNoShippedJarRequires() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path main = Files.createDirectories(tempDir.resolve("groups/main"));
		writeFabricMod(main.resolve("client.jar"), "client", "lib");
		writeFabricMod(main.resolve("lib.jar"), "lib", "lib_core");
		writeFabricMod(main.resolve("lib-core.jar"), "lib_core");
		writeFabricMod(main.resolve("server.jar"), "server", "server_lib");
		writeFabricMod(main.resolve("server-lib.jar"), "server_lib");
		ServerConfigJsons.GroupDeclaration group = group();
		group.autoExcludeServerSideMods = ServerSideModExclusion.PLATFORMS;

		var candidate = scan(
				server, tempDir.resolve("groups"), Map.of("main", group),
				modrinthAnswering(
						"dedicated_server_only", main.resolve("lib.jar"), main.resolve("lib-core.jar"),
						main.resolve("server.jar"), main.resolve("server-lib.jar")));

		assertEquals(
				Set.of("client.jar", "lib.jar", "lib-core.jar"),
				candidate.manifest().groups().get("main").files().keySet());
		assertEquals(
				Set.of("server.jar", "server-lib.jar"),
				candidate.exclusions()
						.stream()
						.map(exclusion -> exclusion.source().logicalPath())
						.collect(Collectors.toSet()));
	}

	@Test
	void platformExclusionAppliesOnlyToTheGroupThatAsked() throws Exception {
		Path server = Files.createDirectories(tempDir.resolve("server"));
		Path groups = tempDir.resolve("groups");
		Files.createDirectories(groups.resolve("main"));
		Files.createDirectories(groups.resolve("push"));
		Path universal = groups.resolve("main/universal.jar");
		writeModJar(universal);
		Files.copy(universal, groups.resolve("push/universal.jar"));
		ServerConfigJsons.GroupDeclaration main = group();
		main.autoExcludeServerSideMods = ServerSideModExclusion.PLATFORMS;
		ServerConfigJsons.GroupDeclaration push = group();
		push.autoExcludeServerSideMods = ServerSideModExclusion.METADATA;
		var candidate = scan(
				server, groups, Map.of("main", main, "push", push),
				modrinthAnswering("dedicated_server_only", universal));
		assertFalse(candidate.manifest().groups().get("main").files().containsKey("universal.jar"));
		assertTrue(candidate.manifest().groups().get("push").files().containsKey("universal.jar"));
	}

	@Test
	void sourceMutationAndTruncatedSnapshotsFailWithoutLeakingStagedFiles() throws Exception {
		Path sourcePath = Files.writeString(tempDir.resolve("source.txt"), "initial", StandardCharsets.UTF_8);
		Path staging = tempDir.resolve("staging");
		CandidateSource source = new CandidateSource(
				"main", "config/source.txt", CandidateSource.SourceKind.GROUP_DIRECTORY, sourcePath, null);
		AtomicInteger copies = new AtomicInteger();
		StableSourceSnapshotter mutating = new StableSourceSnapshotter((sourceFile, staged) -> {
			copies.incrementAndGet();
			HashUtils.CopiedContent copied = HashUtils.copyAndDigest(sourceFile, staged);
			Files.writeString(
					sourceFile, Files.readString(sourceFile, StandardCharsets.UTF_8) + "x", StandardCharsets.UTF_8);
			return copied;
		});
		CandidateBuildException failure = assertThrows(
				CandidateBuildException.class, () -> mutating.snapshot(source, false, staging, null, null, null, true));
		assertTrue(failure.getMessage().contains("changed while being snapshotted"));
		assertEquals(1, copies.get());
		assertStagingEmpty(staging);
		String original = "stable source content";
		Files.writeString(sourcePath, original, StandardCharsets.UTF_8);
		StableSourceSnapshotter truncating = new StableSourceSnapshotter((sourceFile, staged) -> {
			byte[] bytes = Files.readAllBytes(sourceFile);
			Files.write(staged, Arrays.copyOf(bytes, bytes.length - 1));
			return HashUtils.digestFile(staged);
		});
		CandidateBuildException truncated = assertThrows(
				CandidateBuildException.class,
				() -> truncating.snapshot(source, false, staging, null, null, null, true));
		assertTrue(truncated.getMessage().contains("snapshot"));
		assertEquals(original, Files.readString(sourcePath, StandardCharsets.UTF_8));
		assertStagingEmpty(staging);
	}

	@Test
	void identityOnlySnapshotsDoNotCopyAndTrustedCasObjectsAreNotRestaged() throws Exception {
		Path pack = tempDir.resolve("resourcepacks/pack.zip");
		Files.createDirectories(pack.getParent());
		Files.write(pack, new byte[4096]);
		CandidateSource source = new CandidateSource(
				"main", "resourcepacks/pack.zip", CandidateSource.SourceKind.GROUP_DIRECTORY, pack, null);
		AtomicInteger copies = new AtomicInteger();
		StableSourceSnapshotter snapshotter = new StableSourceSnapshotter((sourceFile, staged) -> {
			copies.incrementAndGet();
			return HashUtils.copyAndDigest(sourceFile, staged);
		});
		try (FileCache cache = new FileCache(tempDir.resolve("file-cache"))) {
			StableSourceSnapshotter.Snapshot first = snapshotter.snapshot(
					source, false, tempDir.resolve("staging"), cache, null, tempDir.resolve("objects"), false);
			StableSourceSnapshotter.Snapshot second = snapshotter.snapshot(
					source, false, tempDir.resolve("staging"), cache, null, tempDir.resolve("objects"), false);
			assertNotNull(first.file().sha1());
			assertNotNull(first.file().murmur());
			assertNull(first.object());
			assertEquals(first.file().sha1(), second.file().sha1());
			assertEquals(first.file().murmur(), second.file().murmur());
			assertEquals(0, copies.get());
		}
		Path staging = tempDir.resolve("cas-staging");
		Path objects = tempDir.resolve("objects");
		try (FileCache cache = new FileCache(tempDir.resolve("cas-cache"))) {
			StableSourceSnapshotter.Snapshot first = snapshotter
					.snapshot(source, false, staging, cache, null, objects, true);
			assertNotNull(first.object());
			Path object = DataRootResolver.objectFile(objects, first.file().sha1());
			Files.createDirectories(object.getParent());
			Files.move(first.object().stagedPath(), object);
			StableSourceSnapshotter.Snapshot second = snapshotter
					.snapshot(source, false, staging, cache, null, objects, true);
			assertNull(second.object());
			assertEquals(first.file().sha1(), second.file().sha1());
			assertEquals(1, copies.get());
		}
	}

	@Test
	void snapshotsReuseHashAndMurmurWithoutReadingWarmSourcesOrObjects() throws Exception {
		Path sourcePath = tempDir.resolve("resourcepacks/pack.zip");
		Files.createDirectories(sourcePath.getParent());
		Files.write(sourcePath, ("resource-pack-bytes " + "x".repeat(96 * 1024)).getBytes(StandardCharsets.UTF_8));
		Files.setLastModifiedTime(sourcePath, FileTime.from(Instant.now().minusSeconds(60)));
		String expectedMurmur = HashUtils.getCurseforgeMurmurHash(sourcePath);
		CandidateSource source = new CandidateSource(
				"main", "resourcepacks/pack.zip", CandidateSource.SourceKind.GROUP_DIRECTORY, sourcePath, null);
		Path staging = tempDir.resolve("pass-staging");
		Path objects = tempDir.resolve("pass-objects");
		AtomicInteger copies = new AtomicInteger();
		StableSourceSnapshotter snapshotter = new StableSourceSnapshotter((sourceFile, staged) -> {
			copies.incrementAndGet();
			return HashUtils.copyAndDigest(sourceFile, staged);
		});
		try (FileCache cache = new FileCache(tempDir.resolve("pass-cache.bin"))) {
			FileCache.resetComputedHashCount();
			StableSourceSnapshotter.Snapshot preview = snapshotter
					.snapshot(source, false, staging, cache, null, objects, false);
			assertEquals(expectedMurmur, preview.file().murmur());
			assertEquals(0, copies.get());
			assertEquals(1, FileCache.computedHashCount());

			FileCache.resetComputedHashCount();
			StableSourceSnapshotter.Snapshot published = snapshotter
					.snapshot(source, false, staging, cache, null, objects, true);
			assertNotNull(published.object());
			assertEquals(preview.file().sha1(), published.file().sha1());
			assertEquals(expectedMurmur, published.file().murmur());
			assertEquals(1, copies.get());
			assertEquals(0, FileCache.computedHashCount(), "publish reuses the preview's hash and murmur");

			Path object = DataRootResolver.objectFile(objects, published.file().sha1());
			Files.createDirectories(object.getParent());
			Files.move(published.object().stagedPath(), object);
			Files.setLastModifiedTime(object, FileTime.from(Instant.now().minusSeconds(60)));
			cache.overwriteCache(object, published.file().sha1());

			copies.set(0);
			FileCache.resetComputedHashCount();
			StableSourceSnapshotter.Snapshot warm = snapshotter
					.snapshot(source, false, staging, cache, null, objects, true);
			assertNull(warm.object());
			assertEquals(published.file().sha1(), warm.file().sha1());
			assertEquals(expectedMurmur, warm.file().murmur());
			assertEquals(0, copies.get());
			assertEquals(0, FileCache.computedHashCount(), "a warm snapshot reads neither the source nor its object");
		}
		try (FileCache cache = new FileCache(tempDir.resolve("cold-publish-cache.bin"))) {
			AtomicInteger coldCopies = new AtomicInteger();
			StableSourceSnapshotter cold = new StableSourceSnapshotter((sourceFile, staged) -> {
				coldCopies.incrementAndGet();
				return HashUtils.copyAndDigest(sourceFile, staged);
			});
			FileCache.resetComputedHashCount();
			StableSourceSnapshotter.Snapshot published = cold.snapshot(
					source, false, tempDir.resolve("cold-staging"), cache, null, tempDir.resolve("cold-objects"), true);
			assertNotNull(published.object());
			assertEquals(expectedMurmur, published.file().murmur());
			assertEquals(1, coldCopies.get());
			assertEquals(1, FileCache.computedHashCount());
		}
	}

	@Test
	void symbolicLinkSourceIsRejectedWithoutCreatingAStagedObject() throws Exception {
		Path target = Files.writeString(tempDir.resolve("target.txt"), "target", StandardCharsets.UTF_8);
		Path sourcePath = tempDir.resolve("source.txt");
		try {
			Files.createSymbolicLink(sourcePath, target);
		} catch (UnsupportedOperationException | SecurityException | IOException e) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + e);
		}
		Path staging = tempDir.resolve("symlink-staging");
		CandidateSource source = new CandidateSource(
				"main", "config/source.txt", CandidateSource.SourceKind.GROUP_DIRECTORY, sourcePath, null);
		assertThrows(
				CandidateBuildException.class,
				() -> new StableSourceSnapshotter().snapshot(source, false, staging, null, null, null, true));
		assertFalse(Files.exists(staging, LinkOption.NOFOLLOW_LINKS));
	}

	private static void assertStagingEmpty(Path staging) throws IOException {
		assertTrue(Files.isDirectory(staging, LinkOption.NOFOLLOW_LINKS));
		try (var files = Files.list(staging)) {
			assertEquals(0, files.count());
		}
	}

	@Test
	void pathRulesMatchPositiveRulesUnlessANegatedRuleVetoesThem() {
		PathRuleSet rules = new PathRuleSet(
				List.of("config/**", "assets/**", "!config/secret.txt", "!config/fancymenu/**"));
		assertTrue(rules.matches("config/emoji.json"));
		assertTrue(rules.evaluate("config/emoji.json").matched());
		assertEquals("config/**", rules.evaluate("config/emoji.json").decisiveRule());
		assertFalse(rules.evaluate("config/fancymenu/theme.txt").matched());
		assertEquals("!config/fancymenu/**", rules.evaluate("config/fancymenu/theme.txt").decisiveRule());
		assertTrue(rules.evaluate("assets/pack.zip").matched());
		assertFalse(rules.evaluate("config/secret.txt").matched());
		assertFalse(rules.evaluate("mods/test.jar").matched());
	}

	@Test
	void pathRulesUseGitignoreGlobSpellingAndSafeScanRoots() {
		assertTrue(new PathRuleSet(List.of("mods\\*.jar", "!mods\\client\\**")).evaluate("mods/sodium.jar").matched());
		assertFalse(
				new PathRuleSet(List.of("mods\\*.jar", "!mods\\client\\**")).evaluate("mods/client/iris.jar")
						.matched());
		assertEquals(Set.of("mods"), new PathRuleSet(List.of("mods\\*.jar", "!mods\\client\\**")).safeScanRoots());
		PathRuleSet caseSensitive = new PathRuleSet(List.of("Mods/*.jar"));
		assertTrue(caseSensitive.matches("Mods/foo.jar"));
		assertFalse(caseSensitive.matches("mods/foo.jar"));
		PathRuleSet globs = new PathRuleSet(List.of("{mods,config}/*.jar", "kubejs/[ab].js", "mods/[!x]*.jar"));
		assertTrue(globs.matches("mods/sodium.jar"));
		assertTrue(globs.matches("config/foo.jar"));
		assertFalse(globs.matches("resourcepacks/pack.jar"));
		assertTrue(globs.matches("kubejs/a.js"));
		assertFalse(globs.matches("kubejs/c.js"));
		assertFalse(globs.matches("mods/x.jasper"));
		PathRuleSet hidden = new PathRuleSet(List.of("**/.*"));
		assertTrue(hidden.matches(".env"));
		assertTrue(hidden.matches("foo/.env"));
		PathRuleSet junk = new PathRuleSet(List.of("**/*.{tmp,disabled,bak}"));
		for (String path : List.of("a.tmp", "dir/a.tmp", "a.disabled", "dir/a.bak")) {
			assertTrue(junk.matches(path), path);
		}
		PathRuleSet hiddenDirs = new PathRuleSet(List.of("**/.*/**"));
		assertTrue(hiddenDirs.matches(".git/config"));
		assertTrue(hiddenDirs.matches("foo/.git/config"));
	}

	@Test
	void pathRulesRejectBlankOrNullSpellings() {
		assertThrows(IllegalArgumentException.class, () -> new PathRuleSet(List.of(" ")));
		assertThrows(IllegalArgumentException.class, () -> new PathRuleSet(List.of("!")));
		assertTrue(new PathRuleSet(List.of()).isEmpty());
		assertEquals(Set.of(), new PathRuleSet(List.of()).safeScanRoots());
	}

	@Test
	void contentTreeTokenKeepsTheV1TripleEncodingAndCollapsesEqualBytes() {
		GroupManifest unique = TestPacks.manifest("d", "config/example.txt", "hello");
		assertEquals("fbc5bb0f30aefdc5f124b2243c1f155b4e394cbc", ContentTree.tokenOf(unique));
		GroupManifest shared = exclusive("same-bytes", "same-bytes");
		assertEquals(1, ContentTree.fromManifest(shared).size());
		assertEquals(
				ContentTree.tokenOf(TestPacks.manifest("only", "config/example.txt", "same-bytes")),
				ContentTree.tokenOf(shared));
	}

	@Test
	void exclusiveVariantsAreTwoTriplesAndANewOneDiffsAsAdded() {
		GroupManifest manifest = exclusive("performance-rrls", "fantasy-rrls");
		ContentTree tree = ContentTree.fromManifest(manifest);
		assertEquals(2, tree.size());
		assertEquals(Set.of(sha1("performance-rrls"), sha1("fantasy-rrls")), tree.objectHashes());
		ContentTree before = ContentTree.fromManifest(TestPacks.manifest("one", "config/example.txt", "content-one"));
		ContentTree after = ContentTree.fromManifest(exclusive("content-one", "content-two"));
		List<JournalEntry.Change> changes = before.diff(after);
		assertEquals(1, changes.size());
		JournalEntry.Change change = changes.get(0);
		assertEquals(JournalEntry.Change.Kind.ADDED, change.kind());
		assertEquals(sha1("content-two"), change.toSha1());
		assertEquals("config/example.txt", change.path());
	}
	enum JarKind {
		FABRIC, FABRIC_SERVER, FORGE_IGNORE, FORGE_MATCH, FORGE_NESTED_IGNORE, NEOFORGE_SERVER, PLAIN, GAMELIBRARY
	}
	private ModpackCandidate scan(
			Path server,
			Path groups,
			Map<String, ServerConfigJsons.GroupDeclaration> declarations) throws Exception {
		return scan(server, groups, declarations, null);
	}

	private ModpackCandidate scan(
			Path server,
			Path groups,
			Map<String, ServerConfigJsons.GroupDeclaration> declarations,
			PlatformSideVerdicts sideVerdicts) throws Exception {
		var modpack = new ServerConfigJsons.ModpackFields();
		modpack.exclude = Set.of();
		modpack.editable = Set.of();
		modpack.groups = declarations;
		return scan(server, groups, modpack, sideVerdicts);
	}

	private ModpackCandidate scan(
			Path server,
			Path groups,
			ServerConfigJsons.ModpackFields modpack,
			PlatformSideVerdicts sideVerdicts) throws Exception {
		Executor direct = Runnable::run;
		var request = new ModpackCandidateScanner.Request(
				"abc1234", "Test", "1", "fabric", "1", "1", server, groups, modpack, tempDir.resolve("staging"), direct,
				null, null, null, true, PackOwnedFiles.NONE);
		return new ModpackCandidateScanner(sideVerdicts).scan(request);
	}

	private PlatformSideVerdicts modrinthAnswering(String environment, Path... jars) throws IOException {
		Map<String, ModrinthAPI> listed = new HashMap<>();
		for (Path jar : jars) {
			String sha1 = HashUtils.normalizeSha1(HashUtils.getHash(jar));
			listed.put(
					sha1, new ModrinthAPI("mod", "https://cdn.example/a.jar", "1.0.0", "a.jar", 1L, sha1, environment));
		}
		return new PlatformSideVerdicts(
				Identity.of(tempDir.resolve("platform-cache")).platforms,
				hashes -> hashes.stream().map(listed::get).filter(Objects::nonNull).toList());
	}

	private static ServerConfigJsons.GroupDeclaration group(String... rules) {
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(List.of(rules));
		return group;
	}

	private static void writeJar(Path path, JarKind kind) throws IOException {
		switch (kind) {
			case FABRIC -> writeModJar(path, null);
			case FABRIC_SERVER -> writeModJar(path, "server");
			case FORGE_IGNORE -> writeForgeJar(path, "IGNORE_SERVER_VERSION", false);
			case FORGE_MATCH -> writeForgeJar(path, null, false);
			case FORGE_NESTED_IGNORE -> writeForgeJar(path, "IGNORE_SERVER_VERSION", true);
			case NEOFORGE_SERVER -> writeNeoForgeJar(path, "SERVER");
			case PLAIN -> writePlainJar(path);
			case GAMELIBRARY -> writeGamelibraryWrapper(path);
		}
	}

	private static void writePlainJar(Path path) throws IOException {
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("readme.txt"));
			jar.write("not a mod".getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private static void writeGamelibraryWrapper(Path path) throws IOException {
		Manifest manifest = new Manifest();
		manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
		manifest.getMainAttributes().putValue("FMLModType", "GAMELIBRARY");
		ByteArrayOutputStream nested = new ByteArrayOutputStream();
		try (JarOutputStream inner = new JarOutputStream(nested)) {
			inner.putNextEntry(new JarEntry("META-INF/neoforge.mods.toml"));
			inner.write(
					"modLoader = \"javafml\"\n[[mods]]\nmodId = \"mezz_config\"\nversion = \"0.6.9\"\n"
							.getBytes(StandardCharsets.UTF_8));
			inner.closeEntry();
		}
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path), manifest)) {
			jar.putNextEntry(new JarEntry("META-INF/jarjar/mezz_config.jar"));
			jar.write(nested.toByteArray());
			jar.closeEntry();
		}
	}

	private static void writeModJar(Path path) throws IOException {
		writeModJar(path, null);
	}

	private static void writeModJar(Path path, String environment) throws IOException {
		String json = environment == null ? "{\"schemaVersion\":1,\"id\":\"testmod\",\"version\":\"1.0.0\"}"
				: "{\"schemaVersion\":1,\"id\":\"testmod\",\"version\":\"1.0.0\",\"environment\":\"" + environment
						+ "\"}";
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write(json.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private static void writeFabricMod(Path path, String id, String... requires) throws IOException {
		String depends = Stream.of(requires)
				.map(required -> "\"" + required + "\":\"*\"")
				.collect(Collectors.joining(","));
		String json = "{\"schemaVersion\":1,\"id\":\"" + id + "\",\"version\":\"1.0.0\",\"depends\":{" + depends + "}}";
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("fabric.mod.json"));
			jar.write(json.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private static void writeNeoForgeJar(Path path, String minecraftSide) throws IOException {
		String toml = "modLoader = \"javafml\"\nloaderVersion = \"[1,)\"\n[[mods]]\nmodId = \"testmod\"\nversion = \"1.0.0\"\n[[dependencies.testmod]]\nmodId = \"minecraft\"\ntype = \"required\"\nside = \""
				+ minecraftSide + "\"\n";
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("META-INF/neoforge.mods.toml"));
			jar.write(toml.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
		}
	}

	private static void writeForgeJar(Path path, String displayTest, boolean nestedJar) throws IOException {
		String toml = "modLoader = \"javafml\"\nloaderVersion = \"[47,)\"\n[[mods]]\nmodId = \"testmod\"\nversion = \"1.0.0\"\n"
				+ (displayTest == null ? "" : "displayTest = \"" + displayTest + "\"\n");
		try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(path))) {
			jar.putNextEntry(new JarEntry("META-INF/mods.toml"));
			jar.write(toml.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
			if (nestedJar) {
				jar.putNextEntry(new JarEntry("META-INF/jarjar/nested.jar"));
				jar.write(EMPTY_ZIP);
				jar.closeEntry();
			}
		}
	}

	private static GroupManifest exclusive(String first, String second) {
		CategoryFields category = new CategoryFields();
		category.name = "Variant";
		category.pick = CategoryPickMode.AT_MOST_ONE;
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.categories = Map.of("variant", category);
		fields.groups = new TreeMap<>(Map.of("performance", exclusiveGroup(first), "fantasy", exclusiveGroup(second)));
		return GroupManifestValidator.validate(fields);
	}

	private static ModpackGroupFields exclusiveGroup(String content) {
		ModpackGroupFields group = new ModpackGroupFields();
		group.category = "variant";
		group.selection = GroupSelectionMode.OPTIONAL;
		group.files = Map.of(
				"config/example.txt",
				new GroupFileFields(String.valueOf(content.length()), false, sha1(content), null));
		return group;
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	private static final byte[] EMPTY_ZIP = {0x50, 0x4B, 0x05, 0x06, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0};
}
