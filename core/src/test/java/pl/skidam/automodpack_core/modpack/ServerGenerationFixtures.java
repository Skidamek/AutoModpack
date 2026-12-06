package pl.skidam.automodpack_core.modpack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.Hosting;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.loader.LoaderManagerService.ModPlatform;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Shared temporary-directory helpers and the process-wide runtime swap for the server generation tests. */

class ServerGenerationFixtures {

	@TempDir
	Path tempDir;

	static final String HASH_A = "86f7e437faa5a7fce15d1ddcb9eaeaea377667b8";

	static final String HASH_B = "e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98";
	ModpackCandidate candidate(String description, String content) throws IOException {
		return candidate(tempDir.resolve("state"), Map.of("config/example.txt", content), description);
	}

	ModpackCandidate candidate(Path root, String description, String content) throws IOException {
		return candidate(root, Map.of("config/example.txt", content), description);
	}

	ModpackCandidate candidate(Map<String, String> files) throws IOException {
		return candidate(files, "multi");
	}

	ModpackCandidate candidate(Map<String, String> files, String description) throws IOException {
		return candidate(tempDir.resolve("state"), files, description);
	}

	ModpackCandidate candidate(Path root, Map<String, String> files, String description) throws IOException {
		Path staging = Files.createDirectories(root.resolve("staging"));
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> entries = new TreeMap<>();
		TreeMap<String, StagedObject> staged = new TreeMap<>();
		for (var entry : files.entrySet()) {
			Path stagedPath = Files.createTempFile(staging, "candidate-", ".staged");
			Files.writeString(stagedPath, entry.getValue(), StandardCharsets.UTF_8);
			String hash = sha1(entry.getValue());
			entries.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(entry.getValue().length()), false, hash, null));
			staged.put(hash, new StagedObject(hash, entry.getValue().length(), stagedPath));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = entries;
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
	}

	ModpackCandidate sharedCandidate(Path state, String modpackId, String content) throws IOException {
		Path staging = Files.createDirectories(state.resolve("staging"));
		Path staged = Files.createTempFile(staging, "c-", ".staged");
		Files.writeString(staged, content, StandardCharsets.UTF_8);
		String hash = sha1(content);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.description = "g";
		group.files = Map.of("config/x.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length()), false, hash, null));
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), new TreeMap<>(Map.of(hash, new StagedObject(hash, content.length(), staged))), List.of());
	}

	ModpackCandidate exclusiveCandidate(String performanceContent, String fantasyContent) throws IOException {
		Path staging = Files.createDirectories(tempDir.resolve("state").resolve("staging"));
		Path performanceFile = Files.createTempFile(staging, "performance-", ".staged");
		Path fantasyFile = Files.createTempFile(staging, "fantasy-", ".staged");
		Files.writeString(performanceFile, performanceContent, StandardCharsets.UTF_8);
		Files.writeString(fantasyFile, fantasyContent, StandardCharsets.UTF_8);
		String performanceHash = sha1(performanceContent);
		String fantasyHash = sha1(fantasyContent);
		var variant = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		variant.name = "Variant";
		variant.pick = CategoryPickMode.AT_MOST_ONE;
		var performance = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		performance.category = "variant";
		performance.selection = GroupSelectionMode.OPTIONAL;
		performance.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(performanceContent.length()), false, performanceHash, null));
		var fantasy = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		fantasy.category = "variant";
		fantasy.selection = GroupSelectionMode.OPTIONAL;
		fantasy.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(fantasyContent.length()), false, fantasyHash, null));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.categories = Map.of("variant", variant);
		fields.groups = Map.of("performance", performance, "fantasy", fantasy);
		TreeMap<String, StagedObject> staged = new TreeMap<>();
		staged.put(performanceHash, new StagedObject(performanceHash, performanceContent.length(), performanceFile));
		staged.put(fantasyHash, new StagedObject(fantasyHash, fantasyContent.length(), fantasyFile));
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
	}

	static GroupManifest manifest(String description, String content) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length()), false, sha1(content), null));
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	static String storePolicyObject(Path objects, GroupManifest manifest) throws IOException {
		byte[] bytes = ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8);
		String policySha1 = HashUtils.sha1(bytes);
		Path object = DataRootResolver.objectFile(objects, policySha1);
		Files.createDirectories(object.getParent());
		Files.write(object, bytes);
		return policySha1;
	}

	static String receipt(Path objects) throws IOException {
		try (var receipts = Files.list(objects.getParent().resolve("object-owners"))) {
			Path receipt = receipts.filter(path -> path.getFileName().toString().endsWith(".server.json")).findFirst().orElseThrow();
			return Files.readString(receipt);
		}
	}

	DataRootResolver.Location location(Path shared, String instance) {
		return new DataRootResolver.Location(shared, HashUtils.sha1(instance), tempDir.resolve(instance));
	}

	DataRootResolver.Location location(Path objects) {
		return new DataRootResolver.Location(objects.getParent(), HashUtils.sha1("test:" + objects), objects.getParent());
	}

	static boolean leftovers(Path state, String prefix) throws IOException {
		try (var leftovers = Files.list(state)) {
			return leftovers.anyMatch(path -> path.getFileName().toString().startsWith(prefix));
		}
	}

	static String legacyReceipt(Path objects) {
		return HashUtils.sha1("generation-store:" + objects.toAbsolutePath().normalize()) + ".server.json";
	}

	static List<String> receipts(Path root) throws IOException {
		try (var receipts = Files.list(root.resolve("object-owners"))) {
			return receipts.map(path -> path.getFileName().toString()).sorted().toList();
		}
	}

	static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	static JournalEntry entry(long seq, String content) {
		String sha1 = sha1(content);
		return new JournalEntry(seq, sha1, sha1("policy-" + seq), TestPacks.CREATED, "Entry " + seq, JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", null, 0, sha1, content.length())));
	}

	static GroupManifest manifestWithFiles(String id, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files, String description, String category, String deletion) {
		return manifestWithGroups(id, Map.of("main", files), description, category, deletion);
	}

	static GroupManifest manifestWithGroups(String id, Map<String, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields>> groups) {
		return manifestWithGroups(id, groups, "", "", "");
	}

	static GroupManifest manifestWithGroups(String id, Map<String, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields>> groups, String description, String category,
			String deletion) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = id;
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> declarations = new LinkedHashMap<>();
		if (!category.isEmpty()) fields.categories = Map.of(category, new ModpackJsons.CompleteModpackContentFields.CategoryFields());
		for (var entry : groups.entrySet()) {
			var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = GroupSelectionMode.OPTIONAL;
			group.category = category;
			group.description = entry.getKey().equals("main") ? description : "";
			group.files = entry.getValue();
			declarations.put(entry.getKey(), group);
		}
		fields.groups = declarations;
		return GroupManifestValidator.validate(fields);
	}

	static GroupManifest categorizedManifest(String categoryId, String categoryName) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var cat = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		cat.name = categoryName;
		fields.categories = Map.of(categoryId, cat);
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.category = categoryId;
		group.selection = GroupSelectionMode.OPTIONAL;
		group.files = Map.of();
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String size, String hash, String murmur) {
		return new ModpackJsons.CompleteModpackContentFields.GroupFileFields(size, false, hash, murmur);
	}

	static TreeMap<String, OwnershipLedger.Entry> ledgerSource() {
		TreeMap<String, OwnershipLedger.Entry> map = new TreeMap<>();
		map.put("mods/a.jar", ledgerEntry("mods/a.jar", "a"));
		map.put("mods/z.jar", ledgerEntry("mods/z.jar", "b"));
		return map;
	}

	static OwnershipLedger.Entry ledgerEntry(String path, String hash) {
		var hashes = new TreeSet<ContentRef>();
		hashes.add(new ContentRef(hash.repeat(40), 7));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), OwnershipLedger.Status.PRESENT);
	}

	static ServerConfigJsons.ServerConfigFieldsV3 config() {
		return config(GroupSelectionMode.REQUIRED);
	}

	static ServerConfigJsons.ServerConfigFieldsV3 config(GroupSelectionMode selection) {
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = selection;
		main.fromServer = Set.of();
		main.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.exclude = Set.of();
		config.modpack.editable = Set.of();
		config.modpack.groups = Map.of("main", main);
		config.validateSecrets = false;
		return config;
	}

	static GroupManifest manifestOf(Map<String, GroupSelectionMode> groups, Map<String, Map<String, String>> filesByGroup) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = entry.getValue();
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
			for (var file : filesByGroup.getOrDefault(entry.getKey(), Map.of()).entrySet()) {
				String sha1 = HashUtils.sha1(file.getValue().getBytes(StandardCharsets.UTF_8));
				files.put(file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(file.getValue().length()), false, sha1, null));
			}
			group.files = files;
			groupFields.put(entry.getKey(), group);
		}
		fields.groups = groupFields;
		return GroupManifestValidator.validate(fields);
	}

	/** Installs the process-wide config, environment, data root, and host, and restores them afterward. */

	final class Runtime implements AutoCloseable {

		final ServerConfigJsons.ServerConfigFieldsV3 serverConfig = ServerConfigStore.installed();

		final Environment environment = Environment.installed();

		final NettyServer hostServer = Hosting.serverOrNull();

		final String previousDataRoot = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);
		Runtime(ServerConfigJsons.ServerConfigFieldsV3 config) {
			ServerConfigStore.install(config);
			TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
			System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		}

		@Override
		public void close() {
			ServerConfigStore.install(serverConfig);
			TestEnvironment.restore(environment);
			Hosting.installServer(hostServer);
			if (previousDataRoot == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previousDataRoot);
		}
	}
}
