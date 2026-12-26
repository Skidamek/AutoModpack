package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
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
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ReviewConsent;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The launch and join decision tables plus the in-game review surface: the real engine decides every input, the plan
 * comes from the real planner over real storage, and the screen seam records what the flow does instead of re-deciding it.
 */
@ExtendWith(FabricEnvironment.class)
class LaunchSyncTest {
	private static final String PACK = "launch1";
	private static final String CONFIG = "config/base.toml";
	private static final String ADDED = "config/added.toml";
	private static final String JAR = "mods/extra.jar";
	private static final String SERVICE = "net.neoforged.neoforgespi.locating.IModFileCandidateLocator";
	private static final ModpackLoaderService NESTED_CONFLICTS = new ModpackLoaderService() {
		@Override
		public void loadModpack(ModpackLoadRequest request) {}

		@Override
		public boolean discoversNestedConflicts() {
			return true;
		}
	};

	/** Finds services only in the mods folder, and nested conflicts too. */
	private static final ModpackLoaderService COPIES_SERVICES = new ModpackLoaderService() {
		@Override
		public void loadModpack(ModpackLoadRequest request) {}

		@Override
		public boolean discoversNestedConflicts() {
			return true;
		}

		@Override
		public Set<String> forceCopyServices() {
			return Set.of("META-INF/services/" + SERVICE);
		}
	};

	@TempDir
	Path temporaryDirectory;

	private RecordingScreens screens;
	private int worlds;

	@BeforeEach
	void installEnvironment() {
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		screens = new RecordingScreens();
		ScreenManager.install(screens);
		LoaderServices.installLiveMods(null);
		LoaderServices.setLiveReloaders(List.of());
		SessionUpdateState.reset();
		RunningMods.reset();
	}

	@AfterEach
	void restoreEnvironment() throws Exception {
		ClientScenario.awaitSessions();
		ScreenManager.install(new ScreenService() {
		});
		LoaderServices.installLiveMods(null);
		LoaderServices.setLiveReloaders(List.of());
		RunningMods.reset();
	}

	private record World(ClientScenario client) {
		ClientStorage storage() {
			return client.storage;
		}

		ModpackLoaderService loader() {
			return client.loader;
		}
	}

	private static SelectedModpackTarget install(World world, SelectedModpackTarget target) throws Exception {
		try (ModpackApply apply = new ModpackApply(
				target, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private World world() throws Exception {
		return new World(ClientScenario.open(temporaryDirectory.resolve("world" + worlds++)));
	}

	// --- launch decisions ---

	private enum Target {
		SAME, NEW_CONTENT, MANUAL_VERSION, UNVERIFIED_JAR
	}

	private enum Mutation {
		NONE {
			@Override
			void apply(World world, SelectedModpackTarget installed) {}
		},
		STANDARD_MODS_CHANGED {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				Files.writeString(world.storage().modsDirectory().resolve("player.jar"), "player");
			}
		},
		PENDING_PROJECTION {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				Files.writeString(world.storage().transactionFile(), "unusable pending transaction");
			}
		},
		DETACHED {
			@Override
			void apply(World world, SelectedModpackTarget installed) throws IOException {
				world.storage().setDetached(installed.manifest().modpackId(), true);
			}
		},
		OFFLINE {
			@Override
			void apply(World world, SelectedModpackTarget installed) {}
		};

		abstract void apply(World world, SelectedModpackTarget installed) throws IOException;
	}

	static Stream<Arguments> launchInputs() {
		return Stream.of(
				Arguments.of(
						"first install waits for the welcome review", false, false, false, Target.SAME, Mutation.NONE,
						ApplyPolicy.LaunchAction.WAIT_FOR_REVIEW, null, false),
				Arguments.of(
						"trusted bootstrap applies a first install", false, true, false, Target.SAME, Mutation.NONE,
						ApplyPolicy.LaunchAction.APPLY, UpdateType.FULL, true),
				Arguments.of(
						"an unchanged installed pack reuses its projection", true, false, false, Target.SAME,
						Mutation.NONE, ApplyPolicy.LaunchAction.REUSE_ACTIVE, null, false),
				Arguments.of(
						"changed standard mods force a plan and then reuse", true, false, false, Target.SAME,
						Mutation.STANDARD_MODS_CHANGED, ApplyPolicy.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of(
						"pending projection work forces a plan and then reuses", true, false, false, Target.SAME,
						Mutation.PENDING_PROJECTION, ApplyPolicy.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of(
						"a detached pack forces a plan and then reuses", true, false, false, Target.SAME,
						Mutation.DETACHED, ApplyPolicy.LaunchAction.REUSE_ACTIVE, null, true),
				Arguments.of(
						"an installed advance applies as an update", true, false, false, Target.NEW_CONTENT,
						Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of(
						"an offline installed advance applies as an update", true, false, false, Target.NEW_CONTENT,
						Mutation.OFFLINE, ApplyPolicy.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of(
						"a manual version switch is skipped at launch", true, false, false, Target.MANUAL_VERSION,
						Mutation.NONE, ApplyPolicy.LaunchAction.SKIP_MANUAL_VERSION, null, true),
				Arguments.of(
						"unverified jars without launch consent are skipped", true, false, false, Target.UNVERIFIED_JAR,
						Mutation.NONE, ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS, null, true),
				Arguments.of(
						"unverified jars with launch consent apply", true, false, true, Target.UNVERIFIED_JAR,
						Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, UpdateType.UPDATE, true),
				Arguments.of(
						"trusted bootstrap writes unverified jars on a first install", false, true, false,
						Target.UNVERIFIED_JAR, Mutation.NONE, ApplyPolicy.LaunchAction.APPLY, UpdateType.FULL, true));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("launchInputs")
	void launchDecision(
			String name,
			boolean installed,
			boolean trusted,
			boolean launchConsent,
			Target targetKind,
			Mutation mutation,
			ApplyPolicy.LaunchAction expectedAction,
			UpdateType expectedType,
			boolean expectedPlanned) throws Exception {
		World world = world();
		SelectedModpackTarget installedTarget = installed
				? install(world, target(world, null, files(CONFIG, "base"), "1.20.1"))
				: null;
		SelectedModpackTarget target = target(world, installedTarget, targetKind);
		if (launchConsent) {
			LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), target.manifest().modpackId(), true);
		}
		boolean offline = mutation == Mutation.OFFLINE;
		mutation.apply(world, installedTarget);

		try (LaunchApply launch = openLaunch(world, target, offline)) {
			ModpackSync sync = new ModpackSync(world.storage(), world.loader());
			LaunchApply.Decision decision = launch.decide(trusted, offline, () -> sync.verdict(target).needsWork());
			assertEquals(expectedAction, decision.action(), name);
			assertEquals(expectedPlanned, decision.prepared() != null, "whether a plan was built");
			if (expectedType != null) {
				ModpackApply.Applied applied = new ModpackApply.Applied(
						new Changelogs(), decision.prepared().installKind(),
						decision.prepared().plan().restartReasons(), false, Set.of(), Set.of(), Set.of());
				assertEquals(expectedType, launch.restartPlan(applied).type(), "restart type");
			}
		}
	}

	@Test
	void noResolvedTargetSkipsTheLaunchApply() throws Exception {
		World world = world();
		try (LaunchApply launch = new LaunchApply(
				world.storage(), world.loader(), null, PackSession.Source.offline(), PreloadProgress.NOOP)) {
			LaunchApply.Decision decision = launch.decide(false, true, () -> false);
			assertEquals(ApplyPolicy.LaunchAction.SKIP_NO_TARGET, decision.action());
			assertNull(decision.prepared());
		}
	}

	/** The preview shows the download size, and nothing is downloaded while it is planned. */
	@Test
	void aPreviewSaysWhatTheUpdateStillHasToDownload() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "v1"), "1.20.1");
		world.client().apply(installed);
		SelectedModpackTarget next = target(world, installed, files(CONFIG, "v2 is longer"), "1.20.1");
		assertTrue(
				ImmutableFiles
						.deleteIfExists(world.storage().objectFile(next.flatTarget().list.iterator().next().sha1)));
		try (ModpackApply apply = new ModpackApply(
				next, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			assertEquals("v2 is longer".length(), preview.preview().uncachedAcquisitionBytes());
		}
	}

	/** Offline with the file missing here, so reaching the download at all would fail with another reason. */
	@Test
	void aPackWithANameTooLongToWriteIsRefusedBeforeItsDownload() throws Exception {
		World world = world();
		SelectedModpackTarget next = target(world, null, files("config/" + "n".repeat(240), "v1"), "1.20.1");
		assertTrue(
				ImmutableFiles
						.deleteIfExists(world.storage().objectFile(next.flatTarget().list.iterator().next().sha1)));
		try (ModpackApply apply = new ModpackApply(
				next, world.storage(), PackSession.Source.offline(), world.loader())) {
			IOException preview = assertThrows(
					IOException.class, () -> apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT));
			assertTrue(preview.getMessage().contains("too long"), preview.getMessage());
			IOException update = assertThrows(
					IOException.class, () -> apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT));
			assertTrue(update.getMessage().contains("too long"), update.getMessage());
		}
	}

	/** The review lists what the server published after the version the player has, also while another pack is active. */
	@Test
	void anUpdateReviewListsWhatIsNewSinceTheVersionThisInstanceHadLast() throws Exception {
		World world = world();
		SelectedModpackTarget first = target(world, null, files(CONFIG, "v1"), "1.20.1");
		assertEquals(List.of(first.document().contentToken()), news(world, first), "a first install is all new");

		world.client().apply(first);
		SelectedModpackTarget second = target(world, first, files(CONFIG, "v2"), "1.20.1");
		List<String> update = List.of(second.document().contentToken());
		assertEquals(update, news(world, second), "an update of the active pack");

		world.client().apply(world.client().pack("another", files(CONFIG, "another")));
		assertEquals(update, news(world, second), "an update of a pack that is not the active one");

		world.client().apply(second);
		target(world, second, files(CONFIG, "v3"), "1.20.1");
		try (ModpackApply apply = new ModpackApply(
				first, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update rollback = apply.planRollback(AcquisitionView.SILENT).orElseThrow();
			assertEquals(List.of(), rollback.preview().journal(), "going back brings nothing new");
		}
	}

	private static List<String> news(World world, SelectedModpackTarget target) throws Exception {
		try (ModpackApply apply = new ModpackApply(
				target, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			return preview.preview().journal().stream().map(JournalEntry::contentToken).toList();
		}
	}

	@Test
	void launchConsentIsWrittenOnlyByTheCommit() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base"), "1.20.1");
		try (ModpackApply apply = new ModpackApply(
				target, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			ModpackApply.Prepared approved = apply.consent(prepared, new ModpackApply.Consent(false, true));
			assertFalse(
					LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK),
					"the dialog answer is not consent before the commit");

			apply.apply(approved);

			assertTrue(LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK));
		}
	}

	@Test
	void trustLapsesNinetyDaysAfterTheLastUpdateUntilTheNextCommitRenewsIt() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base"), "1.20.1");
		try (ModpackApply apply = new ModpackApply(
				target, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			long before = System.currentTimeMillis();
			apply.apply(apply.consent(prepared, new ModpackApply.Consent(false, true)));
			long until = ConnectionStore.read(world.storage(), PACK).trustedUntilMillis;
			assertTrue(until >= before + LaunchApplyState.TRUST_LEASE.toMillis(), "the commit starts the lease");
		}

		ConnectionStore.update(world.storage(), PACK, fields -> fields.trustedUntilMillis = null);
		assertTrue(
				LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK),
				"a record from before the lease keeps its trust until an update stamps it");

		ConnectionStore
				.update(world.storage(), PACK, fields -> fields.trustedUntilMillis = System.currentTimeMillis() - 1);
		assertFalse(LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK));
		assertEquals(
				Boolean.FALSE, ConnectionStore.read(world.storage(), PACK).allowUnverifiedLaunchWrites,
				"a lapsed lease untrusts the pack, visibly");

		LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), PACK, true);
		assertTrue(
				LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK),
				"trusting again starts a fresh lease");
	}

	@Test
	void anUpdateCommittedAfterTheLeaseRanOutDoesNotRenewTheLapsedTrust() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "base"), "1.20.1");
		try (ModpackApply apply = new ModpackApply(
				installed, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(prepared, new ModpackApply.Consent(false, true)));
		}
		ConnectionStore
				.update(world.storage(), PACK, fields -> fields.trustedUntilMillis = System.currentTimeMillis() - 1);

		// A join commit with no unverified jar never reads trust before it commits.
		install(world, target(world, installed, files(CONFIG, "next"), "1.20.1"));

		assertFalse(
				LaunchApplyState.allowsUnverifiedLaunchWrites(world.storage(), PACK),
				"an update from whoever holds the address now must not extend a lapsed trust");
	}

	@Test
	void launchRestartTypeNamesASelectionChangeAsSelect() {
		assertEquals(
				UpdateType.SELECT, ApplyPolicy
						.launchRestartType(InstallKind.INSTALLED, Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK)));
		assertEquals(UpdateType.UPDATE, ApplyPolicy.launchRestartType(InstallKind.INSTALLED, Set.of()));
	}

	// --- optional groups an update brings ---

	/** The same files plus an optional group nobody picked yet. */
	private static SelectedModpackTarget withOptionalGroup(World world, SelectedModpackTarget installed)
			throws Exception {
		ModpackJsons.CompleteModpackContentFields fields = installed.manifest().toFields();
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields extras = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		extras.name = "Extras";
		extras.selection = GroupSelectionMode.OPTIONAL;
		extras.files = Map.of();
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups = new LinkedHashMap<>(
				fields.groups);
		groups.put("extras", extras);
		fields.groups = groups;
		PackDocument document = TestPacks.document(
				GroupManifestValidator.validate(fields), installed.document().ownershipLedger(),
				TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(world.storage(), document);
		return SelectedModpackTarget
				.prepare(document, SelectionIntent.DEFAULTS, SelectionIntent.DEFAULTS, ClientPlatform.LINUX);
	}

	@Test
	void anOptionalGroupThatChangesNoFilesIsStillAnnounced() throws Exception {
		World world = world();
		SelectedModpackTarget installed = install(world, target(world, null, files(CONFIG, "base"), "1.20.1"));
		assertEquals(Set.of(), LaunchApplyState.newGroups(world.storage(), PACK), "a first install has no news");
		SelectedModpackTarget next = withOptionalGroup(world, installed);
		SessionNotices.reset();

		try (PackSession updater = open(world, next, false)) {
			assertEquals(PackSession.SilentOutcome.CONTINUE, updater.processSilentUpdate());
		}

		assertEquals(Set.of("extras"), LaunchApplyState.newGroups(world.storage(), PACK));
		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size());
		assertEquals(List.of(PACK, "Extras"), notices.get(0).args());
	}

	@Test
	void theUpdateReviewNamesNewOptionalGroups() throws Exception {
		World world = world();
		SelectedModpackTarget next = withOptionalGroup(
				world, install(world, target(world, null, files(CONFIG, "base"), "1.20.1")));

		try (ModpackApply apply = new ModpackApply(
				next, world.storage(), PackSession.Source.offline(), world.loader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			assertEquals(Set.of("extras"), prepared.preview().groupConsequences().newGroups());
		}
	}

	// --- files only the player's browser can fetch ---

	/** The next generation adds a jar nobody holds: the store lost it, the wire is dead and CurseForge only shows its page. */
	private SelectedModpackTarget browserOnlyTarget(World world, SelectedModpackTarget installed) throws Exception {
		SelectedModpackTarget target = target(world, installed, Target.UNVERIFIED_JAR);
		byte[] jar = "jar bytes".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(jar);
		assertTrue(ImmutableFiles.deleteIfExists(world.storage().objectFile(sha1)));
		world.storage().identity().platforms.putCurseForge(
				sha1,
				new CurseForgeAPI(
						null, "1.0", "extra.jar", String.valueOf(jar.length), sha1, 42, 999, 6,
						"https://www.curseforge.com/minecraft/mc-mods/extra"));
		return target;
	}

	@Test
	void aLaunchThatNeedsTheBrowserKeepsTheInstalledPackAndTellsThePlayer() throws Exception {
		World world = world();
		SelectedModpackTarget installed = install(world, target(world, null, files(CONFIG, "base"), "1.20.1"));
		SelectedModpackTarget next = browserOnlyTarget(world, installed);
		SessionNotices.reset();

		try (LaunchApply launch = openLaunch(world, next, false)) {
			LaunchApply.Decision decision = launch.decide(false, false, () -> true);
			assertEquals(ApplyPolicy.LaunchAction.SKIP_MANUAL_DOWNLOAD, decision.action());
			assertNull(decision.prepared());
		}

		assertEquals(installed.document().policySha1(), world.storage().activePointer().manifestSha1());
		List<SessionNotices.Notice> notices = SessionNotices.take();
		assertEquals(1, notices.size());
		assertEquals("automodpack.preload.manualDownload.toast.title", notices.get(0).title());
		assertEquals(List.of(PACK), notices.get(0).args(), "a pack without a name is called by its id");
	}

	@Test
	void aLoginCommitThatNeedsTheBrowserHandsBackForReview() throws Exception {
		World world = world();
		SelectedModpackTarget installed = install(world, target(world, null, files(CONFIG, "base"), "1.20.1"));
		SelectedModpackTarget next = browserOnlyTarget(world, installed);

		try (PackSession updater = open(world, next, false)) {
			assertEquals(PackSession.SilentOutcome.NEEDS_REVIEW, updater.processSilentUpdate());
		}

		assertNull(screens.failure, String.valueOf(screens.failure));
		assertEquals(installed.document().policySha1(), world.storage().activePointer().manifestSha1());
	}

	private enum BrowserEnding {
		FILES_DROPPED, CANCELLED, SESSION_CLOSED
	}

	@ParameterizedTest
	@EnumSource(BrowserEnding.class)
	void everyWayOutOfTheBrowserDownloadSettlesTheJoin(BrowserEnding ending) throws Exception {
		World world = world();
		SelectedModpackTarget target = browserOnlyTarget(world, null);
		PackSession updater = open(world, target, false);
		CompletableFuture<JoinOutcome> join = updater.processJoinUpdate(() -> {});
		await(() -> screens.last == RecordingScreens.Kind.WELCOME);
		updater.startConfirmedUpdate();
		await(() -> screens.manualDownload != null);
		ManualDownloadView view = screens.manualDownload;
		assertEquals(1, view.totalCount());
		assertFalse(join.isDone(), "the join waits for the player's files");

		switch (ending) {
			case FILES_DROPPED -> {
				Path dropped = Files
						.writeString(temporaryDirectory.resolve("renamed by the browser (1).jar"), "jar bytes");
				view.offer(List.of(dropped));
				assertEquals(JoinOutcome.UPDATE_REQUIRED, join.get(30, TimeUnit.SECONDS));
				await(() -> screens.restart);
				assertEquals("jar bytes", Files.readString(world.storage().activeDirectory().resolve(JAR)));
				assertFalse(view.isCancelled());
			}
			case CANCELLED -> {
				screens.cancelManualDownload.run();
				assertEquals(JoinOutcome.JOIN_CANCELLED, join.get(30, TimeUnit.SECONDS));
			}
			case SESSION_CLOSED -> {
				updater.close();
				assertEquals(JoinOutcome.UPDATE_REQUIRED, join.get(30, TimeUnit.SECONDS));
			}
		}
		if (ending != BrowserEnding.FILES_DROPPED) {
			assertTrue(view.isCancelled(), "the screen learns that nobody waits for its files");
			ClientScenario.awaitSessions();
			assertNull(screens.failure, String.valueOf(screens.failure));
			assertEquals(RecordingScreens.Kind.RESTORE, screens.last);
			assertNull(world.storage().activePointer());
		}
	}

	// --- the cheap join verdict ---

	private enum State {
		UNCHANGED {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		},
		DAMAGED_FILE {
			@Override
			void apply(World world, SelectedModpackTarget target) throws IOException {
				Path file = world.storage().activeDirectory().resolve(CONFIG);
				assertTrue(ImmutableFiles.deleteIfExists(file));
				Files.writeString(file, "damaged");
			}
		},
		MISSING_PROJECTION {
			@Override
			void apply(World world, SelectedModpackTarget target) throws IOException {
				try (var stream = Files.walk(world.storage().activeDirectory())) {
					for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
						ImmutableFiles.deleteIfExists(path);
					}
				}
			}
		},
		NEW_GENERATION {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		},
		POLICY_ONLY_GENERATION {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		},
		EDITABLE_DRIFT {
			@Override
			void apply(World world, SelectedModpackTarget target) {}
		};

		abstract void apply(World world, SelectedModpackTarget target) throws IOException;
	}

	static Stream<Arguments> verdicts() {
		return Stream.of(
				Arguments.of(
						"a fresh instance needs the first install", false, State.UNCHANGED, true, true, true, false),
				Arguments.of(
						"an unchanged installed pack needs nothing", true, State.UNCHANGED, false, false, false, false),
				Arguments
						.of("a damaged projection file needs work", true, State.DAMAGED_FILE, true, false, false, true),
				Arguments.of(
						"a missing projection needs work", true, State.MISSING_PROJECTION, true, false, true, false),
				Arguments.of("a new generation needs work", true, State.NEW_GENERATION, true, false, false, false),
				Arguments.of(
						"a republish that changes none of this client's files commits silently", true,
						State.POLICY_ONLY_GENERATION, true, false, false, true),
				Arguments.of(
						"an editable drift needs no work and is not silent", true, State.EDITABLE_DRIFT, false, false,
						false, false));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("verdicts")
	void verdict(
			String name,
			boolean installed,
			State state,
			boolean needsWork,
			boolean firstInstall,
			boolean projectionMissing,
			boolean silentCorrection) throws Exception {
		World world = world();
		SelectedModpackTarget target = state == State.EDITABLE_DRIFT
				? target(world, null, files(CONFIG, "editable"), "1.20.1", true)
				: target(world, null, files(CONFIG, "base"), "1.20.1");
		if (installed) world.client().apply(target);
		if (state == State.NEW_GENERATION) {
			target = target(world, target, files(CONFIG, "base", ADDED, "added"), "1.20.1");
		} else if (state == State.POLICY_ONLY_GENERATION) {
			String basePolicy = target.document().policySha1();
			target = TestPacks.generation(
					world.storage(), PACK, "fabric", "0.16.0", "1.20.1", files(CONFIG, "base"), Set.of(), target,
					target.document().createdAt().plusSeconds(1), "renamed");
			assertNotEquals(basePolicy, target.document().policySha1());
		} else if (state == State.EDITABLE_DRIFT) {
			world.client().write(CONFIG, "player edit");
		} else {
			state.apply(world, target);
		}

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target);

		assertEquals(needsWork, verdict.needsWork(), name);
		assertEquals(firstInstall, verdict.firstInstall(), name);
		assertEquals(projectionMissing, verdict.activeProjectionMissing(), name);
		assertEquals(silentCorrection, verdict.silentCorrection(), name);
	}

	@Test
	void aWarmNoOpLaunchAndJoinHashNoUnchangedFiles() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base"), "1.20.1");
		install(world, target);
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());
		try (LaunchApply launch = new LaunchApply(
				world.storage(), world.loader(), target, PackSession.Source.offline(), PreloadProgress.NOOP)) {
			launch.decide(false, true, () -> sync.verdict(target).needsWork());
			FileCache.resetComputedHashCount();
			LaunchApply.Decision decision = launch.decide(false, true, () -> sync.verdict(target).needsWork());
			assertEquals(ApplyPolicy.LaunchAction.REUSE_ACTIVE, decision.action());
			assertEquals(0, FileCache.computedHashCount(), "a warm no-op launch reads no unchanged file bytes");
		}
		FileCache.resetComputedHashCount();
		ModpackSync.Verdict join = sync.verdict(target);
		assertFalse(join.needsWork());
		assertEquals(0, FileCache.computedHashCount(), "a warm no-op join reads no unchanged file bytes");
	}

	@Test
	void projectionDriftAtJoinIsASilentCorrection() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(target);
		Path file = world.storage().activeDirectory().resolve(CONFIG);
		ImmutableFiles.deleteIfExists(file);
		Files.writeString(file, "damaged", StandardCharsets.UTF_8);

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target);

		assertTrue(verdict.needsWork());
		assertTrue(
				verdict.silentCorrection(),
				"a projection the committed generation no longer matches is written back silently");
	}

	@Test
	void aSilentJoinWritesTheDriftedProjectionBackWithoutAnUpdateScreen() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(target);
		Path file = world.storage().activeDirectory().resolve(CONFIG);
		ImmutableFiles.deleteIfExists(file);
		Files.writeString(file, "damaged", StandardCharsets.UTF_8);
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());
		assertTrue(sync.verdict(target).silentCorrection());

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), target, PackSession.Source.offline())) {
			updater.processSilentUpdate();
		}

		assertEquals("base", Files.readString(file, StandardCharsets.UTF_8));
	}

	@Test
	void aRepublishThatChangesNoFilesCommitsInsideTheLogin() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(installed);
		// A server upgrade or a group rename republishes the same files under a new policy.
		SelectedModpackTarget next = TestPacks.generation(
				world.storage(), PACK, "fabric", "0.16.0", "1.20.1", files(CONFIG, "base"), Set.of(), installed,
				TestPacks.CREATED.plusSeconds(1), "renamed");
		ModpackSync sync = new ModpackSync(world.storage(), world.loader());
		assertTrue(sync.verdict(next).silentCorrection());

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), next, PackSession.Source.offline())) {
			assertEquals(PackSession.SilentOutcome.CONTINUE, updater.processSilentUpdate());
		}

		assertEquals(next.document().policySha1(), world.storage().activePointer().manifestSha1());
		assertFalse(sync.verdict(next).needsWork(), "the next join has nothing left to do");
	}

	@Test
	void aSilentRepairWithATrustedUnverifiedJarCommits() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base", JAR, "jar bytes"), "1.20.1");
		world.client().apply(target);
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), PACK, true);
		Path jar = world.storage().activeDirectory().resolve(JAR);
		ImmutableFiles.deleteIfExists(jar);
		Files.writeString(jar, "damaged", StandardCharsets.UTF_8);
		assertTrue(new ModpackSync(world.storage(), world.loader()).verdict(target).silentCorrection());

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), target, PackSession.Source.offline())) {
			assertEquals(PackSession.SilentOutcome.UPDATING, updater.processSilentUpdate());
		}

		assertNull(screens.failure, String.valueOf(screens.failure));
		assertTrue(screens.restart, "the repaired mod jar requires a restart");
		assertEquals("jar bytes", Files.readString(jar, StandardCharsets.UTF_8));
	}

	@Test
	void aSilentRepairWithAnUntrustedUnverifiedJarHandsBackForReview() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files(CONFIG, "base", JAR, "jar bytes"), "1.20.1");
		world.client().apply(target);
		Path jar = world.storage().activeDirectory().resolve(JAR);
		ImmutableFiles.deleteIfExists(jar);
		Files.writeString(jar, "damaged", StandardCharsets.UTF_8);
		assertTrue(new ModpackSync(world.storage(), world.loader()).verdict(target).silentCorrection());

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), target, PackSession.Source.offline())) {
			assertEquals(PackSession.SilentOutcome.NEEDS_REVIEW, updater.processSilentUpdate());
		}

		assertNull(screens.failure, String.valueOf(screens.failure));
		assertFalse(screens.restart, "an untrusted unverified jar does not restart or commit");
		assertEquals("damaged", Files.readString(jar, StandardCharsets.UTF_8));
	}

	/** A pack mod nests a newer library than the player's own mod does, so only a plan that read the jars writes the bundle. */
	private SelectedModpackTarget nestedConflict(ClientStorage storage) throws Exception {
		SelectedModpackTarget target = installTarget(
				storage, "v1", Map.of("mods/pack.jar", nestingJar("pack_mod", modJar("lib", "2.0.0"))));
		Files.write(storage.modsDirectory().resolve("own.jar"), nestingJar("own_mod", modJar("lib", "1.0.0")));
		return target;
	}

	@Test
	void theGeneratedBundleIsNotAnUnlistedJar() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = nestedConflict(storage);
		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			ModpackApply.Update completed = apply.complete(preview);

			assertFalse(preview.plan().hasWork(), "the preview has not read the jars");
			assertEquals(Set.of(ModpackPathPolicy.generatedBundlePath()), completed.plan().changedPaths());
			assertEquals(0, apply.sources.unlistedJars(completed.plan()));
		}

		try (LaunchApply launch = new LaunchApply(
				storage, NESTED_CONFLICTS, target, PackSession.Source.offline(), PreloadProgress.NOOP)) {
			assertEquals(ApplyPolicy.LaunchAction.APPLY, launch.decide(false, true, () -> true).action());
		}
	}

	@Test
	void aJoinThatOnlyWritesTheGeneratedBundleCommits() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = nestedConflict(storage);

		try (PackSession updater = new PackSession(
				storage, NESTED_CONFLICTS, target, PackSession.Source.live(connection(), new OfflineTransport()))) {
			assertEquals(PackSession.UpdateOutcome.APPLIED, updater.processModpackUpdate(true));
		}

		assertNull(screens.failure, String.valueOf(screens.failure));
		assertTrue(Files.isRegularFile(storage.gamePath(ModpackPathPolicy.generatedBundlePath())));
	}

	@Test
	void anInstalledGeneratedBundleIsNotDeletedInAPreview() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = nestedConflict(storage);
		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update initial = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(initial, ModpackApply.Consent.APPROVE));
		}
		assertTrue(Files.isRegularFile(storage.gamePath(ModpackPathPolicy.generatedBundlePath())));

		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);

			assertFalse(preview.plan().hasWork(), "previewing an installed bundle does not plan to delete it");
			assertEquals(Set.of(), preview.plan().restartReasons());
			assertEquals(1, preview.plan().generatedCopies().size());
		}

		Files.delete(storage.modsDirectory().resolve("own.jar"));
		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update completed = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);

			assertEquals(Set.of(ModpackPathPolicy.generatedBundlePath()), completed.plan().changedPaths());
			assertEquals(0, completed.plan().generatedCopies().size(), "inspection retires the bundle once unneeded");
		}
	}

	@Test
	void aDeferredGeneratedBundleStaysGeneratedAcrossAPreviewRebase() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = nestedConflict(storage);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update completed = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			UpdateCommit.Outcome outcome = HeldFiles.inGame(storage, path -> path.equals(bundle))
					.gameRunning(true)
					.run(new UpdateCommit.Fresh(completed::build, cause -> completed.build()));
			assertTrue(outcome instanceof UpdateCommit.Deferred, "the held bundle stays pending in the journal");
		}

		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update preview = apply.previewUpdate(ExistingMods.NONE, AcquisitionView.SILENT);

			assertEquals(1, preview.plan().generatedCopies().size(), "the owed bundle keeps its generated mark");
			assertEquals(0, apply.sources.unlistedJars(preview.plan()), "the owed bundle is not an unlisted jar");
		}
	}

	@Test
	void aFullLookupCoversEveryPackJarAfterASubsetDownload() throws Exception {
		ClientStorage storage = world().storage();
		byte[] listed = modJar("listed", "1.0.0");
		String listedSha1 = HashUtils.sha1(listed);
		SelectedModpackTarget target = target(storage, null, "v1", 0, Map.of("mods/listed.jar", listed));
		var configItem = target.flatTarget().list.stream()
				.filter(item -> item.file.equals(CONFIG))
				.findFirst()
				.orElseThrow();
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				hashes -> hashes.contains(listedSha1) ? List.of(
						new ModrinthAPI(
								"proj1", "https://cdn.modrinth.com/listed.jar", "1.0.0", "listed.jar", listed.length,
								listedSha1))
						: List.of(),
				ids -> ids.contains("proj1") ? Map.of("proj1", "listed") : Map.of(), murmurs -> List.of());
		SourceLookup sources = new SourceLookup(storage.identity().platforms, lookups);

		sources.settledFor(List.of(configItem));
		sources.lookUp(target);

		assertEquals(1, sources.availability().totalFiles(), "the full lookup replaces the subset lookup");
		assertEquals(List.of(), sources.unlistedJars(target), "the Modrinth-listed jar is verified");
	}

	@Test
	void removalRestoringAnUnlistedPlayerJarCommitsWithoutRefusal() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("restore-jar-game"), temporaryDirectory.resolve("restore-jar-data"));
		byte[] playerJar = modJar("custom", "1.0.0");
		byte[] packJar = modJar("custom", "2.0.0");
		Path customMod = storage.gamePath("mods/custom.jar");
		Files.write(customMod, playerJar);
		SelectedModpackTarget target = editableTarget(storage, Map.of("mods/custom.jar", packJar));
		try (ModpackApply apply = new ModpackApply(
				target, storage, PackSession.Source.offline(), TestEnvironment.noopLoader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		assertArrayEquals(packJar, Files.readAllBytes(customMod));
		boolean[] released = new boolean[1];

		new PackSession(storage, TestEnvironment.noopLoader(), null, PackSession.Source.offline())
				.removeOrDeactivate(false, "Flow", () -> released[0] = true, () -> {});

		await(() -> screens.preview != null || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		screens.preview.continueAction().run();

		await(() -> released[0] || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertArrayEquals(playerJar, Files.readAllBytes(customMod));
	}

	@Test
	void anUnlistedJarBesideTheGeneratedBundleStillCounts() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = installTarget(
				storage, "v1",
				Map.of(
						"mods/pack.jar", nestingJar("pack_mod", modJar("lib", "2.0.0")), "mods/service.jar",
						serviceJar()));
		Files.write(storage.modsDirectory().resolve("own.jar"), nestingJar("own_mod", modJar("lib", "1.0.0")));

		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), COPIES_SERVICES)) {
			ModpackApply.Update completed = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			assertEquals(
					Set.of(ModpackPathPolicy.generatedBundlePath(), "mods/service.jar"),
					completed.plan().changedPaths());
			assertEquals(1, apply.sources.unlistedJars(completed.plan()));
		}

		try (LaunchApply launch = new LaunchApply(
				storage, COPIES_SERVICES, target, PackSession.Source.offline(), PreloadProgress.NOOP)) {
			assertEquals(
					ApplyPolicy.LaunchAction.SKIP_UNVERIFIED_JARS, launch.decide(false, true, () -> true).action());
		}
	}

	@Test
	void anUnlistedJarOnlyTheCompletedPlanWritesOpensTheReview() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = installTarget(storage, "v1", Map.of("mods/service.jar", serviceJar()));

		try (PackSession updater = new PackSession(
				storage, COPIES_SERVICES, target, PackSession.Source.live(connection(), new OfflineTransport()))) {
			assertEquals(PackSession.UpdateOutcome.REVIEW_OPENED, updater.processModpackUpdate(true));
			assertNull(screens.failure, String.valueOf(screens.failure));
			assertEquals(1, screens.preview.unverifiedPlanJarCount());
			assertFalse(Files.exists(storage.gamePath("mods/service.jar")), "nothing is written before the answer");

			screens.preview.continueAction().run();

			await(() -> screens.restart || screens.failure != null);
			assertNull(screens.failure, String.valueOf(screens.failure));
			assertArrayEquals(serviceJar(), Files.readAllBytes(storage.gamePath("mods/service.jar")));
		}
	}

	@Test
	void anUnlistedJarTheReviewDidNotNameIsAskedAboutBeforeItIsWritten() throws Exception {
		ClientStorage storage = world().storage();
		Map<String, byte[]> mods = Map.of("mods/service.jar", serviceJar());
		SelectedModpackTarget installed = installTarget(storage, "v1", mods);
		SelectedModpackTarget next = target(storage, installed.document(), "v2", 1, mods);

		try (PackSession updater = new PackSession(
				storage, COPIES_SERVICES, next, PackSession.Source.live(connection(), new OfflineTransport()))) {
			assertEquals(PackSession.UpdateOutcome.REVIEW_OPENED, updater.processModpackUpdate(true));
			PreviewPayload first = screens.preview;
			assertEquals(0, first.unverifiedPlanJarCount(), "the jars are not read yet");
			first.continueAction().run();

			await(() -> screens.preview != first || screens.restart || screens.failure != null);
			assertNull(screens.failure, String.valueOf(screens.failure));
			PreviewPayload second = screens.preview;
			assertNotSame(first, second);
			assertTrue(second.requiresUnverifiedGate());
			assertFalse(Files.exists(storage.gamePath("mods/service.jar")), "nothing is written before the answer");
			assertEquals(installed.packTarget().contentToken(), storage.activePointer().contentToken());

			second.continueAction().run();
			await(() -> screens.restart || screens.failure != null);
			assertNull(screens.failure, String.valueOf(screens.failure));
			assertTrue(Files.isRegularFile(storage.gamePath("mods/service.jar")));
			assertEquals(next.packTarget().contentToken(), storage.activePointer().contentToken());
		}
	}

	@Test
	void aDuplicateTheReviewDidNotNameIsAskedAboutBeforeItIsRemoved() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget installed = installTarget(storage, "v1", Map.of());
		SelectedModpackTarget next = target(
				storage, installed.document(), "v2", 1, Map.of("mods/sodium.jar", modJar("sodium", "2.0.0")));
		Path own = storage.modsDirectory().resolve("own.jar");
		Files.write(own, modJar("sodium", "1.0.0"));
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, PACK, true);

		try (PackSession updater = new PackSession(
				storage, TestEnvironment.noopLoader(), next,
				PackSession.Source.live(connection(), new OfflineTransport()))) {
			assertEquals(PackSession.UpdateOutcome.REVIEW_OPENED, updater.processModpackUpdate(true));
			PreviewPayload first = screens.preview;
			assertEquals(List.of(), first.preview().plan().conflicts(), "the jars are not read yet");
			first.continueAction().run();

			await(() -> screens.preview != first || screens.restart || screens.failure != null);
			assertNull(screens.failure, String.valueOf(screens.failure));
			PreviewPayload second = screens.preview;
			assertNotSame(first, second);
			assertEquals(1, second.preview().plan().conflicts().size());
			assertTrue(Files.exists(own), "the player's jar stays until the answer");

			second.continueAction().run();
			await(() -> screens.preview != second || screens.restart || screens.failure != null);
			assertNull(screens.failure, String.valueOf(screens.failure));
			assertTrue(screens.restart, "a review that named the duplicate is not asked again");
			assertFalse(Files.exists(own));
		}
	}

	@Test
	void aDuplicateOnlyTheCompletedPlanFindsIsAskedAboutBeforeItIsRemoved() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = installTarget(
				storage, "v1", Map.of("mods/sodium.jar", modJar("sodium", "2.0.0")));
		Path own = storage.modsDirectory().resolve("own.jar");
		Files.write(own, modJar("sodium", "1.0.0"));
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, PACK, true);

		try (PackSession updater = new PackSession(
				storage, TestEnvironment.noopLoader(), target,
				PackSession.Source.live(connection(), new OfflineTransport()))) {
			assertEquals(PackSession.UpdateOutcome.REVIEW_OPENED, updater.processModpackUpdate(true));
			assertTrue(Files.exists(own), "the player's jar stays until the answer");
			assertEquals(1, screens.preview.preview().plan().conflicts().size());
		}
	}

	@Test
	void aReplannedCommitStillWritesWhatTheJarsAskFor() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = nestedConflict(storage);

		try (ModpackApply apply = new ModpackApply(target, storage, PackSession.Source.offline(), NESTED_CONFLICTS)) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			changeSyncVersions(storage);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}

		assertTrue(Files.isRegularFile(storage.gamePath(ModpackPathPolicy.generatedBundlePath())));
	}

	@Test
	void aReplannedCommitStillRemovesTheDuplicate() throws Exception {
		ClientStorage storage = world().storage();
		SelectedModpackTarget target = installTarget(
				storage, "v1", Map.of("mods/sodium.jar", modJar("sodium", "2.0.0")));
		Path own = storage.modsDirectory().resolve("own.jar");
		Files.write(own, modJar("sodium", "1.0.0"));

		try (ModpackApply apply = new ModpackApply(
				target, storage, PackSession.Source.offline(), TestEnvironment.noopLoader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			changeSyncVersions(storage);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}

		assertFalse(Files.exists(own));
	}

	/** Changes what a plan depends on, so a commit planned before has to plan again. */
	private static void changeSyncVersions(ClientStorage storage) {
		storage.clientConfig().commit(current -> {
			ClientConfigFieldsV3 changed = new ClientConfigFieldsV3(current);
			changed.syncVersions = !changed.syncVersions;
			return changed;
		});
	}

	@Test
	void aLoginCommitHandsBackAVersionSwitchForReview() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(installed);
		SelectedModpackTarget next = target(world, installed, files(CONFIG, "base"), "1.20.2");
		assertTrue(new ModpackSync(world.storage(), world.loader()).verdict(next).silentCorrection());

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), next, PackSession.Source.offline())) {
			assertEquals(PackSession.SilentOutcome.NEEDS_REVIEW, updater.processSilentUpdate());
		}

		assertEquals(installed.document().policySha1(), world.storage().activePointer().manifestSha1());
	}

	@Test
	void aNewGenerationAtJoinIsNotSilent() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(installed);
		SelectedModpackTarget next = target(world, installed, files(CONFIG, "base", ADDED, "added"), "1.20.1");

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(next);

		assertTrue(verdict.needsWork());
		assertFalse(verdict.silentCorrection());
	}

	@Test
	void anUnchangedPackWithADamagedEditableFileStillNeedsNoWork() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, files("config/editable.toml", "editable"), "1.20.1", true);
		world.client().apply(target);
		Files.writeString(
				world.storage().gamePath("config/editable.toml"), "changed by the player", StandardCharsets.UTF_8);

		ModpackSync.Verdict verdict = new ModpackSync(world.storage(), world.loader()).verdict(target);

		assertFalse(verdict.needsWork());
	}

	// --- in-game removal and switch through the shared pipeline ---

	@Test
	void removalCommitsFromThePreviewAndRunsReleasedAndRemoved() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("flow-game"), temporaryDirectory.resolve("flow-data"));
		installTarget(storage, "v1");
		assertNotNull(storage.activePointer());
		boolean[] released = new boolean[1];
		boolean[] removed = new boolean[1];

		new PackSession(storage, TestEnvironment.noopLoader(), null, PackSession.Source.offline())
				.removeOrDeactivate(false, "Flow", () -> released[0] = true, () -> removed[0] = true);

		await(() -> screens.preview != null || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		screens.preview.continueAction().run();

		await(() -> released[0] || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertTrue(released[0]);
		assertFalse(removed[0], "a removal that changes a game file offers the restart instead of navigating away");
		assertTrue(screens.restart);
		assertNull(storage.activePointer());
		assertTrue(storage.selections().get(PACK).isEmpty());
		assertFalse(screens.completed, "removal keeps the caller's navigation instead of completing the update screen");
	}

	@Test
	void aTrustedSwitchWithAnUnverifiedJarSkipsPreviewAndCommits() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "v1"), "1.20.1");
		world.client().apply(installed);
		SelectedModpackTarget next = target(world, installed, files(CONFIG, "v1", JAR, "jar bytes"), "1.20.1");
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(world.storage(), PACK, true);
		world.storage().selections().put(PACK, next.selection().intent());
		boolean[] released = new boolean[1];

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), next, PackSession.Source.offline())) {
			assertFalse(
					updater.switchPack("Flow", () -> released[0] = true),
					"the stored launch consent skips the unverified preview");
		}

		assertNull(screens.preview, "a trusted pack does not show the unverified preview");
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertFalse(released[0], "a committed switch owns the screen instead of releasing it");
		assertTrue(screens.restart, "the switched jar offers the in-game restart");
		assertEquals(next.packTarget().contentToken(), world.storage().activePointer().contentToken());
	}

	@Test
	void anUnacknowledgedUnverifiedSwitchFailsLoudlyAndLeavesTheActivePackAlone() throws Exception {
		World world = world();
		SelectedModpackTarget installed = target(world, null, files(CONFIG, "base"), "1.20.1");
		world.client().apply(installed);
		SelectedModpackTarget next = target(world, installed, files(CONFIG, "base", JAR, "jar bytes"), "1.20.1");
		String installedToken = world.storage().activePointer().contentToken();
		int[] releases = new int[1];

		try (PackSession updater = new PackSession(
				world.storage(), world.loader(), next, PackSession.Source.offline())) {
			ReviewGate.Review review = updater.gate.open(updater.apply.planSwitch(updater.screens()).orElseThrow());

			assertThrows(
					IllegalStateException.class, () -> updater.applySwitch(review, false, () -> releases[0]++),
					"an unacknowledged unverified jar reaching the commit gate is a bug that must surface");
			assertEquals(0, releases[0], "the background runner, not the refused commit, releases the caller");
		}

		assertFalse(screens.restart);
		assertEquals(installedToken, world.storage().activePointer().contentToken());
	}

	@Test
	void anUngatedSwitchAppliesInlineAndOffersTheRestart() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("switch-game"), temporaryDirectory.resolve("switch-data"));
		SelectedModpackTarget installed = installTarget(storage, "v1");
		SelectedModpackTarget next = target(storage, installed.document(), "v2", 1);
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(PACK).orElse(null);
		storage.selections().put(PACK, next.selection().intent());
		boolean[] released = new boolean[1];

		PackSwitches.switchInstalled(
				storage, next.document(), applied, next.selection().intent(), "Flow", () -> released[0] = true,
				TestEnvironment.noopLoader());

		await(() -> screens.restart || screens.failure != null);
		await(() -> screens.last == RecordingScreens.Kind.RESTORE || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertNull(screens.preview, "nothing unverified or unowned asks the player first");
		assertFalse(released[0], "a committed switch owns the screen instead of releasing it");
		assertTrue(screens.restart);
		assertEquals(next.packTarget().contentToken(), storage.activePointer().contentToken());
	}

	@Test
	void aModOnlySwitchLoadedLiveCompletesWithoutARestartPrompt() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("live-only-game"), temporaryDirectory.resolve("live-only-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget next = updatedZoomify(storage, installed, "v1");
		RecordingLiveMods live = new RecordingLiveMods(storage);

		switchTo(storage, next, live);
		assertTrue(screens.restart, "reviewed live-loaded changes show the post-update summary screen");
		assertEquals(LiveLoadStatus.Kind.LOADED, screens.liveLoad.kind());
		assertEquals(List.of(), live.off, "an update of zoomify is no off");
		assertEquals(1, live.jars.size());
		assertTrue(live.plannedOnOldFiles, "the plan reads the running jars before the commit replaces them");
		assertTrue(live.acceptedBeforeFilesChanged, "Hotwire accepts before AutoModpack modifies the running jars");
		assertFalse(SessionUpdateState.hasAppliedContentNotLoaded(), "the mod paths were loaded live");
		assertEquals(next.packTarget().contentToken(), storage.activePointer().contentToken());
	}

	@Test
	void arrivingModsStartWithThePacksNewConfigOnDisk() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("config-first-game"), temporaryDirectory.resolve("config-first-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget next = updatedZoomify(storage, installed, "v2");
		RecordingLiveMods live = new RecordingLiveMods(storage);

		switchTo(storage, next, live);

		assertEquals(CONFIG + " v2", live.configAtAccept);
		assertTrue(live.acceptedBeforeFilesChanged, "the running jar is still in place when Hotwire accepts");
		assertEquals(next.packTarget().contentToken(), storage.activePointer().contentToken());
	}

	@Test
	void aLiveLoadThatFailedPartWayKeepsLaterChangesFromHotwire() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("lost-game"), temporaryDirectory.resolve("lost-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget second = updatedZoomify(storage, installed, "v1");
		LiveModService halfway = (off, on, jars) -> new LiveModService.Plan() {
			@Override
			public String refusal() {
				return "";
			}

			@Override
			public LiveModService.Result accept() {
				return new LiveModService.Result(false, "Zoomify threw while it was turned on.");
			}
		};

		switchTo(storage, second, halfway);
		assertTrue(screens.restart);

		SelectedModpackTarget third = target(
				storage, second.document(), "v1", 2, Map.of("mods/zoomify-3.jar", modJar("zoomify", "3.0.0")));
		RecordingLiveMods live = new RecordingLiveMods(storage);
		switchTo(storage, third, live);

		assertNull(live.off, "what the game runs after a half-done load is unknown, so Hotwire is not asked");
		assertTrue(screens.restart);
	}

	@Test
	void anOptionsOnlySwitchReloadsOptionsWithoutARestartPrompt() throws Exception {
		World world = world();
		SelectedModpackTarget first = target(world, null, files("options.txt", "version:1\n"), "1.20.1");
		install(world, first);
		SelectedModpackTarget next = target(world, first, files("options.txt", "version:2\n"), "1.20.1");
		AtomicInteger reloads = new AtomicInteger();
		LoaderServices.setLiveReloaders(List.of(new LiveReloader() {
			@Override
			public Phase phase() {
				return Phase.OPTIONS_AND_RESOURCES;
			}

			@Override
			public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
				return changes.containsKey("options.txt") ? Set.of("options.txt") : Set.of();
			}

			@Override
			public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
				if (!changes.containsKey("options.txt")) return Set.of();
				reloads.incrementAndGet();
				return Set.of("options.txt");
			}
		}));

		switchTo(world.storage(), next, null);

		assertEquals(1, reloads.get());
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertFalse(screens.restart);
		assertTrue(screens.completed);
		assertEquals("version:2\n", Files.readString(world.storage().gamePath("options.txt")));
	}

	@Test
	void walkingBackToTheModsTheGameRunsNeedsNoRestartForThem() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("back-game"), temporaryDirectory.resolve("back-data"));
		byte[] first = modJar("zoomify", "1.0.0");
		SelectedModpackTarget installed = installTarget(storage, "v1", Map.of("mods/zoomify-1.jar", first));
		RunningMods
				.booted(List.of(new RunningMods.Jar("mods/zoomify-1.jar", sha1(first), "zoomify", Set.of("zoomify"))));
		SelectedModpackTarget second = updatedZoomify(storage, installed, "v1");
		LiveModService refusing = (off, on, jars) -> new LiveModService.Plan() {
			@Override
			public String refusal() {
				return "Zoomify 2.0.0 adds a mixin config.";
			}

			@Override
			public LiveModService.Result accept() {
				throw new AssertionError("a refused plan is never accepted");
			}
		};

		switchTo(storage, second, refusing);
		assertTrue(screens.restart);

		SelectedModpackTarget back = target(storage, second.document(), "v1", 2, Map.of("mods/zoomify-1.jar", first));
		RecordingLiveMods live = new RecordingLiveMods(storage);
		switchTo(storage, back, live);

		assertNull(live.off, "the game still runs zoomify 1.0.0, which is what the files say again");
		assertTrue(screens.restart);
		assertEquals(LiveLoadStatus.Kind.LOADED, screens.liveLoad.kind());
	}

	@Test
	void goingBackToBeforeThePackAndForwardAgainSwitchesItsModsLive() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("timeline-game"), temporaryDirectory.resolve("timeline-data"));
		byte[] jar = modJar("zoomify", "1.0.0");
		installTarget(storage, "v1", Map.of("mods/zoomify-1.jar", jar));
		long installed = ClientStateJournal.open(storage).head().seq();
		RunningMods.booted(List.of(new RunningMods.Jar("mods/zoomify-1.jar", sha1(jar), "zoomify", Set.of("zoomify"))));
		AskedLiveMods live = new AskedLiveMods();

		goTo(storage, installed - 1, live);
		assertEquals(List.of("zoomify"), live.off);
		// The pack's config leaves too, so a restart stays optional.
		assertTrue(live.on.isEmpty() && live.jars.isEmpty());
		assertEquals(LiveLoadStatus.Kind.LOADED_WITH_OTHER_CHANGES, screens.liveLoad.kind());
		assertFalse(Files.exists(storage.activePath("mods/zoomify-1.jar")));
		assertNull(storage.activePointer(), "no pack is active, as before the install");

		goTo(storage, installed, live);
		assertEquals(List.of("zoomify"), live.on, "the game still holds the mod it turned off");
		assertTrue(live.off.isEmpty() && live.jars.isEmpty());
		assertEquals(LiveLoadStatus.Kind.LOADED_WITH_OTHER_CHANGES, screens.liveLoad.kind());
		assertTrue(Files.isRegularFile(storage.activePath("mods/zoomify-1.jar")));
		assertEquals(PACK, storage.activePointer().modpackId());
	}

	@Test
	void goingBackOverThePlayersOwnModsWaitsForARestart() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("own-game"), temporaryDirectory.resolve("own-data"));
		installZoomify(storage);
		long installed = ClientStateJournal.open(storage).head().seq();
		Path own = storage.gamePath("mods/jade.jar");
		Files.write(own, modJar("jade", "1.0.0"));
		StateRecorder.recordNow(storage);
		AskedLiveMods live = new AskedLiveMods();

		goTo(storage, installed - 1, live);

		assertNull(live.off, "the game loaded jade from the mods folder itself, so nothing is switched half way");
		assertEquals(LiveLoadStatus.UNAVAILABLE, screens.liveLoad);
		assertFalse(Files.exists(own));
		assertTrue(SessionUpdateState.hasAppliedContentNotLoaded());
	}

	@Test
	void aModThePlayerAlsoHasStaysThroughInstallAndRemovalWithoutARestart() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("shared-game"), temporaryDirectory.resolve("shared-data"));
		byte[] shared = modJar("fabric-api", "1.0.0");
		Path own = storage.gamePath("mods/fabric-api.jar");
		Files.createDirectories(own.getParent());
		Files.write(own, shared);
		SelectedModpackTarget installed = installTarget(
				storage, "v1", Map.of("mods/fabric-api.jar", shared, "mods/zoomify-1.jar", modJar("zoomify", "1.0.0")));
		assertArrayEquals(shared, Files.readAllBytes(own));
		RunningMods.booted(
				List.of(
						new RunningMods.Jar(
								"mods/zoomify-1.jar", sha1(modJar("zoomify", "1.0.0")), "zoomify", Set.of("zoomify"))));
		AskedLiveMods live = new AskedLiveMods();

		SelectedModpackTarget next = target(
				storage, installed.document(), "v1", 1,
				Map.of("mods/fabric-api.jar", shared, "mods/zoomify-2.jar", modJar("zoomify", "2.0.0")));
		switchTo(storage, next, live);
		assertEquals(LiveLoadStatus.Kind.LOADED, screens.liveLoad.kind());
		assertEquals(1, live.jars.size(), "only zoomify goes in: the game runs the player's own fabric-api");

		screens.preview = null;
		new PackSession(storage, TestEnvironment.noopLoader(), null, PackSession.Source.offline())
				.removeOrDeactivate(true, "Flow", () -> {}, () -> {});
		await(() -> screens.preview != null || screens.failure != null);
		screens.preview.continueAction().run();
		await(() -> live.off != null && !live.off.isEmpty() || screens.failure != null);
		ClientScenario.awaitSessions();
		assertNull(screens.failure, String.valueOf(screens.failure));
		assertEquals(List.of("zoomify"), live.off);
		assertArrayEquals(shared, Files.readAllBytes(own));
	}

	@Test
	void goingBackToFilesTheGameReloadsReturnsToTheTimeline() throws Exception {
		World world = world();
		SelectedModpackTarget first = target(world, null, files("options.txt", "version:1\n"), "1.20.1");
		install(world, first);
		long before = ClientStateJournal.open(world.storage()).head().seq();
		install(world, target(world, first, files("options.txt", "version:2\n"), "1.20.1"));
		LoaderServices.setLiveReloaders(List.of(new LiveReloader() {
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
		}));

		assertTrue(goTo(world.storage(), before, null), "nothing is left for a restart");
		assertEquals("version:1\n", Files.readString(world.storage().gamePath("options.txt")));
	}

	/** Goes back to one timeline snapshot; true when it ended on the timeline instead of the restart screen. */
	private boolean goTo(ClientStorage storage, long seq, LiveModService live) throws Exception {
		screens.restart = false;
		AtomicBoolean returned = new AtomicBoolean();
		LoaderServices.installLiveMods(live);
		new PackSession(storage, TestEnvironment.noopLoader(), null, PackSession.Source.offline())
				.restoreState(seq, () -> returned.set(true));
		await(() -> screens.restart || returned.get() || screens.failure != null);
		ClientScenario.awaitSessions();
		assertNull(screens.failure, String.valueOf(screens.failure));
		return returned.get();
	}

	/** A live mod service that switches everything and keeps what it was last asked for. */
	private static final class AskedLiveMods implements LiveModService {
		volatile List<String> off;
		volatile List<String> on;
		volatile List<Path> jars;

		@Override
		public Plan plan(List<String> off, List<String> on, List<Path> jars) {
			this.off = off;
			this.on = on;
			this.jars = jars;
			return new Plan() {
				@Override
				public String refusal() {
					return "";
				}

				@Override
				public Result accept() {
					return new Result(true, "All done.");
				}
			};
		}
	}

	@Test
	void hotwireOpeningPromptIsShownInAutoModpackScreenAndAcceptContinuesLive() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("prompt-game"), temporaryDirectory.resolve("prompt-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget next = updatedZoomify(storage, installed, "v1");
		RecordingLiveMods delegate = new RecordingLiveMods(storage);
		boolean[] accepted = new boolean[1];
		LiveModService prompting = new LiveModService() {
			@Override
			public OpeningPrompt openingPrompt() {
				return accepted[0] ? null
						: new OpeningPrompt(
								"Before you use Hotwire", List.of("Hotwire changes mods while the game is running."),
								10, "I understand", () -> accepted[0] = true);
			}

			@Override
			public Plan plan(List<String> off, List<String> on, List<Path> jars) {
				if (!accepted[0]) throw new IllegalStateException("Hotwire planned before its prompt was accepted");
				return delegate.plan(off, on, jars);
			}
		};
		screens.promptAnswer = prompt -> Prompts.HOTWIRE_ACCEPT;

		switchTo(storage, next, prompting);
		assertNotNull(screens.shownPrompt);
		assertEquals(Prompt.Kind.TEXT, screens.shownPrompt.kind());
		assertEquals("Before you use Hotwire", ((Prompt.Literal) screens.shownPrompt.title()).value());
		assertTrue(accepted[0]);
		assertTrue(screens.restart);
		assertEquals(LiveLoadStatus.Kind.LOADED, screens.liveLoad.kind());
		assertEquals(1, delegate.jars.size());
	}

	@Test
	void dismissingHotwireOpeningPromptFallsBackToTheCleanRestartPrompt() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("dismiss-game"), temporaryDirectory.resolve("dismiss-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget next = updatedZoomify(storage, installed, "v1");
		boolean[] accepted = new boolean[1];
		boolean[] planned = new boolean[1];
		LiveModService prompting = new LiveModService() {
			@Override
			public OpeningPrompt openingPrompt() {
				return new OpeningPrompt(
						"Before you use Hotwire", List.of("Hotwire changes mods while the game is running."), 10,
						"I understand", () -> accepted[0] = true);
			}

			@Override
			public Plan plan(List<String> off, List<String> on, List<Path> jars) {
				planned[0] = true;
				throw new AssertionError("plan was asked after the prompt was dismissed");
			}
		};
		screens.promptAnswer = prompt -> Prompts.CANCEL;

		switchTo(storage, next, prompting);
		assertFalse(accepted[0], "dismissing must never accept Hotwire's prompt");
		assertFalse(planned[0], "Hotwire is not planned without consent");
		assertTrue(screens.restart, "an unaccepted change still uses the normal restart prompt");
		assertEquals(LiveLoadStatus.Kind.NOT_ACCEPTED, screens.liveLoad.kind());
		assertEquals("", screens.liveLoad.detail(), "the unaccepted warning is game-wide, not a Hotwire failure");
		assertEquals(Prompt.Kind.TEXT, screens.shownPrompt.kind());
	}

	@Test
	void notReadyHotwireIsRefusedBeforeItsOpeningPrompt() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("notready-game"), temporaryDirectory.resolve("notready-data"));
		SelectedModpackTarget installed = installZoomify(storage);
		SelectedModpackTarget next = updatedZoomify(storage, installed, "v1");
		LiveModService unavailable = new LiveModService() {
			@Override
			public String refusal() {
				return "Hotwire cannot switch mods on this Java.";
			}

			@Override
			public OpeningPrompt openingPrompt() {
				throw new AssertionError("an unavailable Hotwire must not show its opening prompt");
			}

			@Override
			public Plan plan(List<String> off, List<String> on, List<Path> jars) {
				throw new AssertionError("an unavailable Hotwire must not be asked to plan");
			}
		};

		switchTo(storage, next, unavailable);

		assertNull(screens.failure, String.valueOf(screens.failure));
		assertNull(screens.shownPrompt, "no prompt is shown when Hotwire refuses before planning");
		assertTrue(screens.restart);
		assertEquals(LiveLoadStatus.Kind.BLOCKED, screens.liveLoad.kind());
		assertEquals("Hotwire cannot switch mods on this Java.", screens.liveLoad.detail());
	}

	private void switchTo(ClientStorage storage, SelectedModpackTarget target, LiveModService live) throws Exception {
		SelectionIntent applied = new ClientGenerationStore(storage).appliedSelection(PACK).orElse(null);
		storage.selections().put(PACK, target.selection().intent());
		screens.restart = false;
		screens.completed = false;
		screens.preview = null;
		screens.failure = null;
		LoaderServices.installLiveMods(live);
		PackSwitches.switchInstalled(
				storage, target.document(), applied, target.selection().intent(), "Flow", () -> {},
				TestEnvironment.noopLoader());
		await(() -> screens.preview != null || screens.restart || screens.completed || screens.failure != null);
		if (screens.preview != null) screens.preview.continueAction().run();
		await(() -> screens.restart || screens.completed || screens.failure != null);
		assertNull(screens.failure, String.valueOf(screens.failure));
	}

	private static String sha1(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes));
	}

	/** A live mod service that loads everything and records when it was asked. */
	private static final class RecordingLiveMods implements LiveModService {
		private final ClientStorage storage;
		volatile List<String> off;
		volatile List<Path> jars;
		volatile boolean plannedOnOldFiles;
		volatile boolean acceptedBeforeFilesChanged;
		volatile String configAtAccept;

		RecordingLiveMods(ClientStorage storage) {
			this.storage = storage;
		}

		@Override
		public Plan plan(List<String> off, List<String> on, List<Path> jars) {
			this.off = off;
			this.jars = jars;
			plannedOnOldFiles = Files.isRegularFile(storage.activePath("mods/zoomify-1.jar"));
			return new Plan() {
				@Override
				public String refusal() {
					return "";
				}

				@Override
				public Result accept() {
					acceptedBeforeFilesChanged = Files.isRegularFile(storage.activePath("mods/zoomify-1.jar"))
							&& !Files.exists(storage.activePath("mods/zoomify-2.jar"));
					try {
						configAtAccept = Files.readString(storage.gamePath(CONFIG), StandardCharsets.UTF_8);
					} catch (IOException e) {
						throw new UncheckedIOException(e);
					}
					return new Result(true, "All done.");
				}
			};
		}
	}

	private static byte[] jarOf(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (JarOutputStream jar = new JarOutputStream(bytes)) {
			for (var entry : entries.entrySet()) {
				JarEntry file = new JarEntry(entry.getKey());
				file.setTime(0);
				jar.putNextEntry(file);
				jar.write(entry.getValue());
				jar.closeEntry();
			}
		}
		return bytes.toByteArray();
	}

	private static byte[] nestingJar(String modId, byte[] nested) throws IOException {
		String metadata = "{\"schemaVersion\":1,\"id\":\"" + modId
				+ "\",\"version\":\"1.0.0\",\"jars\":[{\"file\":\"META-INF/jars/lib.jar\"}]}";
		return jarOf(
				Map.of("fabric.mod.json", metadata.getBytes(StandardCharsets.UTF_8), "META-INF/jars/lib.jar", nested));
	}

	private static byte[] modJar(String modId, String version) throws IOException {
		String metadata = "{\"schemaVersion\":1,\"id\":\"" + modId + "\",\"version\":\"" + version + "\"}";
		return jarOf(Map.of("fabric.mod.json", metadata.getBytes(StandardCharsets.UTF_8)));
	}

	/** A jar the loader only finds in the mods folder, so a plan that read it copies it there. */
	private static byte[] serviceJar() throws IOException {
		return jarOf(
				Map.of(
						"fabric.mod.json", "{\"id\":\"svc\",\"version\":\"1.0.0\"}".getBytes(StandardCharsets.UTF_8),
						"META-INF/services/" + SERVICE, "x.Y".getBytes(StandardCharsets.UTF_8)));
	}

	private static SelectedModpackTarget installTarget(ClientStorage storage, String content, Map<String, byte[]> mods)
			throws Exception {
		SelectedModpackTarget target = target(storage, null, content, 0, mods);
		try (ModpackApply apply = new ModpackApply(
				target, storage, PackSession.Source.offline(), TestEnvironment.noopLoader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private static SelectedModpackTarget installTarget(ClientStorage storage, String content) throws Exception {
		SelectedModpackTarget target = target(storage, null, content, 0);
		try (ModpackApply apply = new ModpackApply(
				target, storage, PackSession.Source.offline(), TestEnvironment.noopLoader())) {
			ModpackApply.Update prepared = apply.planUpdate(ExistingMods.NONE, AcquisitionView.SILENT);
			apply.apply(apply.consent(prepared, ModpackApply.Consent.APPROVE));
		}
		return target;
	}

	private static SelectedModpackTarget target(ClientStorage storage, PackDocument parent, String content, int version)
			throws Exception {
		return target(storage, parent, content, version, Map.of());
	}

	private static SelectedModpackTarget target(
			ClientStorage storage,
			PackDocument parent,
			String content,
			int version,
			Map<String, byte[]> mods) throws Exception {
		byte[] bytes = (CONFIG + " " + content).getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Flow";
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = "1.20.1";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(
				CONFIG, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(bytes.length), false, HashUtils.sha1(bytes), "0"));
		for (Map.Entry<String, byte[]> mod : mods.entrySet()) {
			ClientObjectStore.storeObject(storage, HashUtils.sha1(mod.getValue()), mod.getValue());
			files.put(
					mod.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(mod.getValue().length), false, HashUtils.sha1(mod.getValue()), "0"));
		}
		group.files = files;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(manifest, parent.ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(
				document, parent == null ? null : SelectionIntent.DEFAULTS, SelectionIntent.DEFAULTS,
				ClientPlatform.LINUX);
	}

	private static SelectedModpackTarget editableTarget(ClientStorage storage, Map<String, byte[]> editableFiles)
			throws Exception {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Flow";
		fields.loader = "fabric";
		fields.loaderVersion = "0.16.0";
		fields.mcVersion = "1.20.1";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> file : editableFiles.entrySet()) {
			ClientObjectStore.storeObject(storage, HashUtils.sha1(file.getValue()), file.getValue());
			files.put(
					file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(file.getValue().length), true, HashUtils.sha1(file.getValue()), "0"));
		}
		group.files = files;
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.DEFAULTS, ClientPlatform.LINUX);
	}

	// --- the review state machine and launch-consent staging ---

	@Test
	void welcomeOpensTheReviewAndConfirmDrainsToCancelledWhenPreparationCannotRun() throws Exception {
		Harness harness = harness(false);

		harness.updater().beginFirstInstallReview();

		assertTrue(harness.actions().reviewActive().getAsBoolean());
		assertFalse(harness.actions().reviewClosed().getAsBoolean());
		assertTrue(harness.updater().answers.firstInstall());

		harness.actions().startConfirmedUpdate().run();

		awaitTrue(() -> harness.actions().reviewClosed().getAsBoolean());
		assertFalse(harness.actions().reviewActive().getAsBoolean());
		assertFalse(screens.waitOpen);
		assertNotEquals(RecordingScreens.Kind.WAITING, screens.last);
	}

	@Test
	void firstInstallConfirmationReachesPreparationInsteadOfBeingRejected() throws Exception {
		Harness harness = harness(false, true);

		harness.updater().beginFirstInstallReview();
		harness.actions().startConfirmedUpdate().run();

		// The failure screen shows before applyApproved's finally closes the review, so wait for both.
		awaitTrue(
				() -> screens.last == RecordingScreens.Kind.FAILURE && harness.actions().reviewClosed().getAsBoolean());
	}

	@Test
	void playerCancelDuringFirstInstallLookupAbortsInsteadOfOpeningTheWarningWelcome() throws Exception {
		Harness harness = harness(false);

		harness.updater().cancelFromPlayer();
		assertThrows(InterruptedException.class, () -> harness.updater().beginFirstInstallReview());

		assertNull(screens.last);
		assertFalse(harness.actions().reviewActive().getAsBoolean());
	}

	@Test
	void cancelConfirmationFromWaitingMarksTheReviewClosedAndClosesTheEngine() throws Exception {
		Harness harness = harness(false);

		harness.updater().beginFirstInstallReview();
		harness.actions().cancelConfirmation().run();

		assertTrue(harness.actions().reviewClosed().getAsBoolean());
		assertFalse(screens.waitOpen);
	}

	@Test
	void playerCancelDuringTheWelcomeEndsTheReviewInsteadOfReopeningIt() throws Exception {
		Harness harness = harness(false);

		harness.updater().beginFirstInstallReview();
		assertTrue(harness.actions().reviewActive().getAsBoolean());

		harness.actions().cancelFromPlayer().run();

		assertTrue(harness.actions().reviewClosed().getAsBoolean());
		assertFalse(harness.actions().reviewActive().getAsBoolean());
		assertEquals(RecordingScreens.Kind.RESTORE, screens.last);

		harness.actions().startConfirmedUpdate().run();
		assertFalse(screens.waitOpen);
		assertNotEquals(RecordingScreens.Kind.WAITING, screens.last);
		assertNotEquals(RecordingScreens.Kind.WELCOME, screens.last);
	}

	@Test
	void cancellingAnApprovedReviewBeforeTheCommitStartsRestoresTheScreenAndClosesTheTransport() throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("approved-cancel-game"), temporaryDirectory.resolve("approved-cancel-data"));
		SelectedModpackTarget target = TestPacks
				.generation(storage, PACK, Map.of(CONFIG, "base"), Set.of(), null, TestPacks.CREATED);
		PlanningGateLoader loader = new PlanningGateLoader();
		OfflineTransport transport = new OfflineTransport();
		PackSession updater = new PackSession(
				storage, loader, target, PackSession.Source.live(connection(), transport));

		updater.beginFirstInstallReview();
		updater.startConfirmedUpdate();
		assertTrue(
				loader.planning.await(30, TimeUnit.SECONDS),
				"the approved review blocks inside planning before start()");

		updater.cancelFromPlayer();
		loader.release.countDown();

		awaitTrue(() -> screens.last == RecordingScreens.Kind.RESTORE);
		assertFalse(screens.waitOpen, "the cancelled flow leaves the waiting screen");
		assertTrue(transport.closes.get() > 0, "the cancelled flow releases its transport");
	}

	@Test
	void aStoppedBackgroundDownloadLeavesTheSourceLookupToTheApprovedUpdate() throws Exception {
		World world = world();
		SelectedModpackTarget target = target(world, null, Target.NEW_CONTENT);
		String sha1 = "ab".repeat(20);
		var item = new ModpackJsons.ModpackContentFields.ModpackContentItem("config/absent.txt", 6, false, sha1, "");
		var missing = new ClientGenerationDiff.ObjectCensus(
				Set.of(sha1), Set.of(), Set.of(sha1), Map.of(), Map.of(sha1, item), List.of(item));
		try (ModpackApply apply = new ModpackApply(
				target, world.storage(), PackSession.Source.live(connection(), new OfflineTransport()),
				world.loader())) {
			assertThrows(
					InterruptedException.class,
					() -> apply.acquisition.acquire(missing, AcquisitionView.SILENT, new AtomicBoolean(true)));
			assertFalse(apply.sources.availability().cancelled());
		}
	}

	@Test
	void closingTheEngineSettlesAnOpenWait() throws Exception {
		Harness harness = harness(false);
		harness.updater().beginFirstInstallReview();
		ScreenManager.waiting(harness.actions()::cancelFromPlayer);
		assertTrue(screens.waitOpen);

		harness.updater().close();

		assertFalse(screens.waitOpen);
		assertEquals(RecordingScreens.Kind.RESTORE, screens.last);
	}

	@Test
	void cleanupConsentFollowsTheReviewState() throws Exception {
		Harness harness = harness(true);

		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertTrue(harness.updater().answers.existingMods().archived().isEmpty());

		harness.updater().beginFirstInstallReview();
		assertTrue(harness.updater().answers.existingMods().archived().isEmpty());
		assertTrue(harness.updater().answers.existingMods().keepExisting());
		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertEquals(1, harness.updater().answers.existingMods().archived().size());
		assertFalse(harness.updater().answers.existingMods().keepExisting());

		harness.actions().setFirstInstallLocalModCleanup().accept(false);
		assertTrue(harness.updater().answers.existingMods().archived().isEmpty());
		assertTrue(harness.updater().answers.existingMods().keepExisting());

		harness.actions().cancelConfirmation().run();
		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		assertTrue(harness.updater().answers.existingMods().archived().isEmpty());
	}

	@Test
	void firstInstallKeepExistingAndLaunchConsentSurviveReselectAndCancel() throws Exception {
		Harness harness = harness(true);
		harness.updater().beginFirstInstallReview();
		assertTrue(screens.lastWelcome.keepExistingMods());
		assertFalse(screens.lastWelcome.launchWritesUnverified());

		harness.actions().setFirstInstallLocalModCleanup().accept(true);
		harness.actions().setLaunchWritesUnverified().accept(true);
		harness.actions().reselectAndPreview().accept(SelectionIntent.ofEnabled(Set.of("main")));

		assertEquals(RecordingScreens.Kind.WELCOME, screens.last);
		assertFalse(screens.lastWelcome.keepExistingMods());
		assertTrue(screens.lastWelcome.launchWritesUnverified());
		assertFalse(harness.updater().answers.existingMods().keepExisting());
		assertEquals(1, harness.updater().answers.existingMods().archived().size());

		harness.actions().cancelConfirmation().run();

		assertTrue(harness.actions().reviewClosed().getAsBoolean());
		assertEquals(RecordingScreens.Kind.RESTORE, screens.last);
		assertFalse(harness.updater().answers.existingMods().keepExisting());
		assertEquals(1, harness.updater().answers.existingMods().archived().size());
		assertEquals(Boolean.TRUE, harness.updater().answers.launchWritesUnverified());
		assertFalse(
				LaunchApplyState.allowsUnverifiedLaunchWrites(harness.storage(), harness.modpackId()),
				"a cancelled review never writes its staged consent");
	}

	@Test
	void launchConsentIsStagedUntilAnApplyCommits() throws Exception {
		Harness harness = harness(false);
		String modpackId = harness.modpackId();

		harness.actions().setLaunchWritesUnverified().accept(true);
		assertFalse(
				LaunchApplyState.allowsUnverifiedLaunchWrites(harness.storage(), modpackId),
				"an unconfirmed tick is not consent");
		assertEquals(Boolean.TRUE, harness.updater().answers.launchWritesUnverified());

		harness.updater().answers.beginPreview();
		assertNull(
				harness.updater().answers.launchWritesUnverified(),
				"a cancelled preview's tick never reaches the next commit");
	}

	@Test
	void anUntouchedLaunchConsentStaysUnset() throws Exception {
		Harness harness = harness(false);

		assertNull(harness.updater().answers.launchWritesUnverified());
		harness.actions().setLaunchWritesUnverified().accept(false);
		assertEquals(Boolean.FALSE, harness.updater().answers.launchWritesUnverified());
		harness.updater().answers.beginPreview();
		assertNull(harness.updater().answers.launchWritesUnverified());
	}

	@Test
	void unverifiedJarGateOnlyAppliesWhenTheFlowCarriesNoLaunchConsent() {
		assertTrue(payload(true, false).requiresUnverifiedGate());
		assertFalse(payload(true, true).requiresUnverifiedGate());
		assertFalse(payload(false, false).requiresUnverifiedGate());
	}

	private static PreviewPayload payload(boolean writesUnverifiedJar, boolean launchWritesUnverified) {
		return new PreviewPayload(
				null, "", "", writesUnverifiedJar ? 1 : 0, null, List.of(), launchWritesUnverified, Set.of(), null,
				() -> {}, () -> {});
	}

	private record Harness(PackSession updater, ReviewConsent actions, ClientStorage storage, String modpackId) {}

	private Harness harness(boolean leftoverMod) throws Exception {
		return harness(leftoverMod, false);
	}

	private Harness harness(boolean leftoverMod, boolean liveConnection) throws Exception {
		ClientStorage storage = TestDataRoot.openWithMods(
				temporaryDirectory.resolve("review-game" + worlds), temporaryDirectory.resolve("review-data" + worlds));
		worlds++;
		if (leftoverMod) Files.writeString(storage.modsDirectory().resolve("leftover.jar"), "not a real mod jar");
		GroupManifest manifest = TestPacks.manifest("test pack", "config/a.txt", "hello");
		SelectedModpackTarget target = SelectedModpackTarget
				.prepareDefault(TestPacks.head(manifest), ClientPlatform.LINUX);
		ConnectionJsons.ConnectionInfo connection = liveConnection
				? new ConnectionJsons.ConnectionInfo(
						InetSocketAddress.createUnresolved("127.0.0.1", 25565),
						InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null)
				: null;
		PackSession updater = new PackSession(
				storage, TestEnvironment.noopLoader(), target,
				connection == null ? PackSession.Source.offline() : PackSession.Source.live(connection, null));
		return new Harness(updater, updater.reviewConsent(), storage, target.manifest().modpackId());
	}

	// --- the durable launch-apply state ---

	@Test
	void unverifiedLaunchWritesDefaultOffAndRoundTrip() throws Exception {
		ClientStorage storage = reviewStorage("consent");
		assertFalse(LaunchApplyState.allowsUnverifiedLaunchWrites(storage, "abc1234"));
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, "abc1234", true);
		assertTrue(LaunchApplyState.allowsUnverifiedLaunchWrites(storage, "abc1234"));
		LaunchApplyState.setAllowsUnverifiedLaunchWrites(storage, "abc1234", false);
		assertFalse(LaunchApplyState.allowsUnverifiedLaunchWrites(storage, "abc1234"));
	}

	private ClientStorage reviewStorage(String name) throws Exception {
		return TestDataRoot.open(
				Files.createDirectory(temporaryDirectory.resolve("game-" + name)),
				Files.createDirectory(temporaryDirectory.resolve("data-" + name)));
	}

	// --- shared plumbing ---

	private SelectedModpackTarget target(World world, SelectedModpackTarget installed, Target kind) throws Exception {
		Map<String, String> files = new LinkedHashMap<>();
		files.put(CONFIG, "base");
		switch (kind) {
			case NEW_CONTENT -> files.put(ADDED, "added");
			case UNVERIFIED_JAR -> files.put(JAR, "jar bytes");
			default -> {
			}
		}
		String mcVersion = kind == Target.MANUAL_VERSION ? "1.20.2" : "1.20.1";
		return target(world, installed, files, mcVersion);
	}

	private static SelectedModpackTarget target(
			World world,
			SelectedModpackTarget installed,
			Map<String, String> files,
			String mcVersion) throws Exception {
		return target(world, installed, files, mcVersion, false);
	}

	private static SelectedModpackTarget target(
			World world,
			SelectedModpackTarget installed,
			Map<String, String> files,
			String mcVersion,
			boolean editable) throws Exception {
		Set<String> editablePaths = editable ? files.keySet() : Set.of();
		return TestPacks.generation(
				world.storage(), PACK, "fabric", "0.16.0", mcVersion, files, editablePaths, installed,
				TestPacks.CREATED.plusSeconds(1));
	}

	private static Map<String, String> files(String... pairs) {
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < pairs.length; index += 2) files.put(pairs[index], pairs[index + 1]);
		return files;
	}

	private static PackSession open(World world, SelectedModpackTarget target, boolean offline) {
		if (offline) {
			return new PackSession(world.storage(), world.loader(), target, PackSession.Source.offline());
		}
		return new PackSession(
				world.storage(), world.loader(), target, PackSession.Source.live(connection(), new OfflineTransport()));
	}

	private static LaunchApply openLaunch(World world, SelectedModpackTarget target, boolean offline) {
		PackSession.Source source = offline ? PackSession.Source.offline()
				: PackSession.Source.live(connection(), new OfflineTransport());
		return new LaunchApply(world.storage(), world.loader(), target, source, PreloadProgress.NOOP);
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				InetSocketAddress.createUnresolved("127.0.0.1", 25565), ModpackConnectionMode.HTTP, null);
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(20);
		}
		fail("condition did not become true in time");
	}

	private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 5_000;
		while (System.currentTimeMillis() < deadline) {
			if (condition.getAsBoolean()) return;
			Thread.sleep(20);
		}
		fail("condition did not become true in time");
	}

	/** Records the screen seam the flows drive; one recorder serves the review, switch and removal cases. */
	private static final class RecordingScreens implements ScreenService {
		enum Kind {
			WAITING, WELCOME, PREVIEW, FAILURE, RESTORE, DOWNLOAD, MANUAL_DOWNLOAD
		}

		volatile Kind last;
		volatile boolean waitOpen;
		volatile ReviewPayload lastWelcome;
		volatile PreviewPayload preview;
		volatile boolean completed;
		volatile boolean restart;
		volatile LiveLoadStatus liveLoad;
		volatile Throwable failure;
		volatile Prompt shownPrompt;
		volatile Function<Prompt, String> promptAnswer = Prompt::closeAnswer;
		volatile Runnable cancelManualDownload;
		volatile ManualDownloadView manualDownload;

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
			preview = payload;
			show(Kind.PREVIEW);
			waitOpen = false;
			return true;
		}

		@Override
		public CompletableFuture<String> show(Prompt prompt) {
			waitOpen = false;
			shownPrompt = prompt;
			if (prompt.kind() == Prompt.Kind.FAILURE || prompt.kind() == Prompt.Kind.PIN_MISMATCH) {
				failure = new IllegalStateException("recorded prompt failure");
				show(Kind.FAILURE);
			}
			return CompletableFuture.completedFuture(promptAnswer.apply(prompt));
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

		@Override
		public void manualDownload(ManualDownloadView view, String modpackName, Runnable onCancel) {
			show(Kind.MANUAL_DOWNLOAD);
			waitOpen = true;
			cancelManualDownload = onCancel;
			manualDownload = view;
		}

		@Override
		public Optional<String> getScreenKind() {
			return Optional.ofNullable(last).map(Kind::name);
		}

		@Override
		public void completeWithoutRestart() {
			completed = true;
		}

		@Override
		public void restart(UpdateType updateType, Changelogs changelogs) {
			restart(updateType, changelogs, LiveLoadStatus.UNAVAILABLE, null);
		}

		@Override
		public void restart(
				UpdateType updateType,
				Changelogs changelogs,
				LiveLoadStatus liveLoad,
				Runnable onContinue) {
			this.liveLoad = liveLoad;
			this.restart = true;
		}

		private void show(Kind kind) {
			last = kind;
		}
	}

	private SelectedModpackTarget installZoomify(ClientStorage storage) throws Exception {
		return installTarget(storage, "v1", Map.of("mods/zoomify-1.jar", modJar("zoomify", "1.0.0")));
	}

	private SelectedModpackTarget updatedZoomify(ClientStorage storage, SelectedModpackTarget installed, String config)
			throws Exception {
		return target(
				storage, installed.document(), config, 1, Map.of("mods/zoomify-2.jar", modJar("zoomify", "2.0.0")));
	}
}
