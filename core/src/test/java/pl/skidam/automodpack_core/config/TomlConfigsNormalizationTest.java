package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;

/** Server config rule normalization: posted path prefixes, own-group stripping, and null declarations. */

class TomlConfigsNormalizationTest {

	@Test
	void preservesRuleOrderAndNormalizesPostedPathsWithoutDroppingNegations() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.modpack.exclude = new LinkedHashSet<>(List.of("/logs/*.log", "!/logs/keep.log"));
		config.modpack.editable = new LinkedHashSet<>(List.of("//options.txt", "!/config/locked.json"));
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(
				List.of(
						"/mods/*.jar", "/automodpack/host-modpack/main/extra", "!kubejs/server_scripts/**",
						"!/kubejs/assets/**"));
		group.exclude = new LinkedHashSet<>(
				List.of("/automodpack/host-modpack/main/secret.bin", "!/automodpack/host-modpack/main/keep.bin"));
		group.editable = new LinkedHashSet<>(List.of("//config/**"));
		config.modpack.groups = new LinkedHashMap<>(Map.of("main", group));
		TomlConfigs.normalizeServer(config);
		assertEquals(List.of("logs/*.log", "!logs/keep.log"), List.copyOf(config.modpack.exclude));
		assertEquals(List.of("options.txt", "!config/locked.json"), List.copyOf(config.modpack.editable));
		assertEquals(
				List.of("mods/*.jar", "!kubejs/server_scripts/**", "!kubejs/assets/**"), List.copyOf(group.fromServer));
		assertEquals(List.of("secret.bin", "!keep.bin"), List.copyOf(group.exclude));
		assertEquals(List.of("config/**"), List.copyOf(group.editable));
	}

	@Test
	void hostModpackRulesStripOnlyTheirOwnGroupPrefix() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration group = new ServerConfigJsons.GroupDeclaration();
		group.fromServer = new LinkedHashSet<>(
				List.of("automodpack/host-modpack/main/extra", "!automodpack/host-modpack/main/skip/**"));
		group.exclude = new LinkedHashSet<>(
				List.of(
						"automodpack/host-modpack/main/**", "automodpack/host-modpack/other/**",
						"/automodpack/host-modpack/main", "automodpack/host-modpack/main/**/**",
						"automodpack/host-modpack/main/**/*"));
		config.modpack.groups = new LinkedHashMap<>(Map.of("main", group));
		TomlConfigs.normalizeServer(config);
		assertEquals(
				List.of(), List.copyOf(group.fromServer),
				"own-group synced rules are redundant: the directory is included in full");
		assertEquals(
				List.of("automodpack/host-modpack/other/**"), List.copyOf(group.exclude),
				"only whole-directory remainders collapse; a foreign group stays verbatim");
	}

	@Test
	void nullGroupAndCategoryDeclarationsAreInvalid() {
		ServerConfigFieldsV3 nullCategory = new ServerConfigFieldsV3();
		nullCategory.modpack.categories = new LinkedHashMap<>();
		nullCategory.modpack.categories.put("broken", null);
		assertThrows(ConfigTools.ConfigParseException.class, () -> TomlConfigs.normalizeServer(nullCategory));
		ServerConfigFieldsV3 nullGroup = new ServerConfigFieldsV3();
		Map<String, ServerConfigJsons.GroupDeclaration> groups = new LinkedHashMap<>();
		groups.put("main", null);
		nullGroup.modpack.groups = groups;
		assertThrows(ConfigTools.ConfigParseException.class, () -> TomlConfigs.normalizeServer(nullGroup));
	}
}
