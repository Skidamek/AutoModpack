package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * A persisted transaction is the planner's own output: the fields only the planner proves cannot change what an apply
 * does, while the persisted-file gate still refuses a transaction whose paths, CAS objects or delete baselines lie.
 */
class ValidatorMutationTest {
	private static final String MOD = "mods/a.jar";
	private static final String CONFIG = "config/b.toml";

	@TempDir
	Path temporaryDirectory;

	@Test
	void aMutatedPolicyRecordCannotChangeWhatApplyWrites() throws Exception {
		Fixture fixture = fixture();
		UpdateTransaction transaction = fixture.transaction();
		UpdatePlan plan = fixture.plan();
		transaction.plan = UpdateTestFixtures.plan(plan.modpackId(), plan.packTarget(), plan.operations(), plan.files(), plan.plannedClientConfig(), plan.restartReasons(),
				List.of(), List.of(), List.of(), plan.generatedCopies(), plan.consequences());
		new UpdateJournal(fixture.storage).write(transaction);

		UpdateCommit.Outcome outcome = UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null));

		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
		assertEquals(fixture.modContent(), Files.readString(fixture.storage.activePath(MOD), StandardCharsets.UTF_8));
		assertEquals(fixture.configContent(), Files.readString(fixture.storage.activePath(CONFIG), StandardCharsets.UTF_8));
		assertEquals(fixture.configContent(), Files.readString(fixture.storage.gamePath(CONFIG), StandardCharsets.UTF_8));
		assertFalse(Files.exists(fixture.storage.transactionFile()));
	}

	@Test
	void anOperationPathThatEscapesConfinementIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan mutated = fixture.planWithOperation(PlanRows.operation(Root.PROJECTION, "../escape.jar", OperationType.INSTALL_OBJECT, fixture.modHash(), fixture.modContent().length(), null));
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
		assertFalse(Files.exists(fixture.storage.gameDirectory().getParent().resolve("escape.jar")), "nothing landed outside the game directory");
		assertTrue(Files.exists(fixture.storage.transactionFile()), "the refused journal stays for a fresh review");
	}

	@Test
	void anInstallWhoseCasObjectIsMissingIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan mutated = fixture.planWithOperation(PlanRows.operation(Root.PROJECTION, "mods/missing.jar", OperationType.INSTALL_OBJECT, "0".repeat(40), 1, null));
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		IOException refused = assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));

		assertTrue(refused.getMessage().contains("CAS object") || refused.getMessage().contains("Invalid update transaction"), refused.getMessage());
		assertFalse(Files.exists(fixture.storage.activePath("mods/missing.jar")));
	}

	@Test
	void aPhysicalDeleteWithoutItsBaselineIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan plan = fixture.plan();
		List<FileEdit> withoutConfig = new ArrayList<>(plan.files().stream().filter(row -> row.root() != Root.GAME_DIR).toList());
		withoutConfig.add(PlanRows.projected(Root.GAME_DIR, CONFIG, false, null, -1));
		withoutConfig.sort(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		UpdatePlan mutated = UpdateTestFixtures.plan(plan.modpackId(), plan.packTarget(), List.of(PlanRows.operation(Root.GAME_DIR, CONFIG, OperationType.DELETE, null, -1, null)), withoutConfig,
				plan.plannedClientConfig(), plan.restartReasons(), PlanRows.preservations(plan), PlanRows.baselineCaptures(plan), plan.conflicts(), plan.generatedCopies(), plan.consequences());
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		IOException refused = assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));

		assertTrue(refused.getMessage().contains("Delete operation has no baseline"), refused.getMessage());
		assertTrue(Files.exists(fixture.storage.transactionFile()));
	}

	private Fixture fixture() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String modContent = "mod-bytes";
		String configContent = "a = 1\n";
		String modHash = UpdateTestFixtures.store(storage, modContent.getBytes(StandardCharsets.UTF_8));
		String configHash = UpdateTestFixtures.store(storage, configContent.getBytes(StandardCharsets.UTF_8));
		SelectedModpackTarget target = target(storage, modHash, modContent.length(), configHash, configContent.length());
		List<FileEdit> operations = List.of(
				PlanRows.operation(Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, modHash, modContent.length(), null),
				PlanRows.operation(Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, configHash, configContent.length(), null),
				PlanRows.operation(Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, configHash, configContent.length(), null)).stream().sorted(FileEdit.ORDER).toList();
		List<FileEdit> finalState = List.of(PlanRows.projected(Root.PROJECTION, MOD, true, modHash, modContent.length()),
				PlanRows.projected(Root.PROJECTION, CONFIG, true, configHash, configContent.length()),
				PlanRows.projected(Root.GAME_DIR, CONFIG, true, configHash, configContent.length()))
				.stream().sorted(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath)).toList();
		UpdatePlan plan = UpdateTestFixtures.plan(target, operations, finalState);
		return new Fixture(storage, target, plan, modHash, modContent, configContent);
	}

	private static SelectedModpackTarget target(ClientStorage storage, String modHash, long modSize, String configHash, long configSize) throws IOException {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(
				MOD, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(modSize), false, modHash, "0"),
				CONFIG, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(configSize), false, configHash, "0"));
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = TestPacks.document(manifest);
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private record Fixture(ClientStorage storage, SelectedModpackTarget target, UpdatePlan plan, String modHash, String modContent, String configContent) {
		UpdateTransaction transaction() throws IOException {
			return UpdateTestFixtures.createTransaction(storage, plan, target);
		}

		UpdatePlan planWithOperation(FileEdit operation) {
			List<FileEdit> operations = List.of(operation);
			return UpdateTestFixtures.plan(plan.modpackId(), plan.packTarget(), operations, plan.files(), plan.plannedClientConfig(), plan.restartReasons(),
					PlanRows.preservations(plan), PlanRows.baselineCaptures(plan), plan.conflicts(), plan.generatedCopies(), plan.consequences());
		}
	}
}
