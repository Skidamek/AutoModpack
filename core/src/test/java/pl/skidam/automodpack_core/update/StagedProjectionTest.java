package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.cache.FileCache;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;

/**
 * The staged swap: a complete tree is built beside the live one, two sibling renames adopt it, and every crash point
 * recovers to one complete tree that is either the old one or the new one, never a mixture.
 */
class StagedProjectionTest {
	@TempDir
	Path temporaryDirectory;

	private static final class Crash extends Error {}

	private static final Map<String, String> OLD = Map.of(
			"mods/alpha.jar", "alpha",
			"config/alpha.toml", "a = 1",
			"resourcepacks/pack/assets/x.json", "{}");

	private static final Map<String, String> NEW = Map.of(
			"mods/beta.jar", "beta",
			"config/alpha.toml", "a = 2",
			"resourcepacks/pack", "now a zip");

	private ClientStorage storage(String name) throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory.resolve(name));
	}

	// ---- staging and the two-rename swap ----

	@Test
	void stagingIsIdempotentAndLeavesNoPendingSwap() throws Exception {
		ClientStorage storage = storage("idempotent");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));
			assertTrue(stage(storage, cache, NEW).flipped());
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertTrue(stage(storage, cache, NEW).flipped());
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
		}
	}

	@Test
	void stagingIsIdempotentFromEveryWriteAndFromTheCompleteStage() throws Exception {
		int rows;
		ClientStorage first = storage("count");
		try (FileCache cache = new FileCache(first.fileCacheFile())) {
			rows = ProjectionTestFixtures.rows(first, NEW).size();
		}
		for (int crashAt = 0; crashAt <= rows; crashAt++) {
			int at = crashAt;
			ClientStorage storage = storage("crash-" + crashAt);
			Path game = storage.gameDirectory();
			try (FileCache cache = new FileCache(storage.fileCacheFile())) {
				assertTrue(stage(storage, cache, OLD).flipped());
				AtomicInteger seen = new AtomicInteger();
				boolean crashed = false;
				try {
					new StagedProjection(storage, cache, null).stage(ProjectionTestFixtures.rows(storage, NEW), new StagedProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							if (seen.getAndIncrement() == at) throw new Crash();
						}

						@Override
						public void staged(Path nextDirectory) {
							if (at == rows) throw new Crash();
						}
					});
				} catch (Crash expected) {
					crashed = true;
				}
				assertTrue(crashed || crashAt == rows, "the crash probe must stop staging at " + crashAt);
				assertEquals(OLD, ProjectionTestFixtures.tree(storage), "active stays complete before recovery at " + crashAt);
				StagedProjection.recover(game);
				assertEquals(crashAt == rows ? NEW : OLD, ProjectionTestFixtures.tree(storage), "recovery at crash " + crashAt);
				assertTrue(stage(storage, cache, NEW).flipped());
				assertEquals(NEW, ProjectionTestFixtures.tree(storage));
				assertFalse(StagedProjection.hasPending(game));
			}
		}
	}

	@Test
	void everyIntermediateSwapStateRecoversToOneCompleteTree() throws Exception {
		ClientStorage storage = storage("states");
		Path game = storage.gameDirectory();
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			// active missing, active.next complete: finish the swap and drop the old tree.
			assertTrue(stage(storage, cache, OLD).flipped());
			assertFalse(stageWithoutFlip(storage, cache, NEW));
			Files.move(storage.activeDirectory(), storage.activePrevDirectory());
			assertTrue(StagedProjection.recover(game));
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(Files.exists(storage.activePrevDirectory()));

			// active present, active.prev present: the second rename landed, so the previous tree goes.
			assertTrue(stage(storage, cache, OLD).flipped());
			Files.createDirectories(storage.activePrevDirectory());
			Files.writeString(storage.activePrevDirectory().resolve("stale.jar"), "stale", StandardCharsets.UTF_8);
			assertTrue(StagedProjection.recover(game));
			assertFalse(Files.exists(storage.activePrevDirectory()));
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));

			// active.next incomplete: discard it and keep the live tree.
			assertTrue(stage(storage, cache, OLD).flipped());
			Files.createDirectories(storage.activeNextDirectory().resolve("mods"));
			Files.writeString(storage.activeNextDirectory().resolve("mods/partial.jar"), "partial", StandardCharsets.UTF_8);
			assertFalse(StagedProjection.recover(game));
			assertFalse(Files.exists(storage.activeNextDirectory()));
			assertFalse(Files.exists(storage.activeNextMarkerFile()));
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));

			// active missing with only its predecessor: the only complete tree goes back.
			Files.move(storage.activeDirectory(), storage.activePrevDirectory());
			assertTrue(StagedProjection.recover(game));
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));
			assertFalse(Files.exists(storage.activePrevDirectory()));
		}
	}

	@Test
	void aFilesystemWithoutAtomicRenameFallsBackToAPlainSiblingMove() throws Exception {
		ClientStorage storage = storage("atomic");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			StagedProjection.Mover rejectsAtomic = (source, destination) -> {
				throw new AtomicMoveNotSupportedException(source.toString(), destination.toString(), "test filesystem");
			};
			StagedProjection.StageResult result = new StagedProjection(storage, cache, null).stage(ProjectionTestFixtures.rows(storage, NEW),
					StagedProjection.Hooks.NONE, rejectsAtomic);
			assertTrue(result.flipped());
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
		}
	}

	@Test
	void aLockedLiveTreeLeavesTheCompleteStageForTheNextBoot() throws Exception {
		ClientStorage storage = storage("locked");
		Path game = storage.gameDirectory();
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			StagedProjection.StageResult result = new StagedProjection(storage, cache, null).stage(ProjectionTestFixtures.rows(storage, NEW), new StagedProjection.Hooks() {
				@Override
				public void beforeFlip(Path activeDirectory) throws FileSystemException {
					throw new FileSystemException(activeDirectory.toString(), null, "The process cannot access the file because it is being used by another process");
				}
			});
			assertFalse(result.flipped());
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));
			assertTrue(StagedProjection.hasPending(game));
			assertNotNull(StagedProjection.readManifest(storage.activeNextMarkerFile()));
			assertEquals(NEW, ProjectionTestFixtures.files(storage.activeNextDirectory()));

			assertTrue(StagedProjection.recover(game));
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(StagedProjection.hasPending(game));
		}
	}

	@Test
	void noOpAttachAndDetachDoNotStageOrFlipDirectories() throws Exception {
		ClientStorage storage = storage("detached");
		byte[] bytes = "pack bytes".getBytes(StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			String hash = UpdateTestFixtures.store(storage, bytes);
			SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/pack.jar", "mod", false, hash, bytes.length);
			storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
			assertTrue(stage(storage, cache, Map.of("mods/pack.jar", "pack bytes")).flipped());
			List<String> directories = ProjectionTestFixtures.names(storage.clientDirectory());
			Map<String, String> tree = ProjectionTestFixtures.tree(storage);
			String modpackId = target.manifest().modpackId();

			new ClientGenerationStore(storage).declareDetached(modpackId);
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
			assertEquals(directories, ProjectionTestFixtures.names(storage.clientDirectory()));
			assertEquals(tree, ProjectionTestFixtures.tree(storage));

			storage.setDetached(modpackId, false);
			new ClientGenerationStore(storage).reconcileProjectionOwnership();
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
			assertEquals(directories, ProjectionTestFixtures.names(storage.clientDirectory()));
			assertEquals(tree, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void collectionPinsTheCompleteStageUntilItIsFlipped() throws Exception {
		ClientStorage storage = storage("pinned");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			List<StagedProjection.Row> staged = ProjectionTestFixtures.rows(storage, NEW);
			assertFalse(new StagedProjection(storage, cache, null).stage(staged, new StagedProjection.Hooks() {
				@Override
				public void beforeFlip(Path activeDirectory) throws FileSystemException {
					throw new FileSystemException(activeDirectory.toString(), null, "The process cannot access the file because it is being used by another process");
				}
			}).flipped());
			ClientObjectStore.pruneUnreachableObjects(storage);
			for (StagedProjection.Row row : staged)
				assertTrue(FileIntegrity.matchesNamed(storage.objectFile(row.sha1()), row.size(), row.sha1(), cache), row.path());
			assertEquals(NEW, ProjectionTestFixtures.files(storage.activeNextDirectory()));
		}
	}

	@Test
	void retiringAnUnstartedJournalPreservesACompleteDeferredStageAndExposesItToReaders() throws Exception {
		ClientStorage storage = storage("retire-preserves");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			assertFalse(stageWithoutFlip(storage, cache, NEW));
			Map<String, UpdatePlan.FileState> staged = PendingUpdateView.observe(storage).stagedProjectionFiles();
			assertEquals(NEW.keySet(), staged.keySet());
			byte[] bytes = "planned".getBytes(StandardCharsets.UTF_8);
			SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/planned.jar", "mod", false, UpdateTestFixtures.store(storage, bytes), bytes.length);
			ClientConfigJsons.ClientConfigFieldsV3 config = new ClientConfigJsons.ClientConfigFieldsV3();
			UpdatePlan plan = new UpdatePlan(target.manifest().modpackId(), target.packTarget(), List.of(), config, Set.of(), List.of(), ChangeSet.empty());
			new UpdateJournal(storage).write(UpdateTransaction.create(plan, target, storage.overlayDigest(target.manifest().modpackId()),
					new PlannedAgainst(config, target.document().ownershipLedger().toFields())));
			assertNotNull(PublicationSweep.retireJournal(storage));
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
		}
	}

	private static StagedProjection.StageResult stage(ClientStorage storage, FileCache cache, Map<String, String> files) throws Exception {
		return new StagedProjection(storage, cache, null).stage(ProjectionTestFixtures.rows(storage, files), StagedProjection.Hooks.NONE);
	}

	/** Stages the tree completely but refuses the swap, leaving {@code active.next/} for the next boot. */
	private static boolean stageWithoutFlip(ClientStorage storage, FileCache cache, Map<String, String> files) throws Exception {
		return new StagedProjection(storage, cache, null).stage(ProjectionTestFixtures.rows(storage, files), new StagedProjection.Hooks() {
			@Override
			public void beforeFlip(Path activeDirectory) throws FileSystemException {
				throw new FileSystemException(activeDirectory.toString(), null, "The process cannot access the file because it is being used by another process");
			}
		}).flipped();
	}
}
