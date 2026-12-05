package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The diff's rows drive the same pure planner the engine uses, and the plan still commits to the same disk state. */
class PlannerCommitModelTest {
	private static final String KEEP = "config/keep.toml";
	private static final String CHANGE = "config/change.toml";
	private static final String DROP = "config/drop.toml";
	private static final String ADD = "config/add.toml";
	private static final String MOD = "mods/model.jar";
	private static final String PACK = "model01";

	@TempDir
	Path temporaryDirectory;

	@Test
	void aChangedGenerationPlansExactlyTheChangedAndRemovedPaths() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget first = target(storage, Map.of(KEEP, "keep", CHANGE, "one", DROP, "drop", MOD, "mod-one"), null);
		install(storage, first);
		SelectedModpackTarget next = target(storage, Map.of(KEEP, "keep", CHANGE, "two", ADD, "add", MOD, "mod-two"), first);

		UpdatePlan plan;
		ClientGenerationDiff.Result observed;
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			observed = read(storage, next, cache, mods);
			plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
		}

		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(operation -> operation.root() == Root.PROJECTION && operation.relativePath().equals(CHANGE)
				&& operation.operation() == OperationType.INSTALL_OBJECT && operation.expectedHash().equals(hashOf("two"))));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork)
				.anyMatch(operation -> operation.root() == Root.PROJECTION && operation.relativePath().equals(ADD) && operation.operation() == OperationType.INSTALL_OBJECT));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork).anyMatch(operation -> operation.root() == Root.PROJECTION && operation.relativePath().equals(DROP) && operation.operation() == OperationType.DELETE));
		assertTrue(plan.files().stream().filter(FileEdit::hasWork)
				.anyMatch(operation -> operation.root() == Root.PROJECTION && operation.relativePath().equals(MOD) && operation.operation() == OperationType.INSTALL_OBJECT));
		assertFalse(plan.files().stream().anyMatch(operation -> operation.relativePath().equals(KEEP) && operation.hasWork()), "an unchanged path is not planned");
		assertFalse(plan.operations().stream().anyMatch(operation -> operation.root() == Root.GAME_DIR && operation.relativePath().equals(MOD)), "a non-editable active mod is not copied to mods/");

		UpdateCommit.Outcome outcome = new UpdateCommit(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(UpdateTransaction.create(plan, next,
				observed.overlay().digest(), new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger)), next), null));
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
		assertEquals("two", Files.readString(storage.gamePath(CHANGE), StandardCharsets.UTF_8));
		assertEquals("keep", Files.readString(storage.gamePath(KEEP), StandardCharsets.UTF_8));
		assertFalse(Files.exists(storage.gamePath(DROP)));
		assertEquals("add", Files.readString(storage.gamePath(ADD), StandardCharsets.UTF_8));
		assertEquals("mod-two", Files.readString(storage.activePath(MOD), StandardCharsets.UTF_8));

		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result current = read(storage, next, cache, mods);
			UpdatePlan noop = UpdatePlanner.plan(current.plannerInput(current.plannedConfig(), ExistingMods.NONE));
			assertTrue(noop.operations().isEmpty());
		}
	}

	@Test
	void anUnchangedRejoinPlansNothing() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget target = target(storage, Map.of(KEEP, "keep", CHANGE, "one"), null);
		install(storage, target);
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			read(storage, target, cache, mods);
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = read(storage, target, cache, mods);
			UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
			assertTrue(plan.operations().isEmpty());
			assertEquals(0, FileCache.computedHashCount());
		}
	}

	private static ClientGenerationDiff.Result read(ClientStorage storage, SelectedModpackTarget target, FileCache cache, ModFileCache mods) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
				new ClientGenerationDiff.Request(target, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.PLAN), cache, mods, request -> {});
		observed = ClientGenerationDiff.reconcile(storage, observed, cache);
		return ClientGenerationDiff.afterAcquisition(storage, observed, cache, mods, request -> {});
	}

	private void install(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<UpdatePlan.FileEdit> projected = new ArrayList<>();
		for (var item : target.flatTarget().list) {
			String relative = LogicalPath.normalize(item.file);
			operations.add(PlanRows.operation(Root.PROJECTION, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.PROJECTION, relative, true, item.sha1, item.size));
			if (ModpackPathPolicy.isActiveCanonicalMod(relative)) continue;
			operations.add(PlanRows.operation(Root.GAME_DIR, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(PlanRows.projected(Root.GAME_DIR, relative, true, item.sha1, item.size));
		}
		operations.sort(FileEdit.ORDER);
		projected.sort(Comparator.comparing((UpdatePlan.FileEdit file) -> file.root().ordinal()).thenComparing(UpdatePlan.FileEdit::relativePath));
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(target, operations, projected), target));
	}

	private static SelectedModpackTarget target(ClientStorage storage, Map<String, String> files, SelectedModpackTarget parent) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			byte[] content = entry.getValue().getBytes(StandardCharsets.UTF_8);
			String hash = HashUtils.sha1(content);
			ClientObjectStore.storeObject(storage, hash, content);
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length), false, hash, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = PACK;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		PackDocument document = parent == null
				? TestPacks.document(GroupManifestValidator.validate(fields))
				: TestPacks.document(GroupManifestValidator.validate(fields), parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent == null ? null : parent.selection().intent(), SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private static String hashOf(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}
}
