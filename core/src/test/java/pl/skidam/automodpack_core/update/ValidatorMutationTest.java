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
import pl.skidam.automodpack_core.update.UpdatePlan.Operation;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.ProjectedFile;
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
		transaction.plan = new UpdatePlan(plan.modpackId(), plan.packTarget(), plan.operations(), plan.projectedFinalState(), plan.plannedClientConfig(), plan.restartReasons(),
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
	void aFinalStateMissingAnOperationTargetIsRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan plan = fixture.plan();
		List<ProjectedFile> gameDirOnly = plan.projectedFinalState().stream().filter(row -> row.root() != Root.GAME_DIR).toList();
		UpdatePlan mutated = new UpdatePlan(plan.modpackId(), plan.packTarget(), plan.operations(), gameDirOnly, plan.plannedClientConfig(), plan.restartReasons(),
				plan.preservations(), plan.baselineCaptures(), plan.conflicts(), plan.generatedCopies(), plan.consequences());
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		IOException refused = assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));

		assertTrue(refused.getMessage().contains("missing from projected final state"), refused.getMessage());
		assertFalse(Files.exists(fixture.storage.gamePath(CONFIG)), "nothing landed");
	}

	@Test
	void anOperationPathThatEscapesConfinementIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan mutated = fixture.planWithOperation(new Operation(Root.PROJECTION, "../escape.jar", OperationType.INSTALL_OBJECT, fixture.modHash(), fixture.modContent().length(), null));
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
		assertFalse(Files.exists(fixture.storage.gameDirectory().getParent().resolve("escape.jar")), "nothing landed outside the game directory");
		assertTrue(Files.exists(fixture.storage.transactionFile()), "the refused journal stays for a fresh review");
	}

	@Test
	void anInstallWhoseCasObjectIsMissingIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan mutated = fixture.planWithOperation(new Operation(Root.PROJECTION, "mods/missing.jar", OperationType.INSTALL_OBJECT, "0".repeat(40), 1, null));
		new UpdateJournal(fixture.storage).write(UpdateTestFixtures.createTransaction(fixture.storage, mutated, fixture.target));

		IOException refused = assertThrows(IOException.class, () -> UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));

		assertTrue(refused.getMessage().contains("CAS object") || refused.getMessage().contains("Invalid update transaction"), refused.getMessage());
		assertFalse(Files.exists(fixture.storage.activePath("mods/missing.jar")));
	}

	@Test
	void aPhysicalDeleteWithoutItsBaselineIsStillRefused() throws Exception {
		Fixture fixture = fixture();
		UpdatePlan plan = fixture.plan();
		List<ProjectedFile> withoutConfig = new ArrayList<>(plan.projectedFinalState().stream().filter(row -> row.root() != Root.GAME_DIR).toList());
		withoutConfig.add(new ProjectedFile(Root.GAME_DIR, CONFIG, false, null, -1));
		withoutConfig.sort(Comparator.comparing((ProjectedFile row) -> row.root().ordinal()).thenComparing(ProjectedFile::relativePath));
		UpdatePlan mutated = new UpdatePlan(plan.modpackId(), plan.packTarget(), List.of(new Operation(Root.GAME_DIR, CONFIG, OperationType.DELETE, null, -1, null)), withoutConfig,
				plan.plannedClientConfig(), plan.restartReasons(), plan.preservations(), plan.baselineCaptures(), plan.conflicts(), plan.generatedCopies(), plan.consequences());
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
		List<Operation> operations = List.of(
				new Operation(Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, modHash, modContent.length(), null),
				new Operation(Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, configHash, configContent.length(), null),
				new Operation(Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, configHash, configContent.length(), null)).stream().sorted(Operation.ORDER).toList();
		List<ProjectedFile> finalState = List.of(new ProjectedFile(Root.PROJECTION, MOD, true, modHash, modContent.length()),
				new ProjectedFile(Root.PROJECTION, CONFIG, true, configHash, configContent.length()),
				new ProjectedFile(Root.GAME_DIR, CONFIG, true, configHash, configContent.length()))
				.stream().sorted(Comparator.comparing((ProjectedFile row) -> row.root().ordinal()).thenComparing(ProjectedFile::relativePath)).toList();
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

		UpdatePlan planWithOperation(Operation operation) {
			List<Operation> operations = List.of(operation);
			return new UpdatePlan(plan.modpackId(), plan.packTarget(), operations, plan.projectedFinalState(), plan.plannedClientConfig(), plan.restartReasons(),
					plan.preservations(), plan.baselineCaptures(), plan.conflicts(), plan.generatedCopies(), plan.consequences());
		}
	}
}
