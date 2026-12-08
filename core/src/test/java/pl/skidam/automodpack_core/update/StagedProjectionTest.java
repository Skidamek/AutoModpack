package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The staged swap: a complete tree is built beside the live one, two sibling renames adopt it, and every crash point
 * recovers to one complete tree that is either the old one or the new one, never a mixture.
 */
class StagedProjectionTest {
	@TempDir
	Path temporaryDirectory;

	private static final class Crash extends Error {}

	private static final Map<String, String> OLD = Map
			.of("mods/alpha.jar", "alpha", "config/alpha.toml", "a = 1", "resourcepacks/pack/assets/x.json", "{}");

	private static final Map<String, String> NEW = Map
			.of("mods/beta.jar", "beta", "config/alpha.toml", "a = 2", "resourcepacks/pack", "now a zip");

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
	void sharedStoreObjectsNamesEveryCasObjectTheTreeHardLinks() throws Exception {
		ClientStorage storage = storage("shared-store-links");
		Map<String, String> tree = Map.of("mods/alpha.jar", "alpha", "config/alpha.toml", "a = 1");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			List<StagedProjection.Row> rows = ProjectionTestFixtures.rows(storage, tree);
			assertTrue(new StagedProjection(storage, cache, null).stage(rows, StagedProjection.Hooks.NONE).flipped());
			for (StagedProjection.Row row : rows) cache.overwriteCache(storage.activePath(row.path()), row.sha1());

			List<Path> shared = StagedProjection.sharedStoreObjects(
					storage.activeDirectory(), new StagedProjection.StoreLinks(storage.objectsDirectory(), cache));

			assertEquals(
					rows.stream().map(row -> storage.objectFile(row.sha1())).sorted().toList(),
					shared.stream().sorted().toList(),
					"every projection row resolves to the store object it shares an inode with");
		}
	}

	@Test
	void recoveryWithoutARegisteredStoreDerivesTheStoreAndResealsSharedCasObjects() throws Exception {
		ClientStorage storage = storage("boot-gate-seal");
		Path game = storage.gameDirectory();
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			List<StagedProjection.Row> rows = ProjectionTestFixtures.rows(storage, OLD);
			Path previous = storage.activePrevDirectory();
			try (Stream<Path> live = Files.walk(storage.activeDirectory())) {
				for (Path file : live.filter(Files::isRegularFile).toList()) {
					Path link = previous.resolve(storage.activeDirectory().relativize(file).toString());
					Files.createDirectories(link.getParent());
					Files.createLink(link, file);
				}
			}
			// Deleting a read-only name on NTFS clears the flag on the inode every CAS object shares with it.
			for (StagedProjection.Row row : rows) ImmutableFiles.unprotect(storage.objectFile(row.sha1()));
			StagedProjection.forgetStore(game);

			boolean previousPolicy = StagedProjection.resealSharedObjectsOnDelete;
			StagedProjection.resealSharedObjectsOnDelete = true;
			try {
				resolvingDataRoot(storage, () -> {
					StagedProjection.StoreLinks store = StagedProjection.storeLinks(game);
					assertNotNull(store, "the boot gate must derive the store before ClientStorage.open registers it");
					assertEquals(storage.objectsDirectory(), store.objectsDirectory());
					assertEquals(
							rows.stream().map(row -> storage.objectFile(row.sha1())).sorted().toList(),
							StagedProjection.sharedStoreObjects(previous, store).stream().sorted().toList(),
							"the derived store names every shared CAS object");
					assertTrue(StagedProjection.recover(game));
					return null;
				});
			} finally {
				StagedProjection.resealSharedObjectsOnDelete = previousPolicy;
			}
			assertFalse(Files.exists(previous));
			for (StagedProjection.Row row : rows) {
				assertTrue(
						ImmutableFiles.isProtected(storage.objectFile(row.sha1())),
						"the boot gate resealed " + row.path());
			}
		}
	}

	private static <T> T resolvingDataRoot(ClientStorage storage, Callable<T> action) throws Exception {
		String previous = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);
		System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, storage.dataLocation().root().toString());
		try {
			return action.call();
		} finally {
			if (previous == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previous);
		}
	}

	@Test
	void matchesActiveRejectsStrayRedirectsInsideTheLiveTree() throws Exception {
		ClientStorage storage = storage("matches-stray");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			List<StagedProjection.Row> rows = ProjectionTestFixtures.rows(storage, OLD);
			assertTrue(StagedProjection.matchesActive(storage, rows, cache));
			Path outside = Files
					.writeString(temporaryDirectory.resolve("outside.jar"), "outside", StandardCharsets.UTF_8);
			Path strayLink = storage.activeDirectory().resolve("mods/stray.jar");
			Files.createSymbolicLink(strayLink, outside);
			assertFalse(StagedProjection.matchesActive(storage, rows, cache), "a stray symlink is not the target tree");
			Files.delete(strayLink);
			Path outsideDirectory = Files.createDirectories(temporaryDirectory.resolve("outside-directory"));
			Files.createSymbolicLink(storage.activeDirectory().resolve("mods/stray-directory"), outsideDirectory);
			assertFalse(
					StagedProjection.matchesActive(storage, rows, cache),
					"a stray directory link is not the target tree");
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
					new StagedProjection(storage, cache, null)
							.stage(ProjectionTestFixtures.rows(storage, NEW), new StagedProjection.Hooks() {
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
				assertEquals(
						OLD, ProjectionTestFixtures.tree(storage),
						"active stays complete before recovery at " + crashAt);
				StagedProjection.recover(game);
				assertEquals(
						crashAt == rows ? NEW : OLD, ProjectionTestFixtures.tree(storage),
						"recovery at crash " + crashAt);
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
			Files.writeString(
					storage.activeNextDirectory().resolve("mods/partial.jar"), "partial", StandardCharsets.UTF_8);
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
			StagedProjection.StageResult result = new StagedProjection(storage, cache, null)
					.stage(ProjectionTestFixtures.rows(storage, NEW), StagedProjection.Hooks.NONE, rejectsAtomic);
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
			StagedProjection.StageResult result = new StagedProjection(storage, cache, null)
					.stage(ProjectionTestFixtures.rows(storage, NEW), new StagedProjection.Hooks() {
						@Override
						public void beforeFlip(Path activeDirectory) throws FileSystemException {
							throw new FileSystemException(
									activeDirectory.toString(), null,
									"The process cannot access the file because it is being used by another process");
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
	void aFailedSecondRenameRestoresTheSwappedOutLiveTree() throws Exception {
		ClientStorage storage = storage("half-flip");
		Path game = storage.gameDirectory();
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			assertFalse(
					new StagedProjection(storage, cache, null)
							.stage(ProjectionTestFixtures.rows(storage, NEW), new StagedProjection.Hooks() {
								@Override
								public void beforeFlip(Path activeDirectory) throws FileSystemException {
									throw new FileSystemException(
											activeDirectory.toString(), null,
											"The process cannot access the file because it is being used by another process");
								}
							})
							.flipped());
			Path next = storage.activeNextDirectory();

			assertThrows(
					IOException.class,
					() -> StagedProjection.recover(game, StagedProjection.Hooks.NONE, (source, destination) -> {
						if (source.equals(next)) throw new IOException("No space left on device");
						Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE);
					}));

			assertEquals(
					OLD, ProjectionTestFixtures.tree(storage),
					"the swapped-out tree is renamed back when the stage cannot land");
			assertFalse(Files.exists(storage.activePrevDirectory()));
			assertTrue(StagedProjection.recover(game));
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void aStrayFileWhereTheStageBelongsIsRemoved() throws Exception {
		ClientStorage storage = storage("stray");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(stage(storage, cache, OLD).flipped());
			Files.writeString(storage.activeNextDirectory(), "not a directory");

			StagedProjection.recover(storage.gameDirectory());

			assertFalse(Files.exists(storage.activeNextDirectory()));
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void noOpAttachAndDetachDoNotStageOrFlipDirectories() throws Exception {
		ClientStorage storage = storage("detached");
		byte[] bytes = "pack bytes".getBytes(StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			String hash = UpdateTestFixtures.store(storage, bytes);
			SelectedModpackTarget target = UpdateTestFixtures
					.target(storage, "mods/pack.jar", "mod", false, hash, bytes.length);
			storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
			assertTrue(stage(storage, cache, Map.of("mods/pack.jar", "pack bytes")).flipped());
			List<String> directories = ProjectionTestFixtures.names(storage.clientDirectory());
			Map<String, String> tree = ProjectionTestFixtures.tree(storage);
			String modpackId = target.manifest().modpackId();

			new ProjectionOwnership(storage).declareDetached(modpackId);
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
			assertEquals(directories, ProjectionTestFixtures.names(storage.clientDirectory()));
			assertEquals(tree, ProjectionTestFixtures.tree(storage));

			storage.setDetached(modpackId, false);
			new ProjectionOwnership(storage).reconcile();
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
					throw new FileSystemException(
							activeDirectory.toString(), null,
							"The process cannot access the file because it is being used by another process");
				}
			}).flipped());
			ClientObjectStore.pruneUnreachableObjects(storage);
			for (StagedProjection.Row row : staged) {
				assertTrue(
						FileIntegrity.matchesNamed(storage.objectFile(row.sha1()), row.size(), row.sha1(), cache),
						row.path());
			}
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
			SelectedModpackTarget target = UpdateTestFixtures.target(
					storage, "mods/planned.jar", "mod", false, UpdateTestFixtures.store(storage, bytes), bytes.length);
			ClientConfigJsons.ClientConfigFieldsV3 config = new ClientConfigJsons.ClientConfigFieldsV3();
			UpdatePlan plan = new UpdatePlan(
					target.manifest().modpackId(), target.packTarget(), List.of(), config, Set.of(), List.of(),
					ChangeSet.empty());
			new UpdateJournal(storage).write(
					UpdateTransaction.create(
							plan, target, storage.overlayDigest(target.manifest().modpackId()),
							new PlannedAgainst(config, target.document().ownershipLedger().toFields())));
			assertNotNull(PublicationSweep.retireJournal(storage));
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
		}
	}

	// ---- cross-volume reuse and parallel placement ----

	@Test
	void anUnchangedFileIsReusedByHardLinkFromTheLiveTreeWhenCasCannotLink() throws Exception {
		ClientStorage storage = storage("reuse-live");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			Map<String, String> first = Map.of("mods/keep.jar", "keep", "mods/change.jar", "one");
			Map<String, String> second = Map.of("mods/keep.jar", "keep", "mods/change.jar", "two");
			byte[] keepBytes = "keep".getBytes(StandardCharsets.UTF_8);
			assertTrue(stage(storage, cache, first).flipped());
			// Give the live file its own inode, as a cross-volume store does: the CAS object is not its source.
			Path keep = storage.activePath("mods/keep.jar");
			ImmutableFiles.unprotect(keep);
			Files.delete(keep);
			Files.write(keep, keepBytes);
			ImmutableFiles.protect(keep);
			FileCache.StatSnapshot live = FileCache.statSnapshot(keep);
			assertNotNull(live.fileKey(), "this filesystem reports no file key");
			assertFalse(
					FileIntegrity.sameInode(keep, storage.objectFile(HashUtils.sha1(keepBytes))),
					"the live file must be a distinct inode");
			String changedKey = FileCache.statSnapshot(storage.activePath("mods/change.jar")).fileKey();

			assertTrue(stageAcrossVolumes(storage, cache, second).flipped());

			Path stagedKeep = storage.activePath("mods/keep.jar");
			Path stagedChange = storage.activePath("mods/change.jar");
			assertEquals("keep", Files.readString(stagedKeep));
			assertEquals("two", Files.readString(stagedChange));
			assertEquals(
					live.fileKey(), FileCache.statSnapshot(stagedKeep).fileKey(),
					"the unchanged file reuses the live inode");
			assertFalse(
					FileIntegrity.sameInode(stagedKeep, storage.objectFile(HashUtils.sha1(keepBytes))),
					"the live file, not the CAS object, is the linked source");
			assertNotEquals(
					changedKey, FileCache.statSnapshot(stagedChange).fileKey(),
					"the changed file comes from CAS, not the live tree");
		}
	}

	@Test
	void aCorruptLiveFileIsNeverReusedWhenCasCannotLink() throws Exception {
		ClientStorage storage = storage("reuse-corrupt");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			Map<String, String> first = Map.of("mods/keep.jar", "keep", "mods/change.jar", "one");
			Map<String, String> second = Map.of("mods/keep.jar", "keep", "mods/change.jar", "two");
			assertTrue(stage(storage, cache, first).flipped());
			Path keep = storage.activePath("mods/keep.jar");
			// Same size and same path, different file: size and the name alone must never prove the content.
			ImmutableFiles.unprotect(keep);
			Files.delete(keep);
			Files.write(keep, "KEEP".getBytes(StandardCharsets.UTF_8));
			String corruptKey = FileCache.statSnapshot(keep).fileKey();

			assertTrue(stageAcrossVolumes(storage, cache, second).flipped());

			Path stagedKeep = storage.activePath("mods/keep.jar");
			assertEquals("keep", Files.readString(stagedKeep));
			assertNotEquals(
					corruptKey, FileCache.statSnapshot(stagedKeep).fileKey(),
					"a corrupt live file is replaced from CAS, never reused");
		}
	}

	@Test
	void stagingManyRowsPlacesEveryRowOnceAndConverges() throws Exception {
		ClientStorage storage = storage("parallel");
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < 12; index++) files.put("mods/part-" + index + ".jar", "payload-" + index);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			AtomicInteger writes = new AtomicInteger();
			StagedProjection.StageResult result = new StagedProjection(storage, cache, null)
					.stage(ProjectionTestFixtures.rows(storage, files), new StagedProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							writes.incrementAndGet();
						}
					}, (source, destination) -> Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE),
							withoutCasLinks(storage));
			assertTrue(result.flipped());
			assertEquals(files.size(), writes.get());
			assertEquals(files, ProjectionTestFixtures.tree(storage));
		}
	}

	private static StagedProjection.StageResult stage(ClientStorage storage, FileCache cache, Map<String, String> files)
			throws Exception {
		return new StagedProjection(storage, cache, null)
				.stage(ProjectionTestFixtures.rows(storage, files), StagedProjection.Hooks.NONE);
	}

	private static StagedProjection.StageResult stageAcrossVolumes(
			ClientStorage storage,
			FileCache cache,
			Map<String, String> files) throws Exception {
		return new StagedProjection(storage, cache, null).stage(
				ProjectionTestFixtures.rows(storage, files), StagedProjection.Hooks.NONE,
				(source, destination) -> Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE),
				withoutCasLinks(storage));
	}

	/** A CAS on another volume: every hard link out of the object store is refused, exactly as a cross-device link is. */
	private static StagedProjection.Linker withoutCasLinks(ClientStorage storage) {
		return (link, source) -> {
			if (source.startsWith(storage.objectsDirectory())) return false;
			try {
				Files.createLink(link, source);
				return true;
			} catch (FileSystemException | UnsupportedOperationException refused) {
				return false;
			}
		};
	}

	/** Stages the tree completely but refuses the swap, leaving {@code active.next/} for the next boot. */
	private static boolean stageWithoutFlip(ClientStorage storage, FileCache cache, Map<String, String> files)
			throws Exception {
		return new StagedProjection(storage, cache, null)
				.stage(ProjectionTestFixtures.rows(storage, files), new StagedProjection.Hooks() {
					@Override
					public void beforeFlip(Path activeDirectory) throws FileSystemException {
						throw new FileSystemException(
								activeDirectory.toString(), null,
								"The process cannot access the file because it is being used by another process");
					}
				})
				.flipped();
	}
}
