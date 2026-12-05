package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.modpack.generation.PackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

class UpdatePlanOutcomeTest {
	private static final String OBJECT_HASH = "1111111111111111111111111111111111111111";
	private static final String OTHER_HASH = "2222222222222222222222222222222222222222";

	@Test
	void equivalentPlansHaveAStableOrderIndependentOutcome() {
		UpdatePlan first = plan(List.of(operation("mods/a.jar", OBJECT_HASH), operation("config/a.json", OTHER_HASH)));
		UpdatePlan reordered = plan(List.of(operation("config/a.json", OTHER_HASH), operation("mods/a.jar", OBJECT_HASH)));

		assertTrue(first.sameOutcome(reordered));
	}

	@Test
	void anAppliedPrefixOfTheSameOutcomeStaysCompatible() {
		UpdatePlan reviewed = plan(
				List.of(operation("mods/a.jar", OBJECT_HASH), operation("config/a.json", OTHER_HASH)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, OBJECT_HASH, 1), PlanRows.projected(Root.PROJECTION, "config/a.json", true, OTHER_HASH, 1)),
				ChangeSet.of(List.of(new ChangeSet.Change("mods/a.jar", ChangeSet.Kind.ADDED,
						List.of(new ChangeSet.Occurrence("PROJECTION", "mods/a.jar", 1, null, null, OBJECT_HASH, "mod", List.of(), List.of()))))));
		// The first apply already ran the config operation, so the rebuilt plan carries less work for the same outcome.
		UpdatePlan replanned = plan(
				List.of(operation("mods/a.jar", OBJECT_HASH)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, OBJECT_HASH, 1), PlanRows.projected(Root.PROJECTION, "config/a.json", true, OTHER_HASH, 1)),
				ChangeSet.empty());

		assertTrue(reviewed.sameOutcome(replanned));
	}

	@Test
	void alreadyAppliedDeletesAreNotAChangedOutcome() {
		UpdatePlan reviewed = plan(List.of(operation("mods/keep.jar", OBJECT_HASH)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, OBJECT_HASH, 1), PlanRows.projected(Root.PROJECTION, "mods/gone.jar", false, null, -1)));
		UpdatePlan rebuilt = plan(List.of(), List.of(PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, OBJECT_HASH, 1)));

		assertTrue(reviewed.sameOutcome(rebuilt));
	}

	@Test
	void generatedCopiesArePartOfTheApprovedOutcome() {
		NestedCopy first = new NestedCopy("mods/b.jar", OTHER_HASH, 2);
		NestedCopy second = new NestedCopy("mods/a.jar", OBJECT_HASH, 1);
		UpdatePlan approved = plan(List.of(), List.of(), new ClientConfigJsons.ClientConfigFieldsV3(), ChangeSet.empty(), List.of(first, second));
		UpdatePlan reordered = plan(List.of(), List.of(), new ClientConfigJsons.ClientConfigFieldsV3(), ChangeSet.empty(),
				List.of(new NestedCopy("mods/a.jar", OBJECT_HASH, 1), first));
		assertTrue(approved.sameOutcome(reordered));

		UpdatePlan drifted = plan(List.of(), List.of(), new ClientConfigJsons.ClientConfigFieldsV3(), ChangeSet.empty(),
				List.of(new NestedCopy("mods/c.jar", OBJECT_HASH, 1)));
		assertFalse(approved.sameOutcome(drifted));
	}

	@Test
	void aDriftedProjectedFinalStateIsNotTheSameOutcome() {
		UpdatePlan reviewed = plan(List.of(operation("mods/a.jar", OBJECT_HASH)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, OBJECT_HASH, 1)));
		UpdatePlan drifted = plan(List.of(operation("mods/a.jar", OTHER_HASH)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/a.jar", true, OTHER_HASH, 1)));

		assertFalse(reviewed.sameOutcome(drifted));
	}

	@Test
	void aDriftedPlannedClientConfigIsNotTheSameOutcome() {
		ClientConfigJsons.ClientConfigFieldsV3 config = new ClientConfigJsons.ClientConfigFieldsV3();
		config.playMusic = false;

		UpdatePlan reviewed = plan(List.of(operation("mods/a.jar", OBJECT_HASH)), List.of(), new ClientConfigJsons.ClientConfigFieldsV3());
		UpdatePlan drifted = plan(List.of(operation("mods/a.jar", OBJECT_HASH)), List.of(), config);

		assertFalse(reviewed.sameOutcome(drifted));
	}

	private static UpdatePlan plan(List<FileEdit> operations) {
		return plan(operations, List.of(), new ClientConfigJsons.ClientConfigFieldsV3());
	}

	private static UpdatePlan plan(List<FileEdit> operations, List<FileEdit> projected) {
		return plan(operations, projected, new ClientConfigJsons.ClientConfigFieldsV3());
	}

	private static UpdatePlan plan(List<FileEdit> operations, List<FileEdit> projected, ChangeSet consequences) {
		return plan(operations, projected, new ClientConfigJsons.ClientConfigFieldsV3(), consequences);
	}

	private static UpdatePlan plan(List<FileEdit> operations, List<FileEdit> projected, ClientConfigJsons.ClientConfigFieldsV3 config) {
		return plan(operations, projected, config, ChangeSet.empty());
	}

	private static UpdatePlan plan(List<FileEdit> operations, List<FileEdit> projected, ClientConfigJsons.ClientConfigFieldsV3 config, ChangeSet consequences) {
		return plan(operations, projected, config, consequences, List.of());
	}

	private static UpdatePlan plan(List<FileEdit> operations, List<FileEdit> projected, ClientConfigJsons.ClientConfigFieldsV3 config, ChangeSet consequences,
			List<NestedCopy> generatedCopies) {
		return UpdateTestFixtures.plan("packaa1", new PackTarget("packaa1", "a".repeat(40), "b".repeat(40), "c".repeat(40)), operations, projected,
				config, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(), List.of(), List.of(), generatedCopies, consequences);
	}

	private static FileEdit operation(String path, String objectHash) {
		return PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, objectHash, 1, null);
	}
}
