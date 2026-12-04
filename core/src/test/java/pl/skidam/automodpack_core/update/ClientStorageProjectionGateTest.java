package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;

class ClientStorageProjectionGateTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void scanTimeHidesTheModsDirectoryWhenNoActiveStateExists() throws Exception {
		ClientStorage storage = storage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);

		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNotNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeHandsTheModsDirectoryWhenActiveStateExists() throws Exception {
		ClientStorage storage = storage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));

		assertEquals(mods.toAbsolutePath().normalize(), ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()).toAbsolutePath().normalize());
		assertNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeRefusesADirtyProjectionAndRecordsTheMarkerItDecidedOn() throws Exception {
		ClientStorage storage = storage();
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
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		Files.writeString(storage.projectionStateFile(), "{not json", StandardCharsets.UTF_8);

		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()).state());
	}

	@Test
	void theScanDecisionLivesForTheProcessUntilForget() throws Exception {
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
		assertNotNull(scan);
		assertSame(scan, ProjectionAvailability.scan(storage.gameDirectory()));
		ProjectionAvailability.forget(storage.gameDirectory());
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()));
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}
}
