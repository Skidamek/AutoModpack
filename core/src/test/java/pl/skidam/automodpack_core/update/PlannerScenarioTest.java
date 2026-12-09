package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.O;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.PACK;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.T;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.X;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.config;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.files;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.input;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.item;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.ledger;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.mod;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.overlay;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.packManifest;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.present;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.projectedFiles;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.stackedInput;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.state;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.tombstone;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.with;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.withNoItems;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.withoutOverlays;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.loader.NestedConflicts;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Multi-plan and consent scenarios the one-row table cannot express: pack switches, stacked journal work and cleanup guards. */
class PlannerScenarioTest {
	@Test
	void existingModsRejectsKeepingAndArchivingAtOnce() {
		assertThrows(IllegalArgumentException.class, () -> new ExistingMods(true, Set.of("mods/local.jar")));
		assertTrue(ExistingMods.NONE.archived().isEmpty());
		assertTrue(ExistingMods.keep().keepExisting());
	}

	@Test
	void consentForTheInstalledPacksOwnUpdateIsRejected() {
		ModpackJsons.ModpackContentFields installed = packManifest(PACK, Map.of());
		ModpackJsons.ModpackContentFields target = packManifest(PACK, Map.of());
		assertThrows(
				IllegalArgumentException.class,
				() -> new UpdatePlanner.Input(
						installed, target, files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8))),
						Set.of(), List.of(), List.of(), List.of(), List.of(), null, config(),
						ExistingMods.archive(Set.of("mods/local.jar"))));
	}

	@Test
	void switchingAtoBtoARetainsOnlyTheActivePackAndLocalMods() {
		String sharedA = "4".repeat(40), sharedB = "5".repeat(40), aOnly = "6".repeat(40), bOnly = "7".repeat(40),
				baseA = "8".repeat(40), baseB = "9".repeat(40);
		String editedA = "a".repeat(40), local = "b".repeat(40);
		ModpackJsons.ModpackContentFields a = packManifest(
				"packaa1",
				Map.of(
						"mods/shared.jar", item("mods/shared.jar", sharedA, 1, false), "mods/a.jar",
						item("mods/a.jar", aOnly, 1, false), "config/shared.json",
						item("config/shared.json", baseA, 1, true)),
				present("mods/shared.jar", sharedA, 1), present("mods/a.jar", aOnly, 1),
				present("config/shared.json", baseA, 1));
		ModpackJsons.ModpackContentFields b = packManifest(
				"packbb1",
				Map.of(
						"mods/shared.jar", item("mods/shared.jar", sharedB, 1, false), "mods/b.jar",
						item("mods/b.jar", bOnly, 1, false), "config/shared.json",
						item("config/shared.json", baseB, 1, true)),
				present("mods/shared.jar", sharedB, 1), present("mods/b.jar", bOnly, 1),
				present("config/shared.json", baseB, 1));
		Map<FileKey, FileState> initial = files(Map.of(new FileKey(Root.GAME_DIR, "mods/local.jar"), state(local, 1)));
		ClientOverlaySnapshot aOverlay = overlay(a, Map.of("config/shared.json", state(editedA, 1)));
		UpdatePlan first = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						null, a, initial, Set.of(),
						List.of(mod("mods/shared.jar", sharedA, "shared"), mod("mods/a.jar", aOnly, "a")),
						List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(), null, config()));
		Map<FileKey, FileState> afterA = projectedFiles(first);
		UpdatePlan second = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						a, b, withoutOverlays(afterA), Set.of(),
						List.of(mod("mods/shared.jar", sharedB, "shared"), mod("mods/b.jar", bOnly, "b")),
						List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(),
						new UpdatePlanner.SelectionContext("packaa1", a, aOverlay), config()));
		UpdatePlan third = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						b, a, withoutOverlays(projectedFiles(second)), Set.of(),
						List.of(mod("mods/shared.jar", sharedA, "shared"), mod("mods/a.jar", aOnly, "a")),
						List.of(mod("mods/local.jar", local, "local")), List.of(), List.of(),
						new UpdatePlanner.SelectionContext("packbb1", b), config()).withTargetOverlay(aOverlay));

		assertTrue(
				second.files()
						.stream()
						.anyMatch(
								op -> op.root() == Root.PROJECTION && op.relativePath().equals("mods/a.jar")
										&& op.operation() == OperationType.DELETE));
		assertFalse(
				second.operations()
						.stream()
						.anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/local.jar")));
		assertTrue(
				second.files()
						.stream()
						.anyMatch(
								file -> file.root() == Root.PROJECTION && file.relativePath().equals("mods/b.jar")
										&& file.after() != null));
		assertFalse(
				third.files()
						.stream()
						.anyMatch(
								file -> file.root() == Root.PROJECTION && file.relativePath().equals("mods/b.jar")
										&& file.after() != null));
		assertTrue(third.operations().stream().noneMatch(op -> op.root() == Root.OVERLAY));
		assertTrue(
				third.operations()
						.stream()
						.anyMatch(
								op -> op.root() == Root.GAME_DIR && op.relativePath().equals("config/shared.json")
										&& editedA.equals(op.expectedHash())),
				"switching back to A brings back the player's edit of A's version");
		assertTrue(
				third.files()
						.stream()
						.anyMatch(
								file -> file.root() == Root.GAME_DIR && file.relativePath().equals("mods/local.jar")
										&& file.after() != null));
	}

	@Test
	void cleanupPreservesMismatchesUnsafeTypesAndReservedPaths() {
		String localHash = "4".repeat(40);
		ModpackJsons.ModpackContentFields target = withNoItems(
				tombstone("config/changed.json", O, 8), tombstone("config/size.json", O, 8),
				tombstone("config/link.json", O, 8), tombstone("saves/world.dat", localHash, 8));
		UpdatePlan plan = UpdatePlanner.plan(
				input(
						target,
						files(
								Map.of(
										new FileKey(Root.GAME_DIR, "config/changed.json"), state(X, 8),
										new FileKey(Root.GAME_DIR, "config/size.json"), state(O, 9),
										new FileKey(Root.GAME_DIR, "config/link.json"), new FileState(O, 8, false),
										new FileKey(Root.GAME_DIR, "saves/world.dat"), state(localHash, 8)))));
		assertTrue(plan.operations().stream().noneMatch(op -> op.operation() == OperationType.DELETE));
		assertTrue(UpdatePlanner.managedCleanupKey("config/changed.json").isPresent());
		assertTrue(UpdatePlanner.managedCleanupKey("config/size.json").isPresent());
		assertTrue(UpdatePlanner.managedCleanupKey("saves/world.dat").isEmpty());
		assertEquals(Optional.of(new FileKey(Root.GAME_DIR, "mods")), UpdatePlanner.managedCleanupKey("mods"));
		assertEquals(
				Optional.of(new FileKey(Root.GAME_DIR, "mods/nested/old.jar")),
				UpdatePlanner.managedCleanupKey("mods/nested/old.jar"));
	}

	@Test
	void dependencyDrivenCopyLivesAndDiesWithTheDependentRoot() {
		ModpackJsons.ModpackContentFields targetWithDuplicate = with(
				"mods/server.jar", item("mods/server.jar", T, 9, false), present("mods/server.jar", T, 9));
		ModpackJsons.ModpackContentFields targetWithoutDuplicate = with(
				"mods/other.jar", item("mods/other.jar", X, 9, false), present("mods/other.jar", X, 9));
		Map<FileKey, FileState> files = files(
				Map.of(
						new FileKey(Root.PROJECTION, "mods/server.jar"), state(T, 9),
						new FileKey(Root.PROJECTION, "mods/other.jar"), state(X, 9),
						new FileKey(Root.GAME_DIR, "mods/local.jar"), state(O, 8)));
		UpdatePlanner.NestedCandidate candidate = new UpdatePlanner.NestedCandidate(
				new NestedCopy("mods/provider.jar", T, 9), Set.of(new NestedConflicts.Collider("mods/local.jar", O)));

		UpdatePlan dropped = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						null, targetWithDuplicate, files, Set.of(), List.of(mod("mods/server.jar", T, "r")),
						List.of(mod("mods/local.jar", O, "r")), List.of(), List.of(candidate), null, config()));
		assertTrue(dropped.conflicts().stream().anyMatch(conflict -> conflict.sourcePath().equals("mods/local.jar")));
		assertTrue(dropped.operations().stream().noneMatch(op -> op.relativePath().equals("mods/provider.jar")));
		assertTrue(dropped.generatedCopies().isEmpty());

		UpdatePlan kept = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						null, targetWithoutDuplicate, files, Set.of(), List.of(mod("mods/other.jar", X, "unrelated")),
						List.of(mod("mods/local.jar", O, "r")), List.of(), List.of(candidate), null, config()));
		FileEdit install = kept.operations()
				.stream()
				.filter(value -> value.relativePath().equals("mods/provider.jar"))
				.findFirst()
				.orElseThrow();
		assertEquals(OperationType.INSTALL_OBJECT, install.operation());
		assertEquals(T, install.expectedHash());
		assertEquals(1, kept.generatedCopies().size());
	}

	@Test
	void aSpentTombstoneNeverPlansABaselineFreeDelete() {
		String removed = "config/example-client.toml", demoted = "config/demoted.toml", kept = "config/kept.toml";
		ModpackJsons.ModpackContentFields installed = with(
				removed, item(removed, O, 4, true), demoted, item(demoted, O, 4, true), kept, item(kept, O, 4, true));
		installed.ownershipLedger = ledger();
		ModpackJsons.ModpackContentFields target = with(
				demoted, item(demoted, T, 4, false), kept, item(kept, O, 4, true));
		target.ownershipLedger = ledger();
		Map<FileKey, FileState> files = new LinkedHashMap<>();
		Map<String, FileState> removals = new LinkedHashMap<>();
		for (String path : List.of(removed, demoted, kept)) {
			files.put(new FileKey(Root.PROJECTION, path), state(O, 4));
			removals.put(path, ClientOverlaySnapshot.REMOVED);
		}
		ClientOverlaySnapshot rows = overlay(installed, removals);
		UpdatePlan plan = UpdatePlanner.plan(
				new UpdatePlanner.Input(
						installed, target, files, Set.of(), List.of(), List.of(), List.of(), List.of(),
						new UpdatePlanner.SelectionContext(installed.modpackId, installed, rows), config(),
						ExistingMods.NONE).withTargetOverlay(rows));
		assertTrue(plan.operations().stream().noneMatch(op -> op.root() == Root.OVERLAY));
		assertTrue(
				plan.operations()
						.stream()
						.noneMatch(
								op -> op.operation() == OperationType.DELETE && op.root() != Root.PROJECTION
										&& op.expectedExistingHash() == null));
		assertTrue(
				plan.operations()
						.stream()
						.anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(demoted)));
		assertTrue(
				plan.operations()
						.stream()
						.noneMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals(kept)));
	}

	@Test
	void onlyAPathAbsentBeforeThePlanLosesItsBaselineFreeDelete() {
		FileKey tombstone = new FileKey(Root.OVERLAY, "config/a.toml");
		FileKey missing = new FileKey(Root.GAME_DIR, "config/b.toml");
		FileKey unhashed = new FileKey(Root.GAME_DIR, "config/c.toml");
		UpdatePlanner.PlanningSession session = new UpdatePlanner.PlanningSession(
				Map.of(tombstone, new FileState(null, -1, false), unhashed, new FileState(null, 4, true)), Map.of());
		for (FileKey key : List.of(tombstone, missing, unhashed)) session.delete(key, null);
		assertEquals(
				List.of(PlanRows.operation(Root.GAME_DIR, "config/c.toml", OperationType.DELETE, null, -1, null)),
				session.work());
	}

	@Test
	void everyPlanOnTopOfAnOwedOneInheritsTheDeletesOnlyItsJournalStillNames() {
		String kept = "config/kept.toml", duplicate = "mods/duplicate.jar", legacyOverlay = "config/other-pack.toml";
		ModpackJsons.ModpackContentFields previous = with(kept, item(kept, T, 4, false), present(kept, T, 4));
		ModpackJsons.ModpackContentFields target = with(kept, item(kept, T, 4, false), present(kept, T, 4));
		UpdatePlanner.Owed owed = new UpdatePlanner.Owed(
				target.modpackId,
				List.of(PlanRows.operation(Root.GAME_DIR, duplicate, OperationType.DELETE, null, -1, X)));
		// An rc.7 journal could still owe an overlay row delete; rows are the player's, so no plan inherits it.
		UpdatePlanner.Owed legacy = new UpdatePlanner.Owed(
				target.modpackId,
				List.of(PlanRows.operation(Root.OVERLAY, legacyOverlay, OperationType.DELETE, null, -1, X)));
		Map<FileKey, FileState> files = new LinkedHashMap<>(
				Map.of(new FileKey(Root.PROJECTION, kept), state(T, 4), new FileKey(Root.GAME_DIR, kept), state(T, 4)));
		files.put(new FileKey(Root.GAME_DIR, duplicate), state(X, 4));
		UpdatePlan update = UpdatePlanner.plan(stackedInput(previous, target, files, owed));
		UpdatePlan removal = UpdatePlanner.planRemoval(
				new UpdatePlanner.RemovalInput(previous, Map.of(), files, Set.of(), config(), owed, Map.of(), null));
		UpdatePlan legacyOwed = UpdatePlanner.plan(stackedInput(previous, target, files, legacy));
		files.put(new FileKey(Root.GAME_DIR, duplicate), state(T, 4));
		UpdatePlan playerReplacedIt = UpdatePlanner.plan(stackedInput(previous, target, files, owed));
		for (UpdatePlan plan : List.of(update, removal)) {
			assertTrue(
					plan.operations()
							.stream()
							.anyMatch(
									op -> op.root() == Root.GAME_DIR && op.relativePath().equals(duplicate)
											&& op.operation() == OperationType.DELETE
											&& X.equals(op.expectedExistingHash())));
		}
		assertTrue(
				legacyOwed.operations().stream().noneMatch(op -> op.relativePath().equals(legacyOverlay)),
				"an owed overlay row operation is never inherited");
		assertTrue(playerReplacedIt.operations().stream().noneMatch(op -> op.relativePath().equals(duplicate)));
	}
}
