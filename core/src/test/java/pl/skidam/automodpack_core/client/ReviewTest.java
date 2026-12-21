package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.DocumentFetch;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;

/**
 * The review gate invariants: a replaced review cannot commit, a started commit refuses a late cancel, a cancel before
 * the gate always restores the screen and closes the transport, a second confirm commits once, and the session itself
 * refuses an unverified jar without the explicit acknowledgement.
 */
class ReviewTest {
	private static final String PACK = "review1";
	private static final String CONFIG = "config/base.toml";
	private static final String JAR = "mods/extra.jar";

	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	private int worlds;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
	}

	@AfterAll
	static void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	@AfterEach
	void awaitSessions() throws Exception {
		ClientScenario.awaitSessions();
	}

	private record World(
			ClientScenario client,
			SelectedModpackTarget target,
			ModpackApply apply,
			PackSession session) {}

	private World world(Map<String, String> files) throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("world" + worlds++));
		SelectedModpackTarget target = client.pack(PACK, files);
		ModpackApply apply = ModpackApply.open(target, client.storage, null, null, null, false, client.loader);
		return new World(client, target, apply, new PackSession(apply));
	}

	private static ModpackApply.Prepared plan(World world) throws Exception {
		return world.apply().planUpdate(InstallKind.FIRST_INSTALL, ExistingMods.NONE, true, false);
	}

	@Test
	void aReplacedReviewCannotCommit() throws Exception {
		World world = world(Map.of(CONFIG, "base"));
		ModpackApply.Prepared first = plan(world);
		ModpackApply.Prepared second = plan(world);
		PackSession.Review stale = world.session().review(first);
		PackSession.Review current = world.session().review(second);
		AtomicInteger commits = new AtomicInteger();

		Object refused = world.session()
				.commit(
						stale, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
						approved -> commits.incrementAndGet());

		assertNull(refused, "a review replaced by another review never commits");
		assertEquals(0, commits.get());
		assertNotNull(
				world.session()
						.commit(
								current, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
								approved -> commits.incrementAndGet()));
		assertEquals(1, commits.get());
		world.session().close();
	}

	@Test
	void cancelAfterCommitStartedIsIgnoredAndLogged() throws Exception {
		World world = world(Map.of(CONFIG, "base"));
		PackSession.Review review = world.session().review(plan(world));
		AtomicBoolean cancelledInsideCommit = new AtomicBoolean();

		try (LogCapture logs = LogCapture.attach(PackSession.class)) {
			Boolean committed = world.session()
					.commit(review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT, approved -> {
						assertEquals(PackSession.CancelOutcome.IGNORED, world.session().cancel());
						cancelledInsideCommit.set(true);
						return Boolean.TRUE;
					});

			assertTrue(committed);
			assertTrue(cancelledInsideCommit.get());
			assertTrue(world.session().isStarted());
			assertTrue(
					logs.messages()
							.stream()
							.anyMatch(
									message -> message.contains(
											"Ignoring modpack update cancellation because the commit already began")),
					"the refused cancel is logged: " + logs.messages());
		}
		world.session().close();
	}

	@Test
	void aSecondConfirmCommitsOnce() throws Exception {
		World world = world(Map.of(CONFIG, "base"));
		PackSession.Review review = world.session().review(plan(world));
		AtomicInteger commits = new AtomicInteger();

		Integer first = world.session()
				.commit(
						review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
						approved -> commits.incrementAndGet());
		Integer second = world.session()
				.commit(
						review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
						approved -> commits.incrementAndGet());

		assertNotNull(first);
		assertNull(second, "a second confirm click is refused");
		assertEquals(1, commits.get(), "the action runs exactly once");
		world.session().close();
	}

	@Test
	void unverifiedJarsNeedTheExplicitConfirmation() throws Exception {
		World world = world(Map.of(JAR, "jar bytes"));
		PackSession.Review review = world.session().review(plan(world));
		AtomicInteger commits = new AtomicInteger();

		assertThrows(
				IllegalStateException.class,
				() -> world.session()
						.commit(
								review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT,
								approved -> commits.incrementAndGet()),
				"the session refuses an unverified jar without the explicit confirmation");
		assertEquals(0, commits.get());
		assertNotNull(
				world.session()
						.commit(
								review, null, ModpackApply.Consent.APPROVE, PackSession.Confirmation.ACCEPT_UNVERIFIED,
								approved -> commits.incrementAndGet()));
		assertEquals(1, commits.get());
		world.session().close();
	}

	@Test
	void cancellingBeforeTheCommitGateRestoresTheScreenAndClosesTheTransport() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("cancel-game"), temporaryDirectory.resolve("cancel-data"));
		SelectedModpackTarget target = TestPacks
				.generation(storage, PACK, Map.of(CONFIG, "base"), Set.of(), null, TestPacks.CREATED);
		PlanningGateLoader loader = new PlanningGateLoader();
		RecordingTransport transport = new RecordingTransport();
		RecordingScreens screens = new RecordingScreens();
		ScreenManager.install(screens);

		try {
			ModpackUpdater updater = new ModpackUpdater(
					storage, loader, target, ModpackUpdater.Source.live(connection(), transport));
			updater.beginFirstInstallReview();
			updater.startConfirmedUpdate();
			assertTrue(
					loader.planning.await(30, TimeUnit.SECONDS),
					"the confirmed review blocks inside planning before the commit gate");

			updater.cancelFromPlayer();
			loader.release.countDown();

			await(() -> screens.last == RecordingScreens.Kind.RESTORE);
			assertFalse(screens.waitOpen, "the cancelled flow leaves the waiting screen");
			assertTrue(transport.closed, "the cancelled flow releases its transport");
		} finally {
			ScreenManager.install(new ScreenService() {
			});
		}
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		InetSocketAddress address = InetSocketAddress.createUnresolved("127.0.0.1", 25565);
		return new ConnectionJsons.ConnectionInfo(address, address, ModpackConnectionMode.HTTP, null);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(20);
		}
		fail("condition did not become true in time");
	}

	/** Records the one screen transition the cancel test needs. */
	private static final class RecordingScreens implements ScreenService {
		enum Kind {
			WAITING, WELCOME, PREVIEW, RESTORE
		}

		volatile Kind last;
		volatile boolean waitOpen;

		@Override
		public void waiting(Runnable onCancel) {
			last = Kind.WAITING;
			waitOpen = true;
		}

		@Override
		public void welcome(ReviewPayload payload) {
			last = Kind.WELCOME;
			waitOpen = false;
		}

		@Override
		public void restore() {
			last = Kind.RESTORE;
			waitOpen = false;
		}
	}

	/** Keeps the first-install planning blocked so the test can cancel between confirmation and the commit gate. */
	private static final class PlanningGateLoader implements ModpackLoaderService {
		final CountDownLatch planning = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);

		@Override
		public void loadModpack(ModpackLoadRequest request) {}

		@Override
		public Set<String> forceCopyServices() {
			planning.countDown();
			try {
				release.await();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			return Set.of();
		}
	}

	/** Never reached: every object the plan needs is already in the local store. */
	private static final class RecordingTransport implements PackTransport {
		private volatile boolean closed;

		@Override
		public CompletableFuture<Path> downloadObject(
				byte[] sha1Hex,
				Path destination,
				long fileSize,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the review test"));
		}

		@Override
		public CompletableFuture<Path> downloadSmallObject(
				byte[] sha1Hex,
				Path destination,
				long maxBytes,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the review test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				IntConsumer progress) {
			return CompletableFuture.failedFuture(new IOException("No wire in the review test"));
		}

		@Override
		public CompletableFuture<DocumentFetch> downloadDocument(
				byte[] key,
				Path destination,
				PackTransport.DocumentConditional conditional,
				OutputStream tap) {
			return CompletableFuture.failedFuture(new IOException("No wire in the review test"));
		}

		@Override
		public String windowSummary() {
			return "";
		}

		@Override
		public void abortTransfers() {}

		@Override
		public void close() {
			closed = true;
		}
	}

	/** Captures the gate logger's lines so the refused cancel proves its own log line. */
	private static final class LogCapture extends AbstractAppender implements AutoCloseable {
		private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();
		private final Logger logger;

		private LogCapture(Logger logger) {
			super("review-gate-capture", null, null, true, null);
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
