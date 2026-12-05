package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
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
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** A diff is advisory: the commit still refuses when an object it named disappears before the write. */
class StaleDiffCommitTest {
	private static final String CONFIG = "config/validated.toml";
	private static final String PACK = "valid01";

	@TempDir
	Path temporaryDirectory;

	@Test
	void aCasObjectRemovedBetweenDiffAndCommitFailsValidation() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget first = target(storage, "one", null);
		install(storage, first);
		SelectedModpackTarget next = target(storage, "two", first);
		byte[] nextBytes = "two".getBytes(StandardCharsets.UTF_8);
		Path nextObject = storage.objectFile(HashUtils.sha1(nextBytes));

		UpdateTransaction transaction;
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(next, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.PLAN), cache, mods, request -> {});
			observed = ClientGenerationDiff.reconcile(storage, observed, cache);
			observed = ClientGenerationDiff.afterAcquisition(storage, observed, cache, mods, request -> {});
			UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
			assertTrue(plan.operations().stream().anyMatch(operation -> operation.expectedObjectHash() != null && operation.expectedObjectHash().equals(HashUtils.sha1(nextBytes))));
			transaction = UpdateTransaction.create(plan, next, observed.overlay().digest(),
					new PlannedAgainst(observed.expectedConfig(), observed.installed() == null ? null : observed.installed().ownershipLedger));
		}

		ImmutableFiles.deleteIfExists(nextObject);
		assertFalse(Files.exists(nextObject));
		IOException failure = assertThrows(IOException.class, () -> new UpdateCommit(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, next), null)));
		assertTrue(failure.getMessage().contains("Required CAS object is missing or corrupt"), failure.getMessage());
	}

	private void install(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		List<Operation> operations = new ArrayList<>();
		List<UpdatePlan.ProjectedFile> projected = new ArrayList<>();
		for (var item : target.flatTarget().list) {
			String relative = LogicalPath.normalize(item.file);
			operations.add(new Operation(Root.PROJECTION, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(new UpdatePlan.ProjectedFile(Root.PROJECTION, relative, true, item.sha1, item.size));
			if (ModpackPathPolicy.isActiveCanonicalMod(relative)) continue;
			operations.add(new Operation(Root.GAME_DIR, relative, OperationType.INSTALL_OBJECT, item.sha1, item.size, null));
			projected.add(new UpdatePlan.ProjectedFile(Root.GAME_DIR, relative, true, item.sha1, item.size));
		}
		operations.sort(Operation.ORDER);
		projected.sort(Comparator.comparing((UpdatePlan.ProjectedFile file) -> file.root().ordinal()).thenComparing(UpdatePlan.ProjectedFile::relativePath));
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(target, operations, projected), target));
	}

	private static SelectedModpackTarget target(ClientStorage storage, String content, SelectedModpackTarget parent) throws Exception {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = PACK;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(CONFIG, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(bytes.length), false, hash, "0"));
		group.files = files;
		fields.groups = Map.of("main", group);
		PackDocument document = parent == null
				? TestPacks.document(GroupManifestValidator.validate(fields))
				: TestPacks.document(GroupManifestValidator.validate(fields), parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent == null ? null : parent.selection().intent(), SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}
}
