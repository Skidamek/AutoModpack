package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Drives the review state machine through the same payload/actions surface a screen uses, on the engine's own review
 * instance. The decline-and-detach persistence needs a prepared plan and stays with the e2e scenarios.
 */
class ReviewSessionTest {
	@TempDir
	Path temporaryDirectory;

	private RecordingScreens screens;

	@BeforeEach
	void installScreens() {
		screens = new RecordingScreens();
		ScreenManager.install(screens);
	}

	@AfterEach
	void resetScreens() {
		ScreenManager.install(new ScreenService() {
		});
	}

	@Test
	void welcomeOpensTheReviewAndConfirmDrainsToCancelledWhenPreparationCannotRun() throws Exception {
		Harness harness = harness(false);

		harness.review().beginFirstInstallReview();

		assertTrue(harness.actions().reviewActive().getAsBoolean());
		assertFalse(harness.actions().reviewClosed().getAsBoolean());
		assertEquals(InstallKind.FIRST_INSTALL, harness.review().installKind());

		harness.actions().startConfirmedUpdate().run();

		// The drain cannot prepare anything without a live connection, so it closes the engine and the review lands closed.
		awaitTrue(() -> harness.actions().reviewClosed().getAsBoolean());
		assertFalse(harness.actions().reviewActive().getAsBoolean());
		assertFalse(screens.waitOpen);
		assertNotEquals(RecordingScreens.Kind.WAITING, screens.last);
	}

	@Test
	void firstInstallConfirmationReachesPreparationInsteadOfBeingRejected() throws Exception {
		Harness harness = harness(false, true);

		harness.review().beginFirstInstallReview();
		harness.actions().startConfirmedUpdate().run();

		// The approved first-install review passes the decision guard and fails at the missing transfer session, not at the guard.
		awaitTrue(() -> screens.last == RecordingScreens.Kind.FAILURE);
		assertTrue(harness.actions().reviewClosed().getAsBoolean());
	}

	@Test
	void playerCancelDuringFirstInstallLookupAbortsInsteadOfOpeningTheWarningWelcome() throws Exception {
		Harness harness = harness(false);

		harness.review().cancelFromPlayer();
		assertThrows(InterruptedException.class, () -> harness.review().beginFirstInstallReview());

		assertNull(screens.last);
		assertFalse(harness.actions().reviewActive().getAsBoolean());
	}

	@Test
	void cancelConfirmationFromWaitingMarksTheReviewClosedAndClosesTheEngine() throws Exception {
		Harness harness = harness(false);

		harness.review().beginFirstInstallReview();
		harness.actions().cancelConfirmation().run();

		assertTrue(harness.actions().reviewClosed().getAsBoolean());
		assertFalse(screens.waitOpen);
	}

	@Test
	void playerCancelDuringTheWelcomeEndsTheReviewInsteadOfReopeningIt() throws Exception {
		Harness harness = harness(false);

		harness.review().beginFirstInstallReview();
		assertTrue(harness.actions().reviewActive().getAsBoolean());

		harness.actions().cancelFromPlayer().run();

		assertTrue(harness.actions().reviewClosed().getAsBoolean());
		assertFalse(harness.actions().reviewActive().getAsBoolean());
		assertEquals(RecordingScreens.Kind.RESTORE, screens.last);

		// A stale confirm click cannot start a cancelled review, and nothing reopens it.
		harness.actions().startConfirmedUpdate().run();
		assertFalse(screens.waitOpen);
		assertNotEquals(RecordingScreens.Kind.WAITING, screens.last);
		assertNotEquals(RecordingScreens.Kind.WELCOME, screens.last);
	}

	@Test
	void closingTheEngineSettlesAnOpenWait() throws Exception {
		Harness harness = harness(false);
		harness.review().beginFirstInstallReview();
		ScreenManager.waiting(harness.actions()::cancelFromPlayer);
		assertTrue(screens.waitOpen);

		harness.updater().close();

		assertFalse(screens.waitOpen);
		assertEquals(RecordingScreens.Kind.RESTORE, screens.last);
	}

	@Test
	void cleanupConsentFollowsTheReviewState() throws Exception {
		Harness harness = harness(true);

		// The consent checkbox is inert before the review is open.
		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertTrue(harness.review().existingMods().archived().isEmpty());

		harness.review().beginFirstInstallReview();
		assertEquals(1, harness.review().existingMods().archived().size());
		assertFalse(harness.review().existingMods().keepExisting());
		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertEquals(1, harness.review().existingMods().archived().size());
		assertFalse(harness.review().existingMods().keepExisting());

		harness.actions().setFirstInstallLocalModCleanup().accept(false);
		assertTrue(harness.review().existingMods().archived().isEmpty());
		assertTrue(harness.review().existingMods().keepExisting());

		harness.actions().cancelConfirmation().run();
		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertTrue(harness.review().existingMods().archived().isEmpty());
	}

	@Test
	void firstInstallKeepExistingAndLaunchConsentSurviveReselect() throws Exception {
		Harness harness = harness(true);
		harness.review().beginFirstInstallReview();
		assertFalse(screens.lastWelcome.keepExistingMods());
		assertFalse(screens.lastWelcome.launchWritesUnverified());

		harness.actions().setFirstInstallLocalModCleanup().accept(false);
		harness.actions().setLaunchWritesUnverified().accept(true);
		harness.actions().reselectAndPreview().accept(SelectionIntent.ofEnabled(Set.of("main")));

		assertEquals(RecordingScreens.Kind.WELCOME, screens.last);
		assertTrue(screens.lastWelcome.keepExistingMods());
		assertTrue(screens.lastWelcome.launchWritesUnverified());
		assertTrue(harness.review().existingMods().keepExisting());
		assertTrue(harness.review().existingMods().archived().isEmpty());
	}

	@Test
	void launchConsentIsStagedUntilAnApplyCommits() throws Exception {
		Harness harness = harness(false);
		String modpackId = harness.updater().apply().target().manifest().modpackId();

		harness.actions().setLaunchWritesUnverified().accept(true);
		assertFalse(LaunchApplyState.allowsUnverifiedLaunchWrites(harness.storage(), modpackId), "an unconfirmed tick is not consent");
		assertEquals(Boolean.TRUE, harness.review().stagedLaunchConsent());

		harness.review().resetLaunchConsent();
		assertNull(harness.review().stagedLaunchConsent(), "a cancelled preview's tick never reaches the next commit");
	}

	@Test
	void anUntouchedLaunchConsentStaysUnset() throws Exception {
		Harness harness = harness(false);

		assertNull(harness.review().stagedLaunchConsent());
		harness.actions().setLaunchWritesUnverified().accept(false);
		assertEquals(Boolean.FALSE, harness.review().stagedLaunchConsent());
		harness.review().resetLaunchConsent();
		assertNull(harness.review().stagedLaunchConsent());
	}

	@Test
	void unverifiedJarGateOnlyAppliesWhenTheFlowCarriesNoLaunchConsent() {
		assertTrue(payload(true, false).requiresUnverifiedGate());
		assertFalse(payload(true, true).requiresUnverifiedGate());
		assertFalse(payload(false, false).requiresUnverifiedGate());
	}

	private static PreviewPayload payload(boolean writesUnverifiedJar, boolean launchWritesUnverified) {
		return new PreviewPayload(null, "", "", writesUnverifiedJar ? 1 : 0, null, List.of(), null, launchWritesUnverified, Set.of(), null, () -> {}, () -> {});
	}

	private record Harness(ModpackUpdater updater, ReviewSession review, ReviewConsent actions, ClientStorage storage) {}

	/** Records the screen seam so a wait episode cannot silently outlive the engine in these tests. */
	private static final class RecordingScreens implements ScreenService {
		enum Kind {
			WAITING, WELCOME, PREVIEW, FAILURE, RESTORE, DOWNLOAD
		}

		volatile Kind last;
		volatile boolean waitOpen;
		volatile ReviewPayload lastWelcome;

		@Override
		public void waiting(Runnable onCancel) {
			show(Kind.WAITING);
			waitOpen = true;
		}

		@Override
		public void welcome(ReviewPayload payload) {
			lastWelcome = payload;
			show(Kind.WELCOME);
			waitOpen = false;
		}

		@Override
		public boolean preview(PreviewPayload payload) {
			show(Kind.PREVIEW);
			waitOpen = false;
			return true;
		}

		@Override
		public void failure(FailureRequest request) {
			show(Kind.FAILURE);
			waitOpen = false;
		}

		@Override
		public void restore() {
			show(Kind.RESTORE);
			waitOpen = false;
		}

		@Override
		public void download(DownloadView download, String modpackName, Runnable onCancel) {
			show(Kind.DOWNLOAD);
			waitOpen = true;
		}

		private void show(Kind kind) {
			last = kind;
		}
	}

	/** One engine on empty storage, with an optional leftover file in the loader-visible mods directory for the consent scan. */
	private Harness harness(boolean leftoverMod) throws Exception {
		return harness(leftoverMod, false);
	}

	/** A live connection without a transport proves the flow passed the review decision and failed in engine preparation. */
	private Harness harness(boolean leftoverMod, boolean liveConnection) throws Exception {
		// The plan builder rejects a missing loader; tests have no Preload, so a no-op loader stands in for the real one.
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(new ModpackLoaderService() {
				@Override
				public void loadModpack(ModpackLoadRequest request) {}
			});
		}
		TestEnvironment.swap("fabric", "test", "test", "test");
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game" + System.nanoTime()), temporaryDirectory.resolve("data" + System.nanoTime()));
		if (leftoverMod) {
			Files.createDirectories(storage.modsDirectory());
			Files.writeString(storage.modsDirectory().resolve("leftover.jar"), "not a real mod jar");
		}
		GroupManifest manifest = TestPacks.manifest("test pack", "config/a.txt", "hello");
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(TestPacks.head(manifest), ClientPlatform.LINUX);
		ConnectionJsons.ConnectionInfo connection = liveConnection
				? new ConnectionJsons.ConnectionInfo(InetSocketAddress.createUnresolved("127.0.0.1", 25565), InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null)
				: null;
		ModpackUpdater updater = new ModpackUpdater(storage, TestEnvironment.noopLoader(), target, connection == null ? ModpackUpdater.Source.offline() : ModpackUpdater.Source.live(connection, null, null));
		return new Harness(updater, updater.reviewSession(), updater.reviewConsent(), storage);
	}

	private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 5_000;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(20);
		}
		fail("condition did not become true in time");
	}
}
