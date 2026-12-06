package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ProjectionTestFixtures.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Repair, fallback acquisition, and the loader gates: a fallback names bytes the store holds, and the gates decide
 * once from one recorded tree.
 */
class ProjectionRepairTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage storage() throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory);
	}

	// ---- repair, fallback acquisition, and the loader gates ----

	private static final Map<String, String> REPAIR_OLD = Map.of("mods/alpha-1.0.jar", "alpha one", "mods/beta.jar", "beta", "config/alpha.toml", "a = 1");
	private static final Map<String, String> REPAIR_NEW = Map.of("mods/alpha-1.1.jar", "alpha two", "mods/beta.jar", "beta", "config/alpha.toml", "a = 2");

	@Test
	void aHintedFallbackRowWhoseObjectIsGoneIsAcquiredFirst() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			String hash = replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");
			converge(storage, cache, REPAIR_NEW, Map.of("mods/alpha-1.0.jar", hash), ProjectionConvergence.Writes.NONE);
			assertTrue(ProjectionMarker.read(storage).fallback().stream().anyMatch(row -> row.sha1().equals(hash)));
			assertTrue(FileIntegrity.matches(storage.objectFile(hash), "alpha one".length(), hash));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(REPAIR_OLD, tree(storage));
		}
	}

	@Test
	void anUnhintedFallbackAcquiresTheBytes() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");
			converge(storage, cache, REPAIR_NEW, Map.of(), ProjectionConvergence.Writes.NONE);
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(REPAIR_OLD, tree(storage));
		}
	}

	@Test
	void aFallbackTheStoreCannotCompleteRestoresTheCommittedGeneration() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			dropObject(storage, rows(storage, Map.of("mods/alpha-1.0.jar", "alpha one")).get(0).sha1());
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionMarker.read(storage).dirty());
			assertEquals(Map.of(storage.recoveredDirectory().relativize(RecoveredFiles.path(storage, "mods/players.jar", HashUtils.sha1("player added".getBytes(StandardCharsets.UTF_8)))).toString()
					.replace('\\', '/'), "player added"), repairBackups(storage));
		}
	}

	@Test
	void aPhysicalReadFailureIsNeverRepaired() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/alpha-1.0.jar", "alpha one"));
			Files.writeString(storage.activePath("mods/dropped.jar"), "players own", StandardCharsets.UTF_8);
			Path held = storage.activePath("mods/alpha-1.0.jar");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(ProjectionMarker.read(storage).fallback().stream().anyMatch(row -> row.path().equals("mods/dropped.jar")));
			Map<String, String> mixed = tree(storage);
			Path state = storage.runtimeFile();
			Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
			try {
				Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");
				IOException physical = assertThrows(IOException.class, () -> ProjectionMarker.owed(storage));
				assertFalse(physical instanceof ProjectionMarker.UnreadableException);
				assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
				assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
				assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).refusedByState());
				IOException writer = assertThrows(IOException.class, () -> new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
				assertFalse(writer instanceof ProjectionMarker.UnreadableException);
				PublicationSweep.sweepUnpinnedDirectories(storage);
				assertEquals(mixed, tree(storage));
				assertEquals(List.of(), asides(storage));
			} finally {
				Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
			}
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/alpha-1.0.jar", "alpha one", "mods/dropped.jar", "players own"), tree(storage));
		}
	}

	@Test
	void aStateMissingBesideItsTemporaryReadsUnreadable() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path state = storage.runtimeFile();
			Path temporary = state.resolveSibling("." + state.getFileName() + "." + UUID.randomUUID() + ".tmp");
			Files.move(state, temporary);
			assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertTrue(ProjectionMarker.owed(storage));
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertEquals(REPAIR_OLD, tree(storage));
			assertFalse(ProjectionMarker.owed(storage));
			assertFalse(Files.exists(temporary));
		}
	}

	@Test
	void anUnreadableStateWithoutAJournalSettlesAndLeavesTheProjectionAlone() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		assertTrue(ProjectionMarker.owed(storage));
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		PublicationSweep.sweepUnpinnedDirectories(storage);
		assertEquals(Map.of("mods/committed.jar", "committed", "mods/players.jar", "player added"), tree(storage));
		assertFalse(ProjectionMarker.owed(storage));
		assertEquals(0, repairBackups(storage).size());
		assertEquals(1, asides(storage).size());
	}

	@Test
	void anUnreadableStateWithAJournalRollsForward() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertEquals(ProjectionMarker.Fallback.COMMITTED, ProjectionMarker.read(storage).fallbackSource());
			assertTrue(converge(storage, cache, REPAIR_NEW, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionMarker.settled(storage, "tx");
			assertEquals(REPAIR_NEW, tree(storage));
			assertEquals(ProjectionMarker.digest(rows(storage, REPAIR_NEW)), ProjectionMarker.read(storage).treeDigest());
		}
	}

	@Test
	void anAbandonedRepairRestoresTheCommittedGenerationKeepingUnknownFiles() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			ImmutableFiles.deleteIfExists(storage.activePath("mods/beta.jar"));
			Files.writeString(storage.activePath("mods/beta.jar"), "player patched", StandardCharsets.UTF_8);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			String patchedRecovered = storage.recoveredDirectory().relativize(RecoveredFiles.path(storage, "mods/beta.jar", HashUtils.sha1("player patched".getBytes(StandardCharsets.UTF_8))))
					.toString().replace('\\', '/');
			assertEquals(Map.of(patchedRecovered, "player patched"), repairBackups(storage));
			Files.delete(storage.transactionFile());
			PublicationSweep.sweepUnpinnedDirectories(storage);
			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionMarker.owed(storage));
			assertEquals(Map.of(patchedRecovered, "player patched"), repairBackups(storage));
		}
	}

	@Test
	void anUnreadableStateWithoutAJournalKeepsADetachedPackAsItStands() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		Files.writeString(storage.activePath("mods/committed.jar"), "player patched", StandardCharsets.UTF_8);
		Files.writeString(storage.activePath("mods/players-own.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		Map<String, String> before = tree(storage);
		assertTrue(PublicationSweep.restoreFallback(storage));
		assertEquals(before, tree(storage));
		assertFalse(ProjectionMarker.owed(storage));
	}

	@Test
	void anUnreadableDetachedStateStaysRefusedInsteadOfBeingVouchedFor() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertTrue(storage.isDetached(modpackId));
		Files.writeString(storage.activePath("mods/committed.jar"), "player patched", StandardCharsets.UTF_8);
		Files.writeString(storage.activePath("mods/players-own.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		Map<String, String> before = tree(storage);
		assertTrue(ProjectionMarker.owed(storage));
		assertFalse(PublicationSweep.restoreFallback(storage));
		assertEquals(before, tree(storage));
		assertTrue(ProjectionMarker.owed(storage));
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
	}

	@Test
	void storageConditionsAreFailuresNotHeldFiles() {
		String file = temporaryDirectory.resolve("a.jar").toString();
		for (String reason : List.of("No space left on device", "Disk quota exceeded", "Read-only file system", "Operation not supported", "Function not implemented", "Input/output error"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), false), reason);
		for (String reason : List.of("There is not enough space on the disk", "The media is write protected", "The request is not supported"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), true), reason);
		assertEquals("the disk is full", StorageConditions.condition(new IOException(new FileSystemException(file, null, "No space left on device")), 0));
		assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file, null, "Read-only file system"), 0));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "The process cannot access the file because it is being used by another process"), true));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "Text file busy"), false));
	}

	@Test
	void aRefusedScanRelaunchesOnceWhenRecoverySettlesIt() throws Exception {
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan refused = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(refused.refusedByState());
			assertFalse(refused.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
			assertFalse(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan exposed = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(exposed.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, exposed));
			assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		}
	}

	@Test
	void anExposedScanRelaunchesOnlyWhenTheContentMoved() throws Exception {
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(scan.exposed());
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scan));
			settle(storage, cache, REPAIR_NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scan));
		}
	}

	@Test
	void attachingRestoresTheSharedInodeDetachBroke() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path file = storage.activePath("mods/committed.jar");
		Path object = storage.objectFile(HashUtils.getHash(file));
		assertTrue(FileIntegrity.sameInode(file, object));
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertFalse(FileIntegrity.sameInode(file, object));
		storage.setDetached(modpackId, false);
		new ClientGenerationStore(storage).reconcileProjectionOwnership();
		assertTrue(FileIntegrity.sameInode(file, object));
		assertEquals("committed", Files.readString(file, StandardCharsets.UTF_8));
	}

	@Test
	void everyCreatedDirectoryIsForcedInItsParent() throws Exception {
		ClientStorage storage = storage();
		Set<Path> forced = new HashSet<>();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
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

	@Test
	void fallbackAcquisitionsArePinnedBeforeTheyExist() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
			String hash = HashUtils.sha1("player added".getBytes(StandardCharsets.UTF_8));
			boolean[] seen = {false};
			converge(storage, cache, REPAIR_NEW, Map.of(), new ProjectionConvergence.Writes() {
				@Override
				public void acquiring(Set<String> hashes) throws IOException {
					seen[0] = true;
					assertTrue(hashes.contains(hash));
					assertFalse(Files.exists(storage.objectFile(hash)));
					assertTrue(receipt(storage).contains(hash));
				}
			});
			assertTrue(seen[0]);
			assertTrue(Files.exists(storage.objectFile(hash)));
			assertTrue(receipt(storage).contains(hash));
		}
	}

	@Test
	void anOutsideRelinkForgetsTheTreeDigest() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		assertNotNull(ProjectionMarker.read(storage).treeDigest());
		ProjectionMarker.touched(storage);
		assertNull(ProjectionMarker.read(storage).treeDigest());
	}

	@Test
	void caseOnlyRenamesAndShapeChangesRestoreExactlyAtEveryCrash() throws Exception {
		ClientStorage storage = storage();
		Map<String, String> before = Map.of("mods/Sodium.jar", "sodium", "Config/x.toml", "x", "mods/lithium-1.0.jar", "l1", "shaderpacks/pack.zip", "zip");
		Map<String, String> after = Map.of("mods/sodium.jar", "sodium", "config/x.toml", "x", "mods/lithium-1.1.jar", "l2", "shaderpacks/pack.zip/inner.txt", "dir");
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, before);
			assertEquals(before, tree(storage));
			assertTrue(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionMarker.settled(storage, "tx");
			assertEquals(List.of("lithium-1.1.jar", "sodium.jar"), names(storage.activePath("mods")));
			assertTrue(names(storage.activeDirectory()).contains("config"));
			assertEquals(after, tree(storage));
			assertFalse(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).changed());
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
					assertTrue(names(storage.activePath("mods")).contains("Sodium.jar"), "exact case restored at " + at);
					assertEquals(List.of(), repairBackups(storage).keySet().stream().toList());
					continue;
				}
				ProjectionMarker.settled(storage, "tx" + at);
				assertEquals(after, tree(storage));
			}
		}
	}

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
			assertTrue(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca na urządzeniu"), 64 * 1024) == null);
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Proces nie może uzyskać dostępu do pliku, ponieważ jest on używany przez inny proces."), true));
			assertNotNull(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca"), (10L << 30)));
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Locking not supported by this driver"), true));
			StorageConditions.stores = existing -> new StorageConditions.Store(true, 10L << 30);
			assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file.toString(), null, "System plików tylko do odczytu"), 0));
		} finally {
			StorageConditions.stores = real;
		}
	}

	@Test
	void theRelaunchGuardIsKeyedToItsRelaunchAndClearedByAnyBootThatNeedsNone() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		ProjectionMarker state = ProjectionMarker.read(storage);
		ProjectionAvailability.Scan refused = new ProjectionAvailability.Scan(state, true, false, null);
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		assertFalse(ProjectionAvailability.mustRelaunch(storage, null));
		assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		storage.stateFiles().updateRuntime(runtime -> runtime.relaunchedTrees = List.of("digest:other"));
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, new ProjectionAvailability.Scan(state, false, true, null)));
		assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
	}

	@Test
	void theRelaunchGuardRefusesAnAlternatingPair() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			ProjectionAvailability.Scan scannedOld = new ProjectionAvailability.Scan(ProjectionMarker.read(storage), false, true, null);
			settle(storage, cache, REPAIR_NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedOld));
			ProjectionAvailability.Scan scannedNew = new ProjectionAvailability.Scan(ProjectionMarker.read(storage), false, true, null);
			settle(storage, cache, REPAIR_OLD);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedNew));
			settle(storage, cache, REPAIR_NEW);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedOld));
			settle(storage, cache, REPAIR_OLD);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedNew));
		}
	}

	@Test
	void aTransientReadFailureAtScanTimeIsRetried() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		Path state = storage.runtimeFile();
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

	@Test
	void aDetachedPackWithAnIncompleteFallbackStaysRefused() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		new ClientGenerationStore(storage).declareDetached(storage.readActiveState().modpackId);
		Map<String, String> before = Map.of("mods/committed.jar", "committed", "mods/old-1.0.jar", "old one");
		Map<String, String> after = Map.of("mods/committed.jar", "committed", "mods/old-1.1.jar", "old two");
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			String oldOne = rows(storage, Map.of("mods/old-1.0.jar", "old one")).get(0).sha1();
			Files.copy(storage.objectFile(oldOne), storage.activePath("mods/old-1.0.jar"));
			assertEquals(before, tree(storage));
			Path held = storage.activePath("mods/old-1.0.jar");
			assertFalse(converge(storage, cache, after, Map.of(), holding(held::equals)).converged());
			String committed = rows(storage, Map.of("mods/committed.jar", "committed")).get(0).sha1();
			Files.delete(storage.activePath("mods/committed.jar"));
			dropObject(storage, committed);
			assertFalse(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertFalse(tree(storage).containsKey("mods/old-1.1.jar"));
			assertTrue(tree(storage).containsKey("mods/old-1.0.jar"));
			rows(storage, Map.of("mods/committed.jar", "committed"));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(before, tree(storage));
			assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		}
	}

	@Test
	void repairBackupsAreKeptOnceListedAndBounded() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path unknown = storage.activePath("mods/unknown.jar");
		Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		for (int attempt = 0; attempt < 3; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
				assertFalse(new ProjectionConvergence(storage, cache, holding(unknown::equals)).restoreFallback());
			}
		}
		assertEquals(Map.of(), repairBackups(storage));
		for (int attempt = 0; attempt < 2; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
				new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback();
			}
			if (!Files.exists(unknown)) Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
			ProjectionMarker.converging(storage, "again", rows(storage, Map.of("mods/committed.jar", "committed")));
		}
		String unknownHash = HashUtils.sha1("nobody has me".getBytes(StandardCharsets.UTF_8));
		Path expectedRecovered = RecoveredFiles.path(storage, "mods/unknown.jar", unknownHash);
		assertEquals("nobody has me", Files.readString(expectedRecovered, StandardCharsets.UTF_8));
		assertEquals(1, files(storage.recoveredDirectory()).size());
	}

	// ---- helpers ----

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

	private static Map<String, String> repairBackups(ClientStorage storage) throws IOException {
		return files(storage.recoveredDirectory());
	}

	private static List<String> asides(ClientStorage storage) throws IOException {
		try (Stream<Path> entries = Files.list(storage.clientDirectory())) {
			return entries.map(path -> path.getFileName().toString()).filter(name -> name.startsWith("runtime.json.corrupt-")).toList();
		}
	}
}
