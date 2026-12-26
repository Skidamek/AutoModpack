package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoadRequest;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.ProjectionAvailability;
import pl.skidam.automodpack_core.update.ProjectionOwnership;
import pl.skidam.automodpack_core.update.StateRestore;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.update.Timeline;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.utils.HashUtils;

/** A pack loaded only while the player is on its server, through the real join, commit, leave and boot. */
@ExtendWith(FabricEnvironment.class)
class PackVisitTest {
	private static final String SERVER_PACK = "visited";
	private static final String OTHER_PACK = "another";
	private static final String OWN_PACK = "ownpack";
	private static final String CONFIG = "config/shared.toml";
	private static final String SERVICE = "META-INF/services/net.neoforged.neoforgespi.locating.IModFileCandidateLocator";

	@TempDir
	Path temporaryDirectory;

	private ClientScenario client;
	private ClientStorage storage;
	private ModpackLoaderService loader;
	private Screens screens;
	private LiveMods live;

	@BeforeEach
	void setUp() throws Exception {
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		client = ClientScenario.open(temporaryDirectory.resolve("world"));
		storage = client.storage;
		loader = client.loader;
		loadPacksOnlyOnTheirServer(true);
		screens = new Screens();
		ScreenManager.install(screens);
		live = new LiveMods();
		LoaderServices.installLiveMods(live);
		LoaderServices.setLiveReloaders(List.of());
		SessionUpdateState.reset();
		SessionNotices.reset();
		RunningMods.reset();
		RunningMods.booted(List.of());
		PackVisits.reset();
	}

	@AfterEach
	void tearDown() throws Exception {
		ClientScenario.awaitSessions();
		ScreenManager.install(new ScreenService() {
		});
		LoaderServices.installLiveMods(null);
		RunningMods.reset();
		PackVisits.reset();
		SessionNotices.reset();
	}

	@Test
	void theGameIsAsItWasOnceThePlayerLeaves() throws Exception {
		client.write(CONFIG, "mine").write("options.txt", "fov:1.0\n");
		Map<String, String> before = client.tree();

		assertEquals(JoinOutcome.CONTINUE, join(pack(SERVER_PACK, "theirs", null, "zoomify")));

		assertEquals("theirs", client.read(CONFIG));
		assertEquals(1, live.jars.size());
		assertFalse(screens.restart, "the player goes straight into the world");
		assertFalse(SessionUpdateState.hasAppliedContentNotLoaded());
		client.write("screenshots/base.txt", "taken there");
		client.write("config/added.toml", "added there");

		leave();

		Map<String, String> after = new TreeMap<>(before);
		after.put("screenshots/base.txt", "taken there");
		after.put("config/added.toml", "added there");
		assertEquals(after, client.tree());
		assertEquals(List.of("zoomify"), live.off);
		assertNull(storage.activePointer());
		assertNull(storage.openVisit());
		assertFalse(screens.restart || screens.completed, "leaving takes no screen");
	}

	@Test
	void theExactVersionThatWasActiveBeforeComesBack() throws Exception {
		SelectedModpackTarget old = install(pack(OWN_PACK, "own 1", null, "jade"));
		pack(OWN_PACK, "own 2", old, "jade");
		assertEquals(JoinOutcome.CONTINUE, join(pack(SERVER_PACK, "theirs", null, "zoomify")));
		assertEquals(SERVER_PACK, storage.activeModpackId());

		leave();

		assertEquals(OWN_PACK, storage.activeModpackId());
		assertEquals(old.document().contentToken(), storage.activePointer().contentToken());
		assertEquals("own 1", client.read(CONFIG));
		assertFalse(storage.isDetached(OWN_PACK));
	}

	@Test
	void aPackThatDidNotFollowItsServerComesBackThatWay() throws Exception {
		install(pack(OWN_PACK, "own", null, "jade"));
		new ProjectionOwnership(storage).declareDetached(OWN_PACK);

		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		assertFalse(storage.isDetached(SERVER_PACK));
		leave();

		assertTrue(storage.isDetached(OWN_PACK));
	}

	@Test
	void comingBackAsksOnlyWhenThePackChanged() throws Exception {
		SelectedModpackTarget first = pack(SERVER_PACK, "theirs", null, "zoomify");
		join(first);
		leave();
		screens.reviews = 0;
		// The first join acknowledged the test's unlisted jars; this is the stored form of that answer.
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, SERVER_PACK, true);

		assertEquals(JoinOutcome.CONTINUE, join(first));
		assertEquals(0, screens.reviews, "the same version needs no second review");
		assertEquals(SERVER_PACK, storage.activeModpackId());
		leave();
		assertNull(storage.activePointer());

		assertEquals(JoinOutcome.CONTINUE, join(pack(SERVER_PACK, "theirs, newer", first, "zoomify")));
		assertEquals(1, screens.reviews);
	}

	@Test
	void comingBackFromAnotherPackIsJustAsQuiet() throws Exception {
		install(pack(OWN_PACK, "own", null, "jade"));
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify");
		join(theirs);
		leave();
		screens.reviews = 0;
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, SERVER_PACK, true);

		assertEquals(JoinOutcome.CONTINUE, join(theirs));
		assertEquals(0, screens.reviews);
		leave();
		assertEquals(OWN_PACK, storage.activeModpackId());
	}

	@Test
	void anUntrustedJarIsAskedAboutAgain() throws Exception {
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify");
		join(theirs);
		leave();
		screens.reviews = 0;

		join(theirs);

		assertEquals(1, screens.reviews);
	}

	@Test
	void comingBackAsksWhenThePackNowNeedsARestart() throws Exception {
		install(pack(OWN_PACK, "own", null, "jade"));
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify", modJar("zoomify", SERVICE));
		assertEquals(JoinOutcome.CONTINUE, join(theirs));
		leave();
		screens.reviews = 0;
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, SERVER_PACK, true);
		// A loader update that reads this service from the mods folder only, which a plan learns from the jar itself.
		loader = new ModpackLoaderService() {
			@Override
			public void loadModpack(ModpackLoadRequest request) {}

			@Override
			public Set<String> forceCopyServices() {
				return Set.of(SERVICE);
			}
		};

		assertEquals(JoinOutcome.UPDATE_REQUIRED, join(theirs));

		assertEquals(1, screens.reviews);
		assertTrue(client.exists("mods/zoomify.jar"));
	}

	@Test
	void aRefusedLoadIsTodaysRestartAndNoVisit() throws Exception {
		live.refusal = "Zoomify adds blocks.";

		assertEquals(JoinOutcome.UPDATE_REQUIRED, join(pack(SERVER_PACK, "theirs", null, "zoomify")));

		assertTrue(screens.restart);
		assertNull(storage.openVisit());
		leave();
		assertEquals(SERVER_PACK, storage.activeModpackId(), "the restart starts into the pack");
	}

	@Test
	void aLoadThatFailsHalfWayIsNoVisit() throws Exception {
		live.breaks = true;

		assertEquals(JoinOutcome.UPDATE_REQUIRED, join(pack(SERVER_PACK, "theirs", null, "zoomify")));

		assertTrue(screens.restart);
		assertNull(storage.openVisit());
	}

	@Test
	void aPackTheGameCannotUnloadStaysWholeUntilTheNextLaunch() throws Exception {
		client.write(CONFIG, "mine");
		Map<String, String> before = client.tree();
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		Map<String, String> during = client.tree();
		live.refusal = "Zoomify adds blocks.";

		leave();

		assertEquals(during, client.tree(), "all or nothing");
		assertEquals(SERVER_PACK, storage.activeModpackId());
		assertEquals("automodpack.visit.stays.title", SessionNotices.take().get(0).title());

		assertNull(
				ProjectionAvailability.loadableModsDirectory(storage.gameDirectory(), "1.20.1", "fabric"),
				"a loader that scans before preload is not handed the pack that is about to go");
		launch();
		assertEquals(before, client.tree());
		assertNull(storage.activePointer());
		assertNull(storage.openVisit());
	}

	@Test
	void theNextLaunchBringsBackThePackThatWasActive() throws Exception {
		install(pack(OWN_PACK, "own", null, "jade"));
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));

		launch();

		assertEquals(OWN_PACK, storage.activeModpackId());
		assertEquals("own", client.read(CONFIG));
		assertTrue(Files.isRegularFile(storage.activePath("mods/jade.jar")));
	}

	@Test
	void aVisitToAnotherServerStillLeadsHome() throws Exception {
		install(pack(OWN_PACK, "own", null, "jade"));
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		live.refusal = "Zoomify adds blocks.";
		leave();
		live.refusal = "";

		join(pack(OTHER_PACK, "others", null, "sodium"));
		assertEquals(OTHER_PACK, storage.activeModpackId());
		leave();

		assertEquals(OWN_PACK, storage.activeModpackId());
	}

	@Test
	void aJoinCutShortKeepsThePackForTheNextTry() throws Exception {
		CompletableFuture<JoinOutcome> stillJoining = new CompletableFuture<>();
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		PackVisits.join(() -> stillJoining);

		leave();
		assertEquals(SERVER_PACK, storage.activeModpackId());

		stillJoining.complete(JoinOutcome.CONTINUE);
		leave();
		assertNull(storage.activePointer());
	}

	@Test
	void aConnectionLostWhileTheJoinIsStillStartingKeepsThePack() throws Exception {
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));

		PackVisits.join(() -> {
			PackVisits.left(CompletableFuture.completedFuture(null), () -> storage, client.loader, () -> {});
			return CompletableFuture.completedFuture(JoinOutcome.CONTINUE);
		});
		PackVisits.awaitLeave();
		assertEquals(SERVER_PACK, storage.activeModpackId());
	}

	@Test
	void switchingPacksByHandEndsTheVisit() throws Exception {
		SelectedModpackTarget own = install(pack(OWN_PACK, "own", null, "jade"));
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify");
		join(theirs);

		install(own);
		leave();
		assertEquals(OWN_PACK, storage.activeModpackId());

		install(theirs);
		leave();
		assertEquals(SERVER_PACK, storage.activeModpackId(), "the player chose it, so it stays");
	}

	@Test
	void turningTheSettingOffKeepsThePack() throws Exception {
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		loadPacksOnlyOnTheirServer(false);

		leave();
		assertEquals(SERVER_PACK, storage.activeModpackId());
		loadPacksOnlyOnTheirServer(true);
		leave();
		assertEquals(SERVER_PACK, storage.activeModpackId(), "the pack is the player's active one now");
	}

	@Test
	void withoutTheSettingAJoinIsAsBefore() throws Exception {
		loadPacksOnlyOnTheirServer(false);

		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		leave();

		assertEquals(SERVER_PACK, storage.activeModpackId());
	}

	@Test
	void forgettingTheTimelineDuringAVisitKeepsTheWayBack() throws Exception {
		client.write(CONFIG, "mine");
		SelectedModpackTarget old = install(pack(OWN_PACK, "own 1", null, "jade"));
		for (int version = 2; version < 9; version++) old = pack(OWN_PACK, "own " + version, old, "jade");
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));

		StorageCleanUp.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		StorageCleanUp.cleanUp(storage, new CleanUpChoice(Timeline.points(storage).get(0).event().seq(), Set.of()));
		leave();

		assertEquals(OWN_PACK, storage.activeModpackId());
		assertEquals("own 1", client.read(CONFIG));
		client.deactivate();
		assertEquals("mine", client.read(CONFIG));
	}

	@Test
	void aPreviousPackThePlayerRemovedMeanwhileLeavesNone() throws Exception {
		client.write(CONFIG, "mine");
		install(pack(OWN_PACK, "own", null, "jade"));
		join(pack(SERVER_PACK, "theirs", null, "zoomify"));
		storage.selections().remove(OWN_PACK);

		leave();

		assertNull(storage.activePointer());
		assertEquals("mine", client.read(CONFIG));
	}

	@Test
	void modsThePlayerKeptStayQuietUntilThereIsANewOne() throws Exception {
		ownMod("hotwire");
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify");
		join(theirs);
		leave();
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, SERVER_PACK, true);
		screens.reviews = 0;

		join(theirs);
		leave();
		assertEquals(0, screens.reviews, "it ran beside the pack before");

		ownMod("sodium");
		join(theirs);
		assertEquals(1, screens.reviews);
		assertEquals(List.of("mods/hotwire.jar", "mods/sodium.jar"), screens.ownMods);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void modsAnUndoneInstallGaveBackAreAskedAboutAgain(boolean onlyOnTheirServer) throws Exception {
		loadPacksOnlyOnTheirServer(onlyOnTheirServer);
		SelectedModpackTarget theirs = installOverOwnMod();
		client.restore(1);
		assertTrue(client.exists("mods/own.jar"), "going back brings the player's mods back");
		assertNull(storage.activePointer());
		launch();

		join(theirs);

		assertAskedAboutOwnMod();
	}

	@ParameterizedTest
	@CsvSource({"false, false", "false, true", "true, false", "true, true"})
	void modsAHeldUndoAlreadyGaveBackAreAskedAboutAgain(boolean packJarHeld, boolean serverMovedOn) throws Exception {
		loadPacksOnlyOnTheirServer(false);
		SelectedModpackTarget theirs = installOverOwnMod();
		holdUndo(packJarHeld ? storage.activePath("mods/zoomify.jar") : storage.gamePath(CONFIG));

		join(serverMovedOn ? pack(SERVER_PACK, "newer", theirs, "zoomify") : theirs);

		assertAskedAboutOwnMod();
	}

	@Test
	void theMoveBoxIsTickedOnlyForModsThisPackAlreadyMoved() throws Exception {
		loadPacksOnlyOnTheirServer(false);
		SelectedModpackTarget theirs = installOverOwnMod();
		client.restore(1);
		launch();
		join(theirs);
		assertTrue(screens.moveTicked, "the player moved it for this pack before");

		client.restore(1);
		launch();
		ownMod("sodium");
		join(theirs);
		assertEquals(List.of("mods/own.jar", "mods/sodium.jar"), screens.ownMods);
		assertFalse(screens.moveTicked, "sodium is new");
	}

	@Test
	void theMoveBoxFollowsThePlayersLastAnswer() throws Exception {
		loadPacksOnlyOnTheirServer(false);
		SelectedModpackTarget theirs = installOverOwnMod();
		client.restore(1);
		launch();
		screens.movesOwnMods = false;
		join(theirs);
		assertTrue(client.exists("mods/own.jar"));

		client.restore(1);
		launch();
		join(theirs);
		assertFalse(screens.moveTicked, "the player kept it last time");
	}

	@Test
	void anUpdateWhilePlayingNeverReplacesAHeldUndo() throws Exception {
		loadPacksOnlyOnTheirServer(false);
		SelectedModpackTarget theirs = installOverOwnMod();
		holdUndo(storage.gamePath(CONFIG));
		LoaderServices.setLiveReloaders(List.of(new ReloadsEverything()));

		PackSession.InPlay update = new PackSession(
				storage, client.loader, pack(SERVER_PACK, "newer", theirs, "zoomify"),
				PackSession.Source.live(connection(), offline())).applyInPlay();

		assertFalse(update.applied());
		launch();
		assertNull(storage.activePointer(), "the undo finishes");
		assertEquals("mine", client.read(CONFIG));
		assertTrue(client.exists("mods/own.jar"));
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void aLaunchInstallsOnlyBesideModsThePackRanWith(boolean undone) throws Exception {
		loadPacksOnlyOnTheirServer(false);
		SelectedModpackTarget theirs = installOverOwnMod();
		if (undone) client.restore(1);
		else client.deactivate();
		storage.writePendingInstall(SERVER_PACK);

		try (LaunchApply launch = new LaunchApply(
				storage, client.loader, theirs, PackSession.Source.offline(), PreloadProgress.NOOP)) {
			assertEquals(
					undone ? ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW : ApplyPolicy.LaunchAction.APPLY,
					launch.decide(false, true, () -> true).action());
		}
	}

	/** Installs the server's pack over one mod and one config of the player's, who moves that mod out of the way. */
	private SelectedModpackTarget installOverOwnMod() throws Exception {
		ownMod("own");
		client.write(CONFIG, "mine");
		SelectedModpackTarget theirs = pack(SERVER_PACK, "theirs", null, "zoomify");
		screens.movesOwnMods = true;
		join(theirs);
		assertFalse(client.exists("mods/own.jar"));
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, SERVER_PACK, true);
		screens.reviews = 0;
		screens.ownMods = List.of();
		return theirs;
	}

	/** Goes back to before the install while the game holds {@code held}, as Windows holds every loaded jar. */
	private void holdUndo(Path held) throws Exception {
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				HeldFiles.inGame(storage, held::equals)
						.run(
								new UpdateCommit.Fresh(
										() -> UpdateCommit.Built.of(StateRestore.buildRestoreTransaction(storage, 1)),
										null)));
		assertTrue(client.exists("mods/own.jar"), "what is not held lands at once");
		assertEquals("", storage.activeModpackId(), "the undo counts as done");
		assertTrue(UpdateCommit.transactionPending(storage), "while a file of it is held");
	}

	private void assertAskedAboutOwnMod() throws Exception {
		assertEquals(1, screens.reviews);
		assertEquals(List.of("mods/own.jar"), screens.ownMods);
		assertFalse(client.exists("mods/own.jar"), "moved again, as answered");
		assertEquals(SERVER_PACK, storage.activeModpackId());
		assertFalse(UpdateCommit.transactionPending(storage));
	}

	private void ownMod(String modId) throws Exception {
		Files.write(Files.createDirectories(storage.modsDirectory()).resolve(modId + ".jar"), modJar(modId));
	}

	/** Joins the pack's server as the login does, saying yes to whatever the player is asked. */
	private JoinOutcome join(SelectedModpackTarget target) throws Exception {
		screens.clear();
		AtomicBoolean disconnected = new AtomicBoolean();
		SelectionIntent prior = storage.selections().get(target.manifest().modpackId()).orElse(null);
		SelectedModpackTarget resolved = SelectedModpackTarget
				.prepare(target.document(), prior, target.selection().intent(), ClientPlatform.current());
		CompletableFuture<JoinOutcome> join = PackVisits.join(
				() -> new PackSession(storage, loader, resolved, PackSession.Source.live(connection(), offline()))
						.processJoinUpdate(() -> disconnected.set(true)));
		JoinOutcome outcome = join.get(30, TimeUnit.SECONDS);
		ClientScenario.awaitSessions();
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertEquals(outcome != JoinOutcome.CONTINUE, disconnected.get());
		return outcome;
	}

	/** Closes the connection and waits for whatever that starts. */
	private void leave() throws Exception {
		screens.clear();
		live.off = List.of();
		PackVisits.left(CompletableFuture.completedFuture(null), () -> storage, client.loader, () -> {});
		PackVisits.awaitLeave();
		ClientScenario.awaitSessions();
		assertNull(screens.failure, String.valueOf(screens.failure));
	}

	private void launch() throws Exception {
		RunningMods.reset();
		new BootRecovery(storage, client.loader, PreloadProgress.NOOP).recover();
	}

	private SelectedModpackTarget install(SelectedModpackTarget target) throws Exception {
		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), client.loader)) {
			apply.apply(
					apply.consent(
							apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT), ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private void loadPacksOnlyOnTheirServer(boolean on) {
		if (storage.clientConfig().current() == null) storage.clientConfig().adopt(new ClientConfigFieldsV3());
		storage.clientConfig().commit(current -> {
			ClientConfigFieldsV3 next = new ClientConfigFieldsV3(current);
			next.loadPacksOnlyOnTheirServer = on;
			return next;
		});
	}

	/** One version of a pack with one config and one mod. */
	private SelectedModpackTarget pack(String modpackId, String config, SelectedModpackTarget parent, String modId)
			throws Exception {
		return pack(modpackId, config, parent, modId, modJar(modId));
	}

	private SelectedModpackTarget pack(
			String modpackId,
			String config,
			SelectedModpackTarget parent,
			String modId,
			byte[] mod) throws Exception {
		Map<String, byte[]> contents = new LinkedHashMap<>();
		contents.put(CONFIG, config.getBytes(StandardCharsets.UTF_8));
		contents.put("mods/" + modId + ".jar", mod);
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> file : contents.entrySet()) {
			String sha1 = HashUtils.sha1(file.getValue());
			ClientObjectStore.storeObject(storage, sha1, file.getValue());
			group.files.put(
					file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(file.getValue().length), false, sha1, "0"));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		fields.modpackName = modpackId;
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = "1.20.1";
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(
						manifest, parent.document().ownershipLedger(), parent.document().createdAt().plusSeconds(1));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.DEFAULTS, ClientPlatform.current());
	}

	private static byte[] modJar(String modId, String... services) throws Exception {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (JarOutputStream jar = new JarOutputStream(bytes)) {
			JarEntry entry = new JarEntry("fabric.mod.json");
			entry.setTime(0);
			jar.putNextEntry(entry);
			jar.write(
					("{\"schemaVersion\":1,\"id\":\"" + modId + "\",\"version\":\"1.0.0\"}")
							.getBytes(StandardCharsets.UTF_8));
			jar.closeEntry();
			for (String service : services) {
				JarEntry provider = new JarEntry(service);
				provider.setTime(0);
				jar.putNextEntry(provider);
				jar.write("x.Y".getBytes(StandardCharsets.UTF_8));
				jar.closeEntry();
			}
		}
		return bytes.toByteArray();
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null);
	}

	/** Every object is in the local store already, so nothing is ever asked over the wire. */
	private static PackTransport offline() {
		return (PackTransport) Proxy.newProxyInstance(
				PackTransport.class.getClassLoader(), new Class<?>[]{PackTransport.class}, (proxy, method, args) -> {
					if (method.getName().equals("close")) return null;
					throw new AssertionError("Unexpected transfer: " + method.getName());
				});
	}

	/** A game that takes every changed config while it runs. */
	private static final class ReloadsEverything implements LiveReloader {
		@Override
		public Phase phase() {
			return Phase.OPTIONS_AND_RESOURCES;
		}

		@Override
		public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
			return changes.keySet();
		}

		@Override
		public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
			return changes.keySet();
		}
	}

	/** A live mod service that switches what it is asked to, unless told to refuse or to break. */
	private static final class LiveMods implements LiveModService {
		volatile List<String> off = List.of();
		volatile List<Path> jars = List.of();
		volatile String refusal = "";
		volatile boolean breaks;

		@Override
		public Plan plan(List<String> off, List<String> on, List<Path> jars) {
			String refused = refusal;
			return new Plan() {
				@Override
				public String refusal() {
					return refused;
				}

				@Override
				public Result accept() {
					LiveMods.this.off = off;
					LiveMods.this.jars = jars;
					return new Result(!breaks, breaks ? "Zoomify threw." : "All done.");
				}
			};
		}
	}

	/** A player who says yes: the review and the welcome go on by themselves. */
	private static final class Screens implements ScreenService {
		volatile int reviews;
		volatile boolean movesOwnMods;
		volatile boolean moveTicked;
		volatile List<String> ownMods = List.of();
		volatile boolean restart;
		volatile boolean completed;
		volatile Throwable failure;

		void clear() {
			restart = false;
			completed = false;
			failure = null;
		}

		@Override
		public void welcome(ReviewPayload payload) {
			reviews++;
			ownMods = payload.firstInstallLocalModPaths();
			payload.actions().setFirstInstallLocalModCleanup().accept(movesOwnMods);
			payload.actions().startConfirmedUpdate().run();
		}

		@Override
		public boolean preview(PreviewPayload payload) {
			reviews++;
			ownMods = payload.preview().unownedLocalMods();
			moveTicked = payload.actions().localModArchive().getAsBoolean();
			payload.actions().setLocalModCleanup().accept(movesOwnMods);
			payload.continueAction().run();
			return true;
		}

		@Override
		public CompletableFuture<String> show(Prompt prompt) {
			failure = new IllegalStateException("Unexpected prompt " + prompt);
			return CompletableFuture.completedFuture(prompt.closeAnswer());
		}

		@Override
		public void completeWithoutRestart() {
			completed = true;
		}

		@Override
		public void restart(UpdateType type, Changelogs changelogs, LiveLoadStatus status, Runnable onContinue) {
			restart = true;
		}
	}
}
