package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;

/** The scan-time storage gate: the mods directory is handed over only from one readable, settled, attached state. */
class ProjectionAvailabilityTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage gateStorage() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("gate-game"), temporaryDirectory.resolve("gate-data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	// ---- storage gate ----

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
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		assertEquals(mods.toAbsolutePath().normalize(), ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()).toAbsolutePath().normalize());
		assertNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeRefusesADirtyProjectionAndRecordsTheMarkerItDecidedOn() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("half.jar"), "jar", StandardCharsets.UTF_8);
		ProjectionMarker.converging(storage, "tx", List.of());
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).state().dirty());
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		ProjectionMarker.settled(storage, "tx");
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertFalse(ProjectionAvailability.scan(storage.gameDirectory()).state().dirty());
	}

	@Test
	void anUnreadableProjectionStateRefusesEveryGate() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		Files.writeString(storage.runtimeFile(), "{not json", StandardCharsets.UTF_8);
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()).state());
	}

	@Test
	void theScanDecisionLivesForTheProcessUntilForget() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
		assertNotNull(scan);
		assertSame(scan, ProjectionAvailability.scan(storage.gameDirectory()));
		ProjectionAvailability.forget(storage.gameDirectory());
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()));
	}
}
