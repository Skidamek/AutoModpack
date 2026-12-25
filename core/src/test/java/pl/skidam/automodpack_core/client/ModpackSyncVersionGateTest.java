package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.LogCapture;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The launch ladder refuses an active pack built for another game before any sync or local load runs. */
@ExtendWith(FabricEnvironment.class)
class ModpackSyncVersionGateTest {
	@TempDir
	Path temporaryDirectory;

	private int worlds;

	@BeforeEach
	void installEnvironment() {
		SessionNotices.reset();
	}

	@AfterEach
	void restoreEnvironment() {
		SessionNotices.reset();
	}

	@Test
	void anIncompatibleActivePackSkipsTheLaunchSyncAndLoadForThisBoot() throws Exception {
		ClientStorage storage = activePack("1.21.1", "fabric");
		AtomicInteger loads = new AtomicInteger();

		try (LogCapture logs = LogCapture.attach(ProjectionLoader.class, Level.INFO)) {
			new ModpackSync(storage, request -> loads.incrementAndGet()).launch(false, false);

			assertEquals(
					1,
					logs.messages()
							.stream()
							.filter(message -> message.contains("skipping modpack load for this boot"))
							.count(),
					"the launch gate returns before the local load door runs");
		}

		assertEquals(0, loads.get());
		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size());
		SessionNotices.Notice notice = notices.get(0);
		assertTrue(notice.translated());
		assertEquals("automodpack.preload.versionMismatch.toast.title", notice.title());
		assertEquals("automodpack.preload.versionMismatch.toast.description", notice.message());
		assertEquals(List.of("gatepk1", "Minecraft 1.21.1 (fabric)"), notice.args());
		assertNotNull(storage.readActiveState(), "the active state stays for a later matching launch");
		assertTrue(Files.isDirectory(storage.activeDirectory()));

		new ModpackSync(storage, request -> loads.incrementAndGet()).launch(false, false);
		assertTrue(SessionNotices.take().isEmpty(), "the boot announces the mismatch once");
	}

	@Test
	void aPendingInstallIsNotHeldBackByAnIncompatibleActivePack() throws Exception {
		ClientStorage storage = activePack("1.21.1", "fabric");
		storage.writePendingInstall("gatepk1");

		try (LogCapture syncLogs = LogCapture.attach(ModpackSync.class, Level.INFO);
				LogCapture loadLogs = LogCapture.attach(ProjectionLoader.class, Level.INFO)) {
			new ModpackSync(storage, request -> {}).launch(false, false);

			assertFalse(
					syncLogs.messages()
							.stream()
							.anyMatch(message -> message.contains("skipping launch sync and modpack load")),
					"a freshly switched launcher install must still run");
			assertTrue(
					loadLogs.messages().stream().anyMatch(message -> message.contains("skipping modpack load")),
					"the local load door still refuses the incompatible active projection");
		}

		assertEquals("gatepk1", storage.pendingInstallId());
		assertEquals(1, SessionNotices.take().size());
		assertNotNull(storage.readActiveState());
	}

	@Test
	void aTrustedBootstrapStillRunsWhenTheActivePackDoesNotMatch() throws Exception {
		ClientStorage storage = activePack("1.21.1", "fabric");

		try (LogCapture syncLogs = LogCapture.attach(ModpackSync.class, Level.INFO)) {
			new ModpackSync(storage, request -> {}).launch(true, false);

			assertFalse(
					syncLogs.messages().stream().anyMatch(message -> message.contains("skipping launch sync")),
					"a trusted bootstrap is never held back by the installed pack's version");
		}
	}

	private ClientStorage activePack(String mcVersion, String loader) throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("sync-game-" + worlds), temporaryDirectory.resolve("sync-data-" + worlds));
		worlds++;
		SelectedModpackTarget target = TestPacks.generation(
				storage, "gatepk1", loader, "0.16.0", mcVersion, Map.of("config/base.toml", "base"), Set.of(), null,
				TestPacks.CREATED);
		Files.createDirectories(storage.activePath("mods"));
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		return storage;
	}

}
