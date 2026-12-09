package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.ModpackJsons;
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
	void aCleanBootExposesTheProjectionWithoutCreatingTheMutationLock() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("clean.jar"), "jar", StandardCharsets.UTF_8);
		storage.writeActiveState(
				new ActivePointer(
						TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")), null));
		Files.deleteIfExists(storage.mutationLockFile());

		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertFalse(
				Files.exists(storage.mutationLockFile()),
				"a clean boot with no pending transaction must not open or create mutation.lock");
	}

	@Test
	void scanTimeRefusesTheActiveProjectionWhileATransactionIsPending() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("old.jar"), "jar", StandardCharsets.UTF_8);
		storage.writeActiveState(
				new ActivePointer(
						TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")), null));
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);

		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertEquals(
				"an update transaction is still pending",
				ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertEquals("an update transaction is still pending", ProjectionAvailability.loadRefusal(storage).reason());
		assertFalse(ProjectionAvailability.mustRelaunch(storage), "a pending transaction never relaunches on its own");

		Files.delete(storage.transactionFile());
		ProjectionAvailability.forget(storage.gameDirectory());
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNull(ProjectionAvailability.loadRefusal(storage).reason());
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

	@Test
	void theVersionGateOnlyComparesTheFatalAxes() {
		ModpackJsons.CompleteModpackContentFields manifest = versionManifest("1.21.1", "fabric", "0.16.0");
		assertTrue(ProjectionAvailability.isVersionCompatible(manifest, "1.21.1", "fabric"));
		assertTrue(ProjectionAvailability.isVersionCompatible(manifest, "1.21.1", "Fabric"));
		assertFalse(ProjectionAvailability.isVersionCompatible(manifest, "1.21.2", "fabric"));
		assertFalse(ProjectionAvailability.isVersionCompatible(manifest, "1.21.1", "neoforge"));

		// The loader build never gates: a different loaderVersion still loads.
		ModpackJsons.CompleteModpackContentFields newerLoaderBuild = versionManifest("1.21.1", "fabric", "9.9.9");
		assertTrue(ProjectionAvailability.isVersionCompatible(newerLoaderBuild, "1.21.1", "fabric"));

		// A version-agnostic pack (files-only, both axes blank) loads anywhere.
		assertTrue(ProjectionAvailability.isVersionCompatible(null, "1.21.1", "fabric"));
		assertTrue(ProjectionAvailability.isVersionCompatible(versionManifest("", "", ""), "1.21.1", "fabric"));
		assertTrue(ProjectionAvailability.isVersionCompatible(versionManifest(" ", null, ""), "1.21.1", "neoforge"));

		// Only the named axis is checked.
		assertTrue(ProjectionAvailability.isVersionCompatible(versionManifest("1.21.1", "", ""), "1.21.1", "neoforge"));
		assertFalse(ProjectionAvailability.isVersionCompatible(versionManifest("1.21.1", "", ""), "1.21.2", "fabric"));
		assertTrue(ProjectionAvailability.isVersionCompatible(versionManifest("", "fabric", ""), "1.20.1", "FABRIC"));
		assertFalse(
				ProjectionAvailability.isVersionCompatible(versionManifest("", "fabric", ""), "1.20.1", "neoforge"));
	}

	@Test
	void aVersionIncompatibleActiveStateIsNotExposedAndDoesNotRelaunch() throws Exception {
		ClientStorage storage = gateStorage();
		SelectedModpackTarget target = TestPacks.generation(
				storage, "gatepk1", "fabric", "0.16.0", "1.21.1", Map.of("config/pack.txt", "pack-file"), Set.of(),
				null, TestPacks.CREATED);
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));

		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory(), "1.20.1", "fabric"));
		assertFalse(ProjectionAvailability.mustRelaunch(storage), "a skipped load never needs a relaunch");
		assertTrue(ProjectionAvailability.loaderApiWithholding(storage.gameDirectory()).none());
		assertNotNull(storage.readActiveState(), "the active pointer stays untouched for a later matching launch");

		ProjectionAvailability.forget(storage.gameDirectory());
		assertEquals(
				mods.toAbsolutePath().normalize(),
				ProjectionAvailability.loadableModsDirectory(storage.gameDirectory(), "1.21.1", "FABRIC")
						.toAbsolutePath()
						.normalize());
	}

	private static ModpackJsons.CompleteModpackContentFields versionManifest(
			String mcVersion,
			String loader,
			String loaderVersion) {
		ModpackJsons.CompleteModpackContentFields manifest = new ModpackJsons.CompleteModpackContentFields();
		manifest.mcVersion = mcVersion;
		manifest.loader = loader;
		manifest.loaderVersion = loaderVersion;
		return manifest;
	}
}
