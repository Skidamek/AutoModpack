package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.ProjectionTestFixtures.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.client.BootRecovery;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The review findings on the in-place projection, each asserting the fixed behaviour: repair never destroys on doubt,
 * every fallback names bytes the store holds, the Kilt gate decides once and relaunches once, and storage conditions
 * are failures. Runs on a case-insensitive filesystem too: set {@value UpdateTestFixtures#GAME_ROOT_ENVIRONMENT}.
 */
class ProjectionRepairTest {
	@TempDir
	Path temporaryDirectory;

	private static final Map<String, String> OLD = Map.of("mods/alpha-1.0.jar", "alpha one", "mods/beta.jar", "beta", "config/alpha.toml", "a = 1");
	private static final Map<String, String> NEW = Map.of("mods/alpha-1.1.jar", "alpha two", "mods/beta.jar", "beta", "config/alpha.toml", "a = 2");

	/** F1: a hinted row the file's own cache record vouches for still names an object; a missing one is acquired before the mark. */
	@Test
	void aHintedFallbackRowWhoseObjectIsGoneIsAcquiredFirst() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			String hash = replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");

			converge(storage, cache, NEW, Map.of("mods/alpha-1.0.jar", hash), ProjectionConvergence.Writes.NONE);
			assertTrue(ProjectionState.read(storage).fallback().stream().anyMatch(row -> row.sha1().equals(hash)));
			assertTrue(FileIntegrity.matches(storage.objectFile(hash), "alpha one".length(), hash), "the fallback's object exists before the first write");

			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(OLD, tree(storage));
		}
	}

	/** F1: the same without the hint, as before. */
	@Test
	void anUnhintedFallbackAcquiresTheBytes() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");
			converge(storage, cache, NEW, Map.of(), ProjectionConvergence.Writes.NONE);
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(OLD, tree(storage));
		}
	}

	/** F1: a fallback the store can no longer complete falls back to the committed generation, keeping what the store cannot give back. */
	@Test
	void aFallbackTheStoreCannotCompleteRestoresTheCommittedGeneration() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());
			dropObject(storage, rows(storage, Map.of("mods/alpha-1.0.jar", "alpha one")).get(0).sha1());
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);

			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionState.read(storage).converging());
			assertEquals(Map.of("mods/players.jar", "player added"), repairBackups(storage), "the file no object holds is kept before the restore");
		}
	}

	/**
	 * F2: a physical read failure is no unreadable document. Gates refuse, writers propagate, the sweep defers, and
	 * nothing is set aside or rebuilt: once the file reads again, the recorded fallback restores, player file included.
	 */
	@Test
	void aPhysicalReadFailureIsNeverRepaired() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/alpha-1.0.jar", "alpha one"));
			Files.writeString(storage.activePath("mods/dropped.jar"), "players own", StandardCharsets.UTF_8);
			Path held = storage.activePath("mods/alpha-1.0.jar");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(ProjectionState.read(storage).fallback().stream().anyMatch(row -> row.path().equals("mods/dropped.jar")));
			Map<String, String> mixed = tree(storage);

			Path state = storage.projectionStateFile();
			Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
			try {
				Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");
				IOException physical = assertThrows(IOException.class, () -> ProjectionState.owed(storage));
				assertFalse(physical instanceof ProjectionState.UnreadableException);
				assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
				assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
				assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).refusedByState());
				IOException writer = assertThrows(IOException.class, () -> new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
				assertFalse(writer instanceof ProjectionState.UnreadableException);
				PublicationSweep.sweepUnpinnedDirectories(storage);
				assertEquals(mixed, tree(storage), "nothing touched the projection on a read error");
				assertEquals(List.of(), asides(storage), "nothing was set aside on a read error");
			} finally {
				Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
			}
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/alpha-1.0.jar", "alpha one", "mods/dropped.jar", "players own"), tree(storage));
		}
	}

	/** P7: the one way a document of this version goes missing - a non-atomic replace - reads unreadable, never legacy. */
	@Test
	void aStateMissingBesideItsTemporaryReadsUnreadable() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Path state = storage.projectionStateFile();
			Path temporary = state.resolveSibling("." + state.getFileName() + "." + UUID.randomUUID() + ".tmp");
			Files.move(state, temporary);

			assertThrows(ProjectionState.UnreadableException.class, () -> ProjectionState.read(storage));
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertTrue(ProjectionState.owed(storage));

			assertTrue(PublicationSweep.restoreFallback(storage));
			assertEquals(OLD, tree(storage), "no journal: the projection is kept as it is");
			assertFalse(ProjectionState.owed(storage));
			assertFalse(Files.exists(temporary), "the temporary is evidence now, not the next document");
		}
	}

	/** F4: with no journal nothing can be converging, so an unreadable document is rewritten settled and active/ is left alone. */
	@Test
	void anUnreadableStateWithoutAJournalSettlesAndLeavesTheProjectionAlone() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		long before = ProjectionState.read(storage).revision();
		Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.projectionStateFile(), "{torn", StandardCharsets.UTF_8);
		assertTrue(ProjectionState.owed(storage));
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());

		PublicationSweep.sweepUnpinnedDirectories(storage);

		assertEquals(Map.of("mods/committed.jar", "committed", "mods/players.jar", "player added"), tree(storage));
		assertFalse(ProjectionState.owed(storage));
		assertTrue(ProjectionState.read(storage).revision() > before, "the repair moved the revision");
		assertEquals(1, asides(storage).size(), "the unreadable document is kept as evidence");
	}

	/** F4: with a journal the update rolls forward over the projection; the committed generation is only the fallback. */
	@Test
	void anUnreadableStateWithAJournalRollsForward() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.projectionStateFile(), "{torn", StandardCharsets.UTF_8);

			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());
			assertEquals(ProjectionState.Fallback.COMMITTED, ProjectionState.read(storage).fallbackSource());
			assertTrue(converge(storage, cache, NEW, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionState.settled(storage, "tx");
			assertEquals(NEW, tree(storage));
			assertEquals(ProjectionState.digest(rows(storage, NEW)), ProjectionState.read(storage).contentDigest());
		}
	}

	/** F4: an update abandoned after the repair restores the committed generation, and keeps every file the store cannot give back first. */
	@Test
	void anAbandonedRepairRestoresTheCommittedGenerationKeepingUnknownFiles() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Files.delete(storage.activePath("mods/beta.jar"));
			Files.writeString(storage.activePath("mods/beta.jar"), "player patched", StandardCharsets.UTF_8);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.projectionStateFile(), "{torn", StandardCharsets.UTF_8);
			// The journal's roll-forward runs first and stays owed on a held path.
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());
			assertEquals(Map.of("mods/beta.jar", "player patched"), repairBackups(storage), "the roll-forward kept the edit no object holds");
			Files.delete(storage.transactionFile());

			PublicationSweep.sweepUnpinnedDirectories(storage);

			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionState.owed(storage));
			assertEquals(Map.of("mods/beta.jar", "player patched"), repairBackups(storage), "only the file no object holds is kept");
		}
	}

	/** F4: a detached pack's projection is the player's; no repair rebuilds it. */
	@Test
	void anUnreadableStateNeverRebuildsADetachedPack() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertTrue(storage.isDetached(modpackId));
		Files.writeString(storage.activePath("mods/committed.jar"), "player patched", StandardCharsets.UTF_8);
		Files.writeString(storage.activePath("mods/players-own.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.projectionStateFile(), "{torn", StandardCharsets.UTF_8);

		assertTrue(ProjectionState.owed(storage));
		assertTrue(PublicationSweep.restoreFallback(storage));

		assertEquals(Map.of("mods/committed.jar", "player patched", "mods/players-own.jar", "player added"), tree(storage));
		assertFalse(ProjectionState.owed(storage));
	}

	/** F3: what no wait fixes is a failure with its reason, never a held file; a sharing violation still is one. */
	@Test
	void storageConditionsAreFailuresNotHeldFiles() {
		String file = temporaryDirectory.resolve("a.jar").toString();
		for (String reason : List.of("No space left on device", "Disk quota exceeded", "Read-only file system", "Operation not supported", "Function not implemented", "Input/output error"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), false), reason);
		for (String reason : List.of("There is not enough space on the disk", "The media is write protected", "The request is not supported"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), true), reason);
		assertEquals("the disk is full", StorageConditions.condition(new IOException(new FileSystemException(file, null, "No space left on device"))));
		assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file, null, "Read-only file system")));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "The process cannot access the file because it is being used by another process"), true));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "Text file busy"), false));
	}

	/**
	 * F5: the scan-time gate decides from one read; a boot whose recovery settled what the gate refused relaunches
	 * into that tree, and a later boot whose gate already saw that tree does not loop.
	 */
	@Test
	void aRefusedScanRelaunchesOnceWhenRecoverySettlesIt() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());

			assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan refused = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(refused.refusedByState());
			assertFalse(refused.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused), "still converging: a relaunch would load nothing more");

			assertTrue(PublicationSweep.restoreFallback(storage));
			assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
			assertTrue(Files.exists(storage.projectionRelaunchFile()));
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused), "the same settled tree does not relaunch again");

			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan exposed = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(exposed.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, exposed));
			assertFalse(Files.exists(storage.projectionRelaunchFile()), "a stable boot clears the guard");
		}
	}

	/** F5: what the scanner took is compared by content: a restore to the same tree needs no relaunch, a new tree does. */
	@Test
	void anExposedScanRelaunchesOnlyWhenTheContentMoved() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(scan.exposed());

			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertTrue(ProjectionState.read(storage).revision() > scan.revision());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scan), "the same tree came back");

			settle(storage, cache, NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scan));
		}
	}

	/** Detach breaks the shared inode by design; an attach puts it back, so the store and the projection own one inode again. */
	@Test
	void attachingRestoresTheSharedInodeDetachBroke() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path file = storage.activePath("mods/committed.jar");
		Path object = storage.objectFile(HashUtils.getHash(file));
		assertTrue(FileIntegrity.sameInode(file, object), "an installed row is the object's inode");
		String modpackId = storage.readActiveState().modpackId;

		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertFalse(FileIntegrity.sameInode(file, object), "detach gives the player a private copy");

		storage.setDetached(modpackId, false);
		new ClientGenerationStore(storage).reconcileProjectionOwnership();
		assertTrue(FileIntegrity.sameInode(file, object), "attaching restores the hard link");
		assertEquals("committed", Files.readString(file, StandardCharsets.UTF_8));
	}

	/** F6: the parent of every directory a run creates is forced before the run returns. */
	@Test
	void everyCreatedDirectoryIsForcedInItsParent() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Set<Path> forced = new HashSet<>();
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			boolean activeExisted = Files.exists(storage.activeDirectory());
			converge(storage, cache, Map.of("a/b/c/deep.jar", "deep"), Map.of(), new ProjectionConvergence.Writes() {
				@Override
				public void forced(Path directory) {
					forced.add(directory);
				}
			});
		}
		Path active = storage.activeDirectory();
		for (Path directory : List.of(active, active.resolve("a"), active.resolve("a/b"), active.resolve("a/b/c"))) assertTrue(forced.contains(directory), directory + " in " + forced);
	}

	/** F7: an object the fallback acquires is pinned in this instance's receipt before it exists, and after the mark. */
	@Test
	void fallbackAcquisitionsArePinnedBeforeTheyExist() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
			String hash = HashUtils.sha1("player added".getBytes(StandardCharsets.UTF_8));
			boolean[] seen = {false};
			converge(storage, cache, NEW, Map.of(), new ProjectionConvergence.Writes() {
				@Override
				public void acquiring(Set<String> hashes) throws IOException {
					seen[0] = true;
					assertTrue(hashes.contains(hash));
					assertFalse(Files.exists(storage.objectFile(hash)), "pinned before it exists");
					assertTrue(receipt(storage).contains(hash));
				}
			});
			assertTrue(seen[0]);
			assertTrue(Files.exists(storage.objectFile(hash)));
			assertTrue(receipt(storage).contains(hash), "the converging state pins it after the mark");
		}
	}

	/** F8: a writer outside the commit that re-links the projection moves the revision and forgets the content digest. */
	@Test
	void anOutsideRelinkMovesTheRevision() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
		}
		ProjectionState before = ProjectionState.read(storage);
		assertNotNull(before.contentDigest());
		ProjectionState.touched(storage);
		ProjectionState after = ProjectionState.read(storage);
		assertTrue(after.revision() > before.revision());
		assertNull(after.contentDigest());
		assertFalse(after.sameContentAs(before));
	}

	/**
	 * A case-only rename, a directory case change, a version bump and a file-to-directory change, then a crash before
	 * each write and a restore to the exact old names. On a case-insensitive mount with the store on another volume
	 * this runs the verified-copy path.
	 */
	@Test
	void caseOnlyRenamesAndShapeChangesRestoreExactlyAtEveryCrash() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Map<String, String> before = Map.of("mods/Sodium.jar", "sodium", "Config/x.toml", "x", "mods/lithium-1.0.jar", "l1", "shaderpacks/pack.zip", "zip");
		Map<String, String> after = Map.of("mods/sodium.jar", "sodium", "config/x.toml", "x", "mods/lithium-1.1.jar", "l2", "shaderpacks/pack.zip/inner.txt", "dir");
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, before);
			assertEquals(before, tree(storage));
			assertTrue(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionState.settled(storage, "tx");
			assertEquals(List.of("lithium-1.1.jar", "sodium.jar"), names(storage.activePath("mods")));
			assertTrue(names(storage.activeDirectory()).contains("config"), names(storage.activeDirectory()).toString());
			assertEquals(after, tree(storage));
			assertFalse(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).changed(), "a second run is a no-op");

			for (int crashAt = 0; crashAt < 12; crashAt++) {
				settle(storage, cache, before);
				assertEquals(before, tree(storage));
				int[] seen = {0};
				int at = crashAt;
				try {
					converge(storage, cache, after, Map.of(), new ProjectionConvergence.Writes() {
						@Override
						public void beforeWrite(Path target) {
							if (seen[0]++ == at) throw new IllegalStateException("crash");
						}
					});
				} catch (IllegalStateException crashed) {
					assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
					assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
					assertEquals(before, tree(storage), "restore at crash " + at);
					assertTrue(names(storage.activePath("mods")).contains("Sodium.jar"), "exact case restored at " + at + ": " + names(storage.activePath("mods")));
					assertEquals(List.of(), repairBackups(storage).keySet().stream().toList(), "nothing the store lacks was destroyed");
					continue;
				}
				ProjectionState.settled(storage, "tx" + at);
				assertEquals(after, tree(storage));
			}
		}
	}

	/**
	 * R2-1: a read failure that persists is never a held file and never bricks: this boot refuses and names the file,
	 * and the next boot sets the document aside and runs the non-destructive repair.
	 */
	@Test
	void aPersistentReadFailureIsRepairedAtTheNextBootAndIsNeverAHeldFile() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
		}
		Path state = storage.projectionStateFile();
		Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
		Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");

		new BootRecovery(storage, TestEnvironment.noopLoader()).recover();
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason(), "the first boot that meets it refuses");
		assertTrue(Files.exists(state.resolveSibling(ProjectionState.READ_FAILURE_FILE)), "and records it");
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			IOException update = assertThrows(IOException.class, () -> converge(storage, cache, NEW, Map.of(), ProjectionConvergence.Writes.NONE));
			assertInstanceOf(ProjectionState.UnavailableException.class, update);
			assertTrue(update.getMessage().contains(state.toString()), update.getMessage());
			assertFalse(StorageConditions.isLockFailure(update, true), "never a held file, not even on Windows");
			assertFalse(StorageConditions.isLockFailure(update, false));
		}

		ProjectionState.assumeNextBoot();
		new BootRecovery(storage, TestEnvironment.noopLoader()).recover();
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason(), "the next boot repaired it");
		assertEquals(OLD, tree(storage), "without touching the projection");
		assertFalse(Files.exists(state.resolveSibling(ProjectionState.READ_FAILURE_FILE)));
		assertEquals(1, asides(storage).size(), "the unreadable document is kept aside");
	}

	/** R2-2: full and read-only are decided by the store, in any language; the same message on a store with room is a held file. */
	@Test
	void aFullDiskIsDecidedByTheStoreInAnyLanguage() throws Exception {
		Path file = Files.createFile(temporaryDirectory.resolve("a.jar"));
		List<String> localized = List.of("Brak miejsca na urządzeniu", "Za mało miejsca na dysku.", "Kein Speicherplatz mehr verfügbar");
		StorageConditions.Stores real = StorageConditions.stores;
		try {
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 512 * 1024);
			for (String reason : localized) {
				FileSystemException failure = new FileSystemException(file.toString(), null, reason);
				assertFalse(StorageConditions.isLockFailure(failure, false, 64 * 1024), reason);
				assertFalse(StorageConditions.isLockFailure(failure, true, 64 * 1024), reason);
				assertTrue(StorageConditions.condition(failure, 64 * 1024).startsWith("the disk is full"));
			}
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 10L << 30);
			assertTrue(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca na urządzeniu"), 64 * 1024) == null, "room on the store: not full");
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Proces nie może uzyskać dostępu do pliku, ponieważ jest on używany przez inny proces."), true));
			assertNotNull(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca"), (10L << 30)), "a write larger than the free space is full");
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Locking not supported by this driver"), true), "no bare substring decides");
			StorageConditions.stores = existing -> new StorageConditions.Store(true, 10L << 30);
			assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file.toString(), null, "System plików tylko do odczytu")));
		} finally {
			StorageConditions.stores = real;
		}
	}

	/** R2-3: the guard is the tree already relaunched into; a different tree relaunches, a clean scan clears it. */
	@Test
	void theRelaunchGuardIsKeyedToItsRelaunchAndClearedByAnyBootThatNeedsNone() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
		}
		ProjectionState state = ProjectionState.read(storage);
		ProjectionAvailability.Scan refused = new ProjectionAvailability.Scan(state, true, false, null);
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused), "the same settled tree does not relaunch again");
		assertTrue(Files.exists(storage.projectionRelaunchFile()));

		assertFalse(ProjectionAvailability.mustRelaunch(storage, null), "a boot without a directory scan needs none");
		assertFalse(Files.exists(storage.projectionRelaunchFile()), "and clears the guard");
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused), "so a later need relaunches");

		Files.writeString(storage.projectionRelaunchFile(), "{\"content\":\"digest:other\"}");
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused), "a different tree always relaunches");
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused), "that tree is now the one already relaunched into");
		assertFalse(ProjectionAvailability.mustRelaunch(storage, new ProjectionAvailability.Scan(state, false, true, null)));
		assertFalse(Files.exists(storage.projectionRelaunchFile()), "a clean scan clears it");
	}

	/** R2-3: the guard remembers the trees it already relaunched into, so a repair that alternates between two cannot loop. */
	@Test
	void theRelaunchGuardRefusesAnAlternatingPair() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
			ProjectionAvailability.Scan scannedOld = new ProjectionAvailability.Scan(ProjectionState.read(storage), false, true, null);
			settle(storage, cache, NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedOld), "recovery settled a tree the loader did not take");

			ProjectionAvailability.Scan scannedNew = new ProjectionAvailability.Scan(ProjectionState.read(storage), false, true, null);
			settle(storage, cache, OLD);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedNew), "and then the other tree, which is new to the guard");

			// A repair that keeps flipping between the same two trees must not spend another relaunch on either of them.
			settle(storage, cache, NEW);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedOld), "the alternating pair does not relaunch again");
			settle(storage, cache, OLD);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedNew), "in either order");
		}
	}

	/** R2-3: a transient read failure at scan time is retried, so it neither refuses Kilt nor spends a relaunch. */
	@Test
	void aTransientReadFailureAtScanTimeIsRetried() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, OLD);
		}
		Path state = storage.projectionStateFile();
		Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
		Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");
		Thread release = new Thread(() -> {
			try {
				Thread.sleep(150);
				Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		release.start();
		try {
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).exposed());
		} finally {
			release.join();
			Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
		}
		assertFalse(ProjectionAvailability.mustRelaunch(storage, ProjectionAvailability.scan(storage.gameDirectory())));
	}

	/** R2-4: a detached pack whose recorded tree the store cannot complete stays refused, never settled mixed; restored once the bytes are back. */
	@Test
	void aDetachedPackWithAnIncompleteFallbackStaysRefused() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		new ClientGenerationStore(storage).declareDetached(storage.readActiveState().modpackId);
		Map<String, String> before = Map.of("mods/committed.jar", "committed", "mods/old-1.0.jar", "old one");
		Map<String, String> after = Map.of("mods/committed.jar", "committed", "mods/old-1.1.jar", "old two");
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			String oldOne = rows(storage, Map.of("mods/old-1.0.jar", "old one")).get(0).sha1();
			Files.copy(storage.objectFile(oldOne), storage.activePath("mods/old-1.0.jar"));
			assertEquals(before, tree(storage));
			Path held = storage.activePath("mods/old-1.0.jar");
			assertFalse(converge(storage, cache, after, Map.of(), holding(held::equals)).converged());
			String committed = rows(storage, Map.of("mods/committed.jar", "committed")).get(0).sha1();
			Files.delete(storage.activePath("mods/committed.jar"));
			dropObject(storage, committed);

			assertFalse(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason(), "refused, not vouched for");
			assertFalse(tree(storage).containsKey("mods/old-1.1.jar"), "what the store holds is put back: " + tree(storage));
			assertTrue(tree(storage).containsKey("mods/old-1.0.jar"));

			rows(storage, Map.of("mods/committed.jar", "committed"));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(before, tree(storage));
			assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		}
	}

	/** R2-5: a held unknown file is kept only when it actually goes, once per content, listed, and the backups are bounded. */
	@Test
	void repairBackupsAreKeptOnceListedAndBounded() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path unknown = storage.activePath("mods/unknown.jar");
		Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.projectionStateFile(), "{torn", StandardCharsets.UTF_8);
		for (int attempt = 0; attempt < 3; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				assertFalse(new ProjectionConvergence(storage, cache, holding(unknown::equals)).restoreFallback());
			}
		}
		assertEquals(Map.of(), repairBackups(storage), "a held file is not removed, so nothing is copied for it");
		for (int attempt = 0; attempt < 2; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheDirectory())) {
				new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback();
			}
			if (!Files.exists(unknown)) Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
			ProjectionState.converging(storage, "again", rows(storage, Map.of("mods/committed.jar", "committed")));
		}
		assertEquals(Map.of("mods/unknown.jar", "nobody has me"), repairBackups(storage));
		List<String[]> entries = indexEntries(storage);
		assertEquals(1, entries.size(), "the same bytes at the same path are kept once: " + entries);
		assertEquals("mods/unknown.jar", entries.get(0)[3]);

		Path other = temporaryDirectory.resolve("other.jar");
		Files.writeString(other, "another unknown file", StandardCharsets.UTF_8);
		String otherHash = HashUtils.sha1("another unknown file".getBytes(StandardCharsets.UTF_8));
		Files.setLastModifiedTime(ProjectionRepairBackups.directory(storage).resolve(entries.get(0)[1]), FileTime.fromMillis(0));
		assertNotNull(ProjectionRepairBackups.keep(storage, other, "mods/other.jar", otherHash, Files.size(other)));
		ProjectionRepairBackups.bound(storage, Set.of(otherHash), 20);
		assertEquals(Map.of("mods/other.jar", "another unknown file"), repairBackups(storage), "the oldest entry went, the newest stayed");
	}

	/** {@code INDEX.txt} as the player reads it: time, sha1, size, original path. */
	private static List<String[]> indexEntries(ClientStorage storage) throws IOException {
		List<String[]> entries = new ArrayList<>();
		for (String line : Files.readAllLines(ProjectionRepairBackups.directory(storage).resolve(ProjectionRepairBackups.INDEX), StandardCharsets.UTF_8)) {
			String[] fields = line.split("\t", 4);
			if (fields.length == 4) entries.add(fields);
		}
		return entries;
	}

	private static void commit(ClientStorage storage) throws Exception {
		byte[] bytes = "committed".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/committed.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(target.document(), target.selection().intent());
	}

	private static String replaceWithARecordedCopyAndDropTheObject(ClientStorage storage, FileCache cache, String path, String content) throws Exception {
		Path file = storage.activePath(path);
		String hash = rows(storage, Map.of(path, content)).get(0).sha1();
		Path copy = file.resolveSibling(file.getFileName() + ".copy");
		Files.copy(file, copy);
		ImmutableFiles.unprotect(file);
		Files.delete(file);
		Files.move(copy, file);
		cache.overwriteCache(file, hash);
		dropObject(storage, hash);
		return hash;
	}

	private static void dropObject(ClientStorage storage, String hash) throws IOException {
		Path object = storage.objectFile(hash);
		ImmutableFiles.unprotect(object);
		Files.delete(object);
	}

	private static Set<String> receipt(ClientStorage storage) throws IOException {
		Set<String> hashes = new HashSet<>();
		try (Stream<Path> receipts = Files.list(storage.dataLocation().layout().objectOwnersDirectory())) {
			for (Path path : receipts.filter(path -> path.getFileName().toString().endsWith(".client.json")).toList())
				hashes.addAll(ConfigTools.read(path, StorageJsons.ObjectOwnershipFields.class).orElseThrow().objectHashes);
		}
		return hashes;
	}

	/** The kept files by projection path, from the content-addressed backup directory ({@code <sha1>/<path>}). */
	static Map<String, String> repairBackups(ClientStorage storage) throws IOException {
		Map<String, String> kept = new TreeMap<>();
		Path root = ProjectionRepairBackups.directory(storage);
		if (!Files.isDirectory(root)) return kept;
		try (Stream<Path> buckets = Files.list(root)) {
			for (Path bucket : buckets.filter(Files::isDirectory).toList()) kept.putAll(files(bucket));
		}
		return kept;
	}

	private static List<String> asides(ClientStorage storage) throws IOException {
		try (Stream<Path> entries = Files.list(storage.clientDirectory())) {
			return entries.map(path -> path.getFileName().toString()).filter(name -> name.startsWith("projection-state.json.corrupt-")).toList();
		}
	}

}
