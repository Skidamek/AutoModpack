package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;

/** The scan-time storage gate: the mods directory is handed over only from one complete, readable, attached state. */
class ProjectionAvailabilityTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage gateStorage() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("gate-game"), temporaryDirectory.resolve("gate-data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	@Test
	void scanTimeHidesTheModsDirectoryWhenNoActiveStateExists() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNotNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeHandsTheModsDirectoryWhenActiveStateExists() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		storage.writeActiveState(
				new ActivePointer(
						TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")), null));
		assertEquals(
				mods.toAbsolutePath().normalize(),
				ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()).toAbsolutePath().normalize());
		assertNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeFinishesAPendingSwapBeforeHandingOverTheModsDirectory() throws Exception {
		ClientStorage storage = gateStorage();
		byte[] oldBytes = "old".getBytes(StandardCharsets.UTF_8);
		String oldHash = UpdateTestFixtures.store(storage, oldBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(
					new StagedProjection(storage, cache, null)
							.stage(
									ProjectionTestFixtures.rows(storage, Map.of("mods/old.jar", "old")),
									StagedProjection.Hooks.NONE)
							.flipped());
			assertFalse(
					new StagedProjection(storage, cache, null).stage(
							ProjectionTestFixtures.rows(storage, Map.of("mods/new.jar", "new bytes")),
							new StagedProjection.Hooks() {
								@Override
								public void beforeFlip(Path activeDirectory) throws FileSystemException {
									throw new FileSystemException(
											activeDirectory.toString(), null,
											"The process cannot access the file because it is being used by another process");
								}
							}).flipped());
		}
		assertTrue(StagedProjection.hasPending(storage.gameDirectory()));
		Path mods = ProjectionAvailability.loadableModsDirectory(storage.gameDirectory());
		assertNotNull(mods);
		assertTrue(Files.isRegularFile(storage.activePath("mods/new.jar")));
		assertFalse(Files.exists(storage.activePath("mods/old.jar")));
		assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
	}

	@Test
	void theScanDecisionLivesForTheProcessUntilForget() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(
				new ActivePointer(
						TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")), null));
		Files.createDirectories(storage.activePath("mods"));
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
		assertNotNull(scan);
		assertSame(scan, ProjectionAvailability.scan(storage.gameDirectory()));
		ProjectionAvailability.forget(storage.gameDirectory());
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()));
	}

	@Test
	void aScanOfOneGenerationRelaunchesOnceRecoveryAdoptsAnother() throws Exception {
		ClientStorage storage = gateStorage();
		byte[] oldBytes = "old".getBytes(StandardCharsets.UTF_8);
		String oldHash = UpdateTestFixtures.store(storage, oldBytes);
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		storage.writeActiveState(new ActivePointer(installed.document(), installed.selection().intent()));
		Files.createDirectories(storage.activePath("mods"));
		Files.writeString(storage.activePath("mods/old.jar"), "old", StandardCharsets.UTF_8);
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));

		byte[] newBytes = "new".getBytes(StandardCharsets.UTF_8);
		String newHash = UpdateTestFixtures.store(storage, newBytes);
		SelectedModpackTarget next = CommitCrashFixtures.nextTarget(
				storage, installed, "mods/new.jar", newHash, newBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		storage.writeActiveState(new ActivePointer(next.document(), next.selection().intent()));
		assertTrue(ProjectionAvailability.mustRelaunch(storage));
		ProjectionAvailability.forget(storage.gameDirectory());
		assertFalse(ProjectionAvailability.mustRelaunch(storage));
	}

	@Test
	void aRefusedScanRelaunchesOnceTheAdoptedStateIsLoadable() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		ProjectionAvailability.Scan refused = ProjectionAvailability.scan(storage.gameDirectory());
		storage.writeActiveState(
				new ActivePointer(
						TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")), null));
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		// The decision is per boot: once this boot relaunches, the next boot decides from the adopted tree instead.
		ProjectionAvailability.forget(storage.gameDirectory());
		assertFalse(ProjectionAvailability.mustRelaunch(storage));
	}
}
