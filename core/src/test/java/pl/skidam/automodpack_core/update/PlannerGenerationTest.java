package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.hashOf;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.install;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.read;
import static pl.skidam.automodpack_core.update.PlannerTableFixtures.target;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Process-level planning over a real committed generation: one changed generation and an unchanged rejoin. */
class PlannerGenerationTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aChangedGenerationPlansExactlyTheChangedAndRemovedPaths() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget first = target(
				storage,
				Map.of(
						"config/keep.toml", "keep", "config/change.toml", "one", "config/drop.toml", "drop",
						"mods/model.jar", "mod-one"),
				null);
		install(storage, first);
		SelectedModpackTarget next = target(
				storage,
				Map.of(
						"config/keep.toml", "keep", "config/change.toml", "two", "config/add.toml", "add",
						"mods/model.jar", "mod-two"),
				first);

		UpdatePlan plan;
		ClientGenerationDiff.Result observed;
		try (FileCache cache = new FileCache(storage.fileCacheFile());
				ModFileCache mods = new ModFileCache(storage.modCacheFile())) {
			observed = read(storage, next, cache, mods);
			plan = UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE));
		}
		assertTrue(
				plan.files()
						.stream()
						.filter(FileEdit::hasWork)
						.anyMatch(
								op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/change.toml")
										&& op.operation() == OperationType.INSTALL_OBJECT
										&& op.expectedHash().equals(hashOf("two"))));
		assertTrue(
				plan.files()
						.stream()
						.filter(FileEdit::hasWork)
						.anyMatch(
								op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/add.toml")
										&& op.operation() == OperationType.INSTALL_OBJECT));
		assertTrue(
				plan.files()
						.stream()
						.filter(FileEdit::hasWork)
						.anyMatch(
								op -> op.root() == Root.PROJECTION && op.relativePath().equals("config/drop.toml")
										&& op.operation() == OperationType.DELETE));
		assertTrue(
				plan.files()
						.stream()
						.filter(FileEdit::hasWork)
						.anyMatch(
								op -> op.root() == Root.PROJECTION && op.relativePath().equals("mods/model.jar")
										&& op.operation() == OperationType.INSTALL_OBJECT));
		assertFalse(plan.files().stream().anyMatch(op -> op.relativePath().equals("config/keep.toml") && op.hasWork()));
		assertFalse(
				plan.operations()
						.stream()
						.anyMatch(op -> op.root() == Root.GAME_DIR && op.relativePath().equals("mods/model.jar")));

		UpdateCommit.Outcome outcome = new UpdateCommit(storage)
				.run(
						new UpdateCommit.Fresh(
								() -> new UpdateCommit.Built(
										UpdateTransaction
												.create(
														plan, next, observed.overlay().digest(),
														new PlannedAgainst(
																observed.expectedConfig(),
																observed.installed() == null ? null
																		: observed.installed().ownershipLedger)),
										next),
								null));
		assertEquals(UpdateCommit.Applied.class, outcome.getClass(), String.valueOf(outcome));
		assertEquals("two", Files.readString(storage.gamePath("config/change.toml"), StandardCharsets.UTF_8));
		assertEquals("keep", Files.readString(storage.gamePath("config/keep.toml"), StandardCharsets.UTF_8));
		assertFalse(Files.exists(storage.gamePath("config/drop.toml")));
		assertEquals("add", Files.readString(storage.gamePath("config/add.toml"), StandardCharsets.UTF_8));
		assertEquals("mod-two", Files.readString(storage.activePath("mods/model.jar"), StandardCharsets.UTF_8));

		try (FileCache cache = new FileCache(storage.fileCacheFile());
				ModFileCache mods = new ModFileCache(storage.modCacheFile())) {
			ClientGenerationDiff.Result current = read(storage, next, cache, mods);
			assertTrue(
					UpdatePlanner.plan(current.plannerInput(current.plannedConfig(), ExistingMods.NONE))
							.operations()
							.isEmpty());
		}
	}

	@Test
	void anUnchangedRejoinPlansNothing() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget target = target(
				storage, Map.of("config/keep.toml", "keep", "config/change.toml", "one"), null);
		install(storage, target);
		try (FileCache cache = new FileCache(storage.fileCacheFile());
				ModFileCache mods = new ModFileCache(storage.modCacheFile())) {
			read(storage, target, cache, mods);
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = read(storage, target, cache, mods);
			assertTrue(
					UpdatePlanner.plan(observed.plannerInput(observed.plannedConfig(), ExistingMods.NONE))
							.operations()
							.isEmpty());
			assertEquals(0, FileCache.computedHashCount());
		}
	}
}
