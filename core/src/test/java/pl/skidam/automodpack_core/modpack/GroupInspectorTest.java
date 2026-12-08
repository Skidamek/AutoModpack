package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.host.GroupInspector;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

/** Group folder imports and the inspector's missing and empty group flags. */

class GroupInspectorTest extends ServerGenerationFixtures {

	@Test
	void importFoldersAddsNonEmptyValidFoldersAndInspectorFlagsMissingAndEmptyGroups() throws Exception {
		Path serverToml = tempDir.resolve("server.toml");
		ServerConfigJsons.ServerConfigFieldsV3 initial = TomlConfigs.readOrCreate(
				serverToml, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new);
		Path groupRoot = tempDir.resolve("host-modpack");
		Files.createDirectories(groupRoot.resolve("main"));
		Files.createDirectories(groupRoot.resolve("shaders"));
		Files.writeString(groupRoot.resolve("shaders/pack.txt"), "s", StandardCharsets.UTF_8);
		Files.createDirectories(groupRoot.resolve("empty-dir"));
		Files.createDirectories(groupRoot.resolve("Invalid.Name"));
		Files.writeString(groupRoot.resolve("Invalid.Name/x.txt"), "x", StandardCharsets.UTF_8);
		GroupInspector.ImportResult result = GroupInspector.importFolders(serverToml, groupRoot, initial.modpack, null);
		assertEquals(List.of("shaders"), result.imported());
		assertEquals(List.of("empty-dir (empty folder)"), result.skipped());
		assertTrue(
				result.warnings().stream().anyMatch(warning -> warning.contains("Invalid.Name")),
				result.warnings().toString());
		assertTrue(
				TomlConfigs.read(serverToml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow().modpack.groups
						.containsKey("shaders"));
		ServerConfigJsons.ServerConfigFieldsV3 cfg = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = GroupSelectionMode.REQUIRED;
		ServerConfigJsons.GroupDeclaration shaders = new ServerConfigJsons.GroupDeclaration();
		shaders.selection = GroupSelectionMode.OPTIONAL;
		ServerConfigJsons.GroupDeclaration empty = new ServerConfigJsons.GroupDeclaration();
		empty.selection = GroupSelectionMode.OPTIONAL;
		cfg.modpack.groups = new LinkedHashMap<>();
		cfg.modpack.groups.put("main", main);
		cfg.modpack.groups.put("shaders", shaders);
		cfg.modpack.groups.put("empty", empty);
		Path inspectRoot = tempDir.resolve("host-modpack-inspect");
		Files.createDirectories(inspectRoot.resolve("main"));
		Files.createDirectories(inspectRoot.resolve("empty"));
		GroupManifest published = manifestOf(
				Map.of(
						"main", GroupSelectionMode.REQUIRED, "shaders", GroupSelectionMode.OPTIONAL, "empty",
						GroupSelectionMode.OPTIONAL),
				Map.of("main", Map.of("config/a.txt", "a")));
		List<String> overview = GroupInspector.overview(cfg.modpack, published, inspectRoot);
		assertTrue(
				overview.stream().anyMatch(line -> line.contains("shaders") && line.contains("[missing folder]")),
				overview.toString());
		assertTrue(
				overview.stream().anyMatch(line -> line.contains("empty") && line.contains("[empty]")),
				overview.toString());
		assertTrue(overview.stream().anyMatch(line -> line.contains("server.toml")), overview.toString());
		assertTrue(
				GroupInspector.detail(cfg.modpack, "shaders", published, inspectRoot)
						.orElseThrow()
						.stream()
						.anyMatch(
								line -> line.contains("host-modpack/shaders/ does not exist")
										&& line.contains("[groups.shaders]")));
		assertTrue(
				GroupInspector.detail(cfg.modpack, "empty", published, inspectRoot)
						.orElseThrow()
						.stream()
						.anyMatch(line -> line.contains("no published files") && line.contains("[groups.empty]")));
	}
}
