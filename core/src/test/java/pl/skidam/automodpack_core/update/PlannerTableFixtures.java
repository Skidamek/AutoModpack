package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.ModInfo;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Shared planner fixtures: manifests, ledgers, observations and the process-level harness. */
final class PlannerTableFixtures {
	static final String T = "1111111111111111111111111111111111111111";
	static final String O = "2222222222222222222222222222222222222222";
	static final String X = "3333333333333333333333333333333333333333";
	static final String PACK = "abc1234";

	private PlannerTableFixtures() {}

	static ModpackJsons.ModpackContentFields withNoItems(OwnershipLedger.Entry... entries) {
		return with(Map.of(), entries);
	}

	static ModpackJsons.ModpackContentFields with(
			String path,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			OwnershipLedger.Entry... entries) {
		return with(Map.of(path, item), entries);
	}

	static ModpackJsons.ModpackContentFields with(
			String pathA,
			ModpackJsons.ModpackContentFields.ModpackContentItem a,
			String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b,
			OwnershipLedger.Entry... entries) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		return with(items, entries);
	}

	static ModpackJsons.ModpackContentFields withNoItems(OwnershipLedger.Entry e1, OwnershipLedger.Entry e2) {
		return with(Map.of(), e1, e2);
	}

	static ModpackJsons.ModpackContentFields with(
			String path,
			ModpackJsons.ModpackContentFields.ModpackContentItem item,
			OwnershipLedger.Entry e1,
			OwnershipLedger.Entry e2) {
		return with(Map.of(path, item), e1, e2);
	}

	static ModpackJsons.ModpackContentFields with(
			String pathA,
			ModpackJsons.ModpackContentFields.ModpackContentItem a,
			String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b,
			String pathC,
			ModpackJsons.ModpackContentFields.ModpackContentItem c,
			OwnershipLedger.Entry... entries) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		items.put(pathC, c);
		return with(items, entries);
	}

	static ModpackJsons.ModpackContentFields with(
			String pathA,
			ModpackJsons.ModpackContentFields.ModpackContentItem a,
			OwnershipLedger.Entry entryA,
			String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b,
			OwnershipLedger.Entry entryB) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		return with(items, entryA, entryB);
	}

	static ModpackJsons.ModpackContentFields with(
			String pathA,
			ModpackJsons.ModpackContentFields.ModpackContentItem a,
			OwnershipLedger.Entry entryA,
			String pathB,
			ModpackJsons.ModpackContentFields.ModpackContentItem b,
			OwnershipLedger.Entry entryB,
			String pathC,
			ModpackJsons.ModpackContentFields.ModpackContentItem c,
			OwnershipLedger.Entry entryC) {
		Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items = new LinkedHashMap<>();
		items.put(pathA, a);
		items.put(pathB, b);
		items.put(pathC, c);
		return with(items, entryA, entryB, entryC);
	}

	static ModpackJsons.ModpackContentFields with(
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items,
			OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields manifest = new ModpackJsons.ModpackContentFields(
				new LinkedHashSet<>(items.values()));
		manifest.modpackId = PACK;
		manifest.contentToken = "1".repeat(40);
		manifest.policySha1 = "2".repeat(40);
		manifest.ownershipLedger = ledger(entries);
		return manifest;
	}

	static ModpackJsons.ModpackContentFields pack(String modpackId, OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields pack = withNoItems();
		pack.modpackId = modpackId;
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		pack.ownershipLedger = new OwnershipLedger(modpackId, values).toFields();
		return pack;
	}

	static ModpackJsons.ModpackContentFields packManifest(
			String modpackId,
			Map<String, ModpackJsons.ModpackContentFields.ModpackContentItem> items,
			OwnershipLedger.Entry... entries) {
		ModpackJsons.ModpackContentFields manifest = new ModpackJsons.ModpackContentFields(
				new LinkedHashSet<>(items.values()));
		manifest.modpackId = modpackId;
		manifest.contentToken = "1".repeat(40);
		manifest.policySha1 = "2".repeat(40);
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		manifest.ownershipLedger = new OwnershipLedger(modpackId, values).toFields();
		return manifest;
	}

	static ModpackJsons.ModpackContentFields.ModpackContentItem item(
			String path,
			String hash,
			long size,
			boolean editable) {
		return new ModpackJsons.ModpackContentFields.ModpackContentItem(path, size, editable, hash, "0");
	}

	static ModInfo mod(String path, String hash, String id) {
		return new ModInfo(path, hash, 1, "1.0.0", Set.of(id), Set.of());
	}

	static ModInfo mod(String path, String hash, String id, String... dependencies) {
		return new ModInfo(path, hash, 1, "1.0.0", Set.of(id), Set.of(dependencies));
	}

	static ModInfo modVersion(String path, String hash, String id, String version) {
		return new ModInfo(path, hash, 1, version, Set.of(id), Set.of());
	}

	static FileState state(String hash, long size) {
		return new FileState(hash, size, true);
	}

	/**
	 * The player's answers keyed by the version {@code against} ships at each path, as reconcile records them; a path it
	 * does not ship gets a legacy row. An absent state is a removal.
	 */
	static ClientOverlaySnapshot overlay(ModpackJsons.ModpackContentFields against, Map<String, FileState> answers) {
		List<ClientOverlaySnapshot.Row> rows = new ArrayList<>();
		for (var answer : answers.entrySet()) {
			var item = against == null || against.list == null ? null
					: against.list.stream()
							.filter(candidate -> LogicalPath.normalize(candidate.file).equals(answer.getKey()))
							.findFirst()
							.orElse(null);
			rows.add(
					item == null ? new ClientOverlaySnapshot.Row(answer.getKey(), "", -1, answer.getValue())
							: new ClientOverlaySnapshot.Row(answer.getKey(), item.sha1, item.size, answer.getValue()));
		}
		return ClientOverlaySnapshot.of(rows);
	}

	static Map<FileKey, FileState> files(Map<FileKey, FileState> values) {
		return new LinkedHashMap<>(values);
	}

	static ClientConfigJsons.ClientConfigFieldsV3 config() {
		return new ClientConfigJsons.ClientConfigFieldsV3();
	}

	static UpdatePlanner.Input input(ModpackJsons.ModpackContentFields target, Map<FileKey, FileState> files) {
		return input(null, target, files);
	}

	static UpdatePlanner.Input input(
			ModpackJsons.ModpackContentFields installed,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files) {
		return new UpdatePlanner.Input(
				installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config());
	}

	static UpdatePlan planWithGeneratedCopies(
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			List<NestedCopy> previous,
			List<NestedCopy> generated) {
		return UpdatePlanner.plan(
				new UpdatePlanner.Input(
						null, target, files, Set.of(), List.of(), List.of(), previous,
						generated.stream().map(UpdatePlanner.NestedCandidate::previous).toList(), null, config()));
	}

	static UpdatePlanner.Input stackedInput(
			ModpackJsons.ModpackContentFields previous,
			ModpackJsons.ModpackContentFields target,
			Map<FileKey, FileState> files,
			UpdatePlanner.Owed owed) {
		return new UpdatePlanner.Input(
				previous, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(),
				new UpdatePlanner.SelectionContext(target.modpackId, previous), config(), ExistingMods.NONE, owed);
	}

	static UpdatePlan caseFoldPlan(String targetHash, boolean oneFile) {
		return caseFoldPlan("config/Foo.toml", "config/foo.toml", targetHash, oneFile);
	}

	static UpdatePlan caseFoldPlan(String before, String after, String targetHash, boolean oneFile) {
		ModpackJsons.ModpackContentFields installed = with(before, item(before, O, 9, false), present(before, O, 9));
		ModpackJsons.ModpackContentFields target = with(
				after, item(after, targetHash, 9, false), tombstone(before, O, 9), present(after, targetHash, 9));
		Map<FileKey, FileState> files = new TreeMap<>(FileKey.ORDER);
		files.put(new FileKey(Root.PROJECTION, before), state(O, 9));
		files.put(new FileKey(Root.GAME_DIR, before), state(O, 9));
		if (oneFile) files.put(new FileKey(Root.GAME_DIR, after), state(O, 9));
		Map<FileKey, FileKey> sameFiles = oneFile
				? Map.of(new FileKey(Root.GAME_DIR, after), new FileKey(Root.GAME_DIR, before))
				: Map.of();
		return UpdatePlanner.plan(
				new UpdatePlanner.Input(
						installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(),
						ExistingMods.NONE, UpdatePlanner.Owed.NOTHING, sameFiles));
	}

	static List<FileEdit> gameOps(UpdatePlan plan) {
		return plan.operations().stream().filter(operation -> operation.root() == Root.GAME_DIR).toList();
	}

	static List<FileEdit> rows(UpdatePlan plan, Root root) {
		return plan.files().stream().filter(file -> file.root() == root).toList();
	}

	static Optional<FileEdit> op(UpdatePlan plan, String path) {
		return plan.operations()
				.stream()
				.filter(operation -> operation.root() == Root.GAME_DIR && operation.relativePath().equals(path))
				.findFirst();
	}

	static void assertDelete(UpdatePlan plan, String path) {
		assertEquals(
				OperationType.DELETE,
				op(plan, path).orElseThrow(() -> new AssertionError("no operation for " + path)).operation());
	}

	static GenerationJsons.OwnershipLedgerFields ledger(OwnershipLedger.Entry... entries) {
		Map<String, OwnershipLedger.Entry> values = new TreeMap<>();
		for (OwnershipLedger.Entry entry : entries) values.put(entry.logicalPath(), entry);
		return new OwnershipLedger(PACK, values).toFields();
	}

	static OwnershipLedger.Entry present(String path, String hash, long size) {
		return entry(path, hash, size, OwnershipLedger.Status.PRESENT);
	}

	static OwnershipLedger.Entry tombstone(String path, String hash, long size, String... historical) {
		NavigableSet<ContentRef> hashes = new TreeSet<>();
		for (String value : historical) hashes.add(new ContentRef(value, size));
		hashes.add(new ContentRef(hash, size));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), OwnershipLedger.Status.TOMBSTONE);
	}

	static OwnershipLedger.Entry entry(String path, String hash, long size, OwnershipLedger.Status status) {
		NavigableSet<ContentRef> hashes = new TreeSet<>();
		hashes.add(new ContentRef(hash, size));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), status);
	}

	static ChangeSet.Change change(UpdatePreview preview, String path) {
		return preview.changeSet()
				.changes()
				.stream()
				.filter(change -> change.logicalPath().equals(path))
				.findFirst()
				.orElseThrow();
	}

	static Map<FileKey, FileState> projectedFiles(UpdatePlan plan) {
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		for (FileEdit file : plan.files()) {
			if (file.after() != null) {
				files.put(
						new FileKey(file.root(), file.relativePath()),
						new FileState(file.expectedHash(), file.expectedSize(), true));
			}
		}
		return files;
	}

	static Map<FileKey, FileState> withoutOverlays(Map<FileKey, FileState> files) {
		Map<FileKey, FileState> filtered = new LinkedHashMap<>();
		files.forEach((key, value) -> { if (key.root() != Root.OVERLAY) filtered.put(key, value); });
		return filtered;
	}

	static SelectedModpackTarget target(ClientStorage storage, Map<String, String> files, SelectedModpackTarget parent)
			throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			String hash = HashUtils.sha1(content);
			ClientObjectStore.storeObject(storage, hash, content);
			groupFiles.put(
					entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(content.length), false, hash, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "model01";
		fields.modpackName = "model01";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		PackDocument document = parent == null ? TestPacks.document(GroupManifestValidator.validate(fields))
				: TestPacks.document(
						GroupManifestValidator.validate(fields), parent.document().ownershipLedger(),
						TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(
				document, parent == null ? null : parent.selection().intent(),
				SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	static void install(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> projected = new ArrayList<>();
		for (var item : target.flatTarget().list) {
			String relative = LogicalPath.normalize(item.file);
			operations.add(
					PlanRows.operation(
							Root.PROJECTION, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.PROJECTION, relative, true, item.sha1, item.size));
			if (ModpackPathPolicy.isActiveCanonicalMod(relative)) continue;
			operations.add(
					PlanRows.operation(
							Root.GAME_DIR, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.GAME_DIR, relative, true, item.sha1, item.size));
		}
		operations.sort(FileEdit.ORDER);
		projected.sort(
				Comparator.comparing((FileEdit file) -> file.root().ordinal()).thenComparing(FileEdit::relativePath));
		assertTrue(
				UpdateTestFixtures.commit(
						storage, UpdateTestFixtures.plan(target, operations, projected),
						target) instanceof UpdateCommit.Applied);
	}

	static ClientGenerationDiff.Result read(
			ClientStorage storage,
			SelectedModpackTarget target,
			FileCache cache,
			ModFileCache mods) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.plan(storage, target, new ClientConfigJsons.ClientConfigFieldsV3());
		observed = ClientGenerationDiff.reconcile(storage, observed);
		return ClientGenerationDiff.afterAcquisition(storage, observed, request -> {});
	}

	static String hashOf(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}
}
