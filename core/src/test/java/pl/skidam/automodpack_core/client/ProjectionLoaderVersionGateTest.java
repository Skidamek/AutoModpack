package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The preload gate: an active pack built for another game never loads and tells the player once, without losing its pointer. */
class ProjectionLoaderVersionGateTest {
	private static final String PACK = "abc1234";

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private int instances;

	@BeforeEach
	void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		SessionNotices.reset();
	}

	@AfterEach
	void restoreEnvironment() {
		SessionNotices.reset();
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void anIncompatibleActivePackSkipsTheLoadAndPostsOneTranslatedNotice() throws Exception {
		ClientStorage storage = storageWithActive("1.21.1", "fabric", "0.16.0");
		AtomicInteger loads = new AtomicInteger();
		ProjectionLoader loader = new ProjectionLoader(storage, () -> null, request -> loads.incrementAndGet());

		try (LogCapture logs = LogCapture.attach(ProjectionLoader.class)) {
			loader.loadModpack();
			loader.loadSelectedActiveProjection();
			assertTrue(
					logs.messages()
							.stream()
							.anyMatch(message -> message.contains("skipping modpack load for this boot")),
					"the gate logs why this boot runs without the pack");
			assertFalse(
					logs.messages().stream().anyMatch(message -> message.contains("Modpack is already loaded")),
					"the gate returns before the load path");
		}

		assertEquals(0, loads.get());
		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size(), "both entry points share one mismatch notice per boot");
		SessionNotices.Notice notice = notices.get(0);
		assertTrue(notice.translated());
		assertEquals("automodpack.preload.versionMismatch.toast.title", notice.title());
		assertEquals("automodpack.preload.versionMismatch.toast.description", notice.message());
		assertEquals(List.of(PACK, "Minecraft 1.21.1 (fabric)"), notice.args());
		assertTrue(SessionNotices.take().isEmpty(), "the notice is queued once, not once per entry point");
		assertNotNull(storage.readActiveState(), "a skipped boot keeps the active pointer");
		assertTrue(Files.isDirectory(storage.activeDirectory()), "a skipped boot keeps the active projection");
	}

	@Test
	void aCompatibleActivePackStillReachesTheLoadPath() throws Exception {
		ClientStorage storage = storageWithActive("1.20.1", "FABRIC", "9.9.9");
		ProjectionLoader loader = new ProjectionLoader(storage, () -> null, request -> {
			throw new AssertionError("the projection must not load while the game is not prelaunching");
		});

		try (LogCapture logs = LogCapture.attach(ProjectionLoader.class)) {
			loader.loadModpack();
			assertTrue(
					logs.messages().stream().anyMatch(message -> message.contains("Modpack is already loaded")),
					"matching Minecraft and a case-insensitive loader cross the gate; the loader build never gates");
		}
		assertTrue(SessionNotices.take().isEmpty());
	}

	@Test
	void anUpdateAppliedAtLaunchIsToldOnceByTheBootThatLoadsIt() throws Exception {
		ClientStorage storage = storageWithActive("1.20.1", "fabric", "0.16.0");
		ProjectionLoader loader = new ProjectionLoader(storage, () -> null, request -> {});

		loader.loadSelectedActiveProjection();
		assertTrue(SessionNotices.take().isEmpty(), "a boot that updated nothing says nothing");

		LaunchApplyState.recordUnseenApply(storage, PACK, Set.of());
		loader.loadSelectedActiveProjection();
		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size());
		assertEquals("automodpack.preload.updated.toast.title", notices.get(0).title());
		assertEquals(List.of(PACK), notices.get(0).args());

		SessionNotices.reset();
		loader.loadSelectedActiveProjection();
		assertTrue(SessionNotices.take().isEmpty(), "the next boot does not repeat it");
	}

	@Test
	void newOptionalGroupsAreNamedAndStayMarkedUntilTheGroupScreenOpens() throws Exception {
		ClientStorage storage = storageWithActive("1.20.1", "fabric", "0.16.0");
		String group = storage.activePointer().manifest().groups().keySet().iterator().next();

		LaunchApplyState.recordNewGroups(storage, PACK, Set.of(group));
		LaunchApplyState.recordNewGroups(storage, PACK, Set.of("removed-since"));
		LaunchApplyState.recordUnseenApply(storage, PACK, Set.of(group));
		new ProjectionLoader(storage, () -> null, request -> {}).loadSelectedActiveProjection();

		SessionNotices.Notice notice = SessionNotices.take().get(0);
		assertEquals("automodpack.preload.updated.toast.newGroups", notice.message());
		assertEquals(List.of(PACK, storage.activePointer().manifest().displayName(group)), notice.args());
		assertEquals(Set.of(group, "removed-since"), LaunchApplyState.newGroups(storage, PACK));

		LaunchApplyState.markGroupSeen(storage, PACK, group);
		assertEquals(Set.of("removed-since"), LaunchApplyState.newGroups(storage, PACK));

		LaunchApplyState.recordUnseenApply(storage, PACK, Set.of());
		new ProjectionLoader(storage, () -> null, request -> {}).loadSelectedActiveProjection();
		assertEquals("automodpack.preload.updated.toast.description", SessionNotices.take().get(0).message());
	}

	@Test
	void anUpdateThisBootCannotLoadStaysUntold() throws Exception {
		ClientStorage storage = storageWithActive("1.21.1", "fabric", "0.16.0");
		LaunchApplyState.recordUnseenApply(storage, PACK, Set.of());

		new ProjectionLoader(storage, () -> null, request -> {}).loadSelectedActiveProjection();

		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size());
		assertEquals("automodpack.preload.versionMismatch.toast.title", notices.get(0).title());
		assertEquals(Set.of(), LaunchApplyState.takeUnseenApply(storage, PACK));
		assertNull(LaunchApplyState.takeUnseenApply(storage, PACK));
	}

	@Test
	void theRequiredVersionNamesOnlyTheConfiguredAxes() {
		assertEquals(
				"Minecraft 1.21.1 (fabric)",
				ProjectionLoader.formatRequiredVersion(versionManifest("1.21.1", "fabric")));
		assertEquals("Minecraft 1.21.1", ProjectionLoader.formatRequiredVersion(versionManifest("1.21.1", "")));
		assertEquals("fabric", ProjectionLoader.formatRequiredVersion(versionManifest("", "fabric")));
	}

	private ClientStorage storageWithActive(String mcVersion, String loader, String loaderVersion) throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("loader-game-" + instances),
				temporaryDirectory.resolve("loader-data-" + instances));
		instances++;
		SelectedModpackTarget target = TestPacks.generation(
				storage, PACK, loader, loaderVersion, mcVersion, Map.of("config/base.toml", "base"), Set.of(), null,
				TestPacks.CREATED);
		Files.createDirectories(storage.activePath("mods"));
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		return storage;
	}

	private static ModpackJsons.CompleteModpackContentFields versionManifest(String mcVersion, String loader) {
		ModpackJsons.CompleteModpackContentFields manifest = new ModpackJsons.CompleteModpackContentFields();
		manifest.mcVersion = mcVersion;
		manifest.loader = loader;
		return manifest;
	}

	private static final class LogCapture extends AbstractAppender implements AutoCloseable {
		private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();
		private final Logger logger;

		private LogCapture(Logger logger) {
			super("projection-loader-gate-capture", null, null, true, null);
			this.logger = logger;
		}

		static LogCapture attach(Class<?> type) {
			LoggerContext context = (LoggerContext) LogManager.getContext(false);
			Logger logger = context.getLogger(type.getName());
			LogCapture capture = new LogCapture(logger);
			capture.start();
			logger.addAppender(capture);
			return capture;
		}

		@Override
		public void append(LogEvent event) {
			if (event.getLevel().intLevel() <= Level.INFO.intLevel()) {
				messages.add(event.getMessage().getFormattedMessage());
			}
		}

		List<String> messages() {
			return List.copyOf(messages);
		}

		@Override
		public void close() {
			logger.removeAppender(this);
			stop();
		}
	}
}
