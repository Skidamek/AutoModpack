package pl.skidam.automodpack_core.modpack.boot;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import pl.skidam.automodpack_core.config.merge.ConfigMerger;
import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.loader.ModRequirement;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Builds a pack of groups with mods whose versions are whole numbers and whose ranges are {@code >=n}, {@code <n} or {@code n}. */
final class BootFixtures {
	private final String loader;
	private final ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
	private final Map<String, List<JarFacts>> jars = new LinkedHashMap<>();
	private final Map<String, ShippedMods.OverrideFile> overrides = new LinkedHashMap<>();
	private byte[] serverOverrides;
	private String mcVersion = "5";

	BootFixtures(String loader) {
		this.loader = loader;
		fields.modpackId = "abc1234";
		fields.categories = new LinkedHashMap<>();
		fields.groups = new LinkedHashMap<>();
	}

	BootFixtures category(String id, CategoryPickMode pick) {
		var category = new CategoryFields();
		category.pick = pick;
		fields.categories.put(id, category);
		return this;
	}

	BootFixtures group(String id, GroupSelectionMode selection, JarFacts... shipped) {
		var group = new ModpackGroupFields();
		group.selection = selection;
		fields.groups.put(id, group);
		jars.put(id, List.of(shipped));
		return this;
	}

	ModpackGroupFields fieldsOf(String group) {
		return fields.groups.get(group);
	}

	BootFixtures overrides(String group, String content) {
		overrides.put(group, new ShippedMods.OverrideFile(content.getBytes(StandardCharsets.UTF_8), false));
		return this;
	}

	/** The same as {@link #overrides}, shipped as a partial file. */
	BootFixtures partialOverrides(String group, String content) {
		overrides.put(group, new ShippedMods.OverrideFile(content.getBytes(StandardCharsets.UTF_8), true));
		return this;
	}

	private static byte[] merge(String path, List<byte[]> layers) throws IOException {
		return ConfigMerger
				.apply(path, null, layers.stream().map(layer -> new ConfigMerger.Layer(layer, false)).toList(), null)
				.bytes();
	}

	BootFixtures serverOverrides(String content) {
		serverOverrides = content.getBytes(StandardCharsets.UTF_8);
		return this;
	}

	BootFixtures hideVersions() {
		mcVersion = null;
		return this;
	}

	GroupManifest manifest() {
		return GroupManifestValidator.validate(fields);
	}

	ShippedMods shipped() {
		return new ShippedMods(
				jars, overrides.isEmpty() ? Map.of() : Map.of(rules().overrideFile(), overrides), BootFixtures::merge);
	}

	BootRules rules() {
		return new BootRules(loader, BootFixtures::satisfies, mcVersion, mcVersion, null);
	}

	/** The report as the admin reads it, one line per headline and explanation. */
	List<String> report() {
		List<String> lines = new ArrayList<>();
		for (BootReport.Problem problem : GroupBootCheck.run(manifest(), shipped(), rules(), serverOverrides)
				.problems()) {
			lines.add(problem.headline());
			lines.addAll(problem.lines());
		}
		return lines;
	}

	private static boolean satisfies(String modId, String version, String range) {
		if (range.equals("*")) return true;
		int number = Integer.parseInt(version);
		if (range.startsWith(">=")) return number >= Integer.parseInt(range.substring(2));
		if (range.startsWith("<")) return number < Integer.parseInt(range.substring(1));
		return number == Integer.parseInt(range);
	}

	DeclaredMod mod(String id, String version, String... rules) {
		List<ModRequirement> requirements = new ArrayList<>();
		for (String rule : rules) {
			String[] parts = rule.split(" ");
			ModRequirement.Kind kind = switch (parts[0]) {
				case "needs" -> ModRequirement.Kind.REQUIRED;
				case "optional" -> ModRequirement.Kind.OPTIONAL;
				case "breaks" -> ModRequirement.Kind.INCOMPATIBLE;
				default -> throw new IllegalArgumentException(rule);
			};
			requirements.add(new ModRequirement(kind, parts[1], parts.length > 2 ? List.of(parts[2]) : List.of()));
		}
		return new DeclaredMod(loader, id, version, Set.of(), ModEnvironment.UNIVERSAL, false, requirements);
	}

	JarFacts jar(DeclaredMod root, DeclaredMod... nested) {
		return jar(ModEnvironment.UNIVERSAL, root, nested);
	}

	static JarFacts jar(ModEnvironment environment, DeclaredMod root, DeclaredMod... nested) {
		List<DeclaredMod> mods = new ArrayList<>(List.of(root));
		for (DeclaredMod mod : nested) {
			mods.add(
					new DeclaredMod(
							mod.loader(), mod.id(), mod.version(), mod.provides(), mod.environment(), true,
							mod.requirements()));
		}
		return new JarFacts(
				true, Set.of(root.id()), HashUtils.sha1(mods.toString().getBytes(StandardCharsets.UTF_8)),
				root.version(), Path.of(root.id() + "-" + root.version() + ".jar"), Set.of(), Set.of(), root.id(),
				environment, null, Set.of(), Set.of(root.loader()), mods);
	}
}
