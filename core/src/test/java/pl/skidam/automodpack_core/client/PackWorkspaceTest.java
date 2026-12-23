package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.host.HostRole;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.InstanceTree;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.CleanUpChoice;
import pl.skidam.automodpack_core.update.TimelinePoint;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The workspace behind the pack screens: preferences, selections, catalogue lookups, timeline snapshots, and the serial write lane. */
class PackWorkspaceTest {
	@TempDir
	Path temporaryDirectory;

	private final List<Runnable> background = new ArrayList<>();
	private final List<Throwable> writeFailures = new ArrayList<>();
	private ClientStorage storage;
	private PackWorkspace workspace;

	@BeforeEach
	void open() throws Exception {
		storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		workspace = new PackWorkspace(
				() -> storage, InstalledPacks.ServerNames.NONE, background::add, writeFailures::add);
	}

	@Test
	void preferencesStartAtTheShippedDefaultsAndRoundTripThroughOneWriteLane() {
		PackWorkspace.Preferences defaults = workspace.preferences();
		assertTrue(defaults.playMusic());
		assertTrue(defaults.autoPruneStorage());
		assertEquals(30, defaults.autoPruneDays());
		assertEquals(List.of(), defaults.pinnedModIds());

		workspace.setMusicEnabled(false);
		workspace.setPinnedModIds(List.of("Beta", "alpha", "beta"));
		assertEquals(1, background.size(), "one drain task serves the whole click burst");
		assertTrue(workspace.preferences().playMusic(), "nothing lands before the shared runner drains");
		drainWrites();

		PackWorkspace.Preferences preferences = workspace.preferences();
		assertFalse(preferences.playMusic());
		assertEquals(List.of("beta", "alpha"), preferences.pinnedModIds(), "pins are canonicalized in click order");
	}

	@Test
	void addingPinsMergesWithTheSavedListInsteadOfReplacingIt() {
		storage.clientConfig().commit(current -> current.withPinnedModIds(List.of("keep", "Alpha")));

		// The screen's copy may still be empty while its scan runs; each add must merge with what is already saved.
		workspace.addPinnedModIds(List.of("Sodium", "keep"));
		workspace.addPinnedModIds(List.of("lithium"));
		assertEquals(1, background.size(), "both adds share the one drain task");
		drainWrites();

		assertEquals(List.of("keep", "alpha", "sodium", "lithium"), workspace.preferences().pinnedModIds());
	}

	@Test
	void aFailedPreferenceWriteReachesTheFailureSinkAndTheLaneKeepsDraining() throws Exception {
		Path configFile = storage.clientConfigFile();
		Files.deleteIfExists(configFile);
		Files.createDirectory(configFile);

		workspace.setMusicEnabled(false);
		drainWrites();

		assertEquals(1, writeFailures.size(), "the failed write is reported instead of only logged");
		assertTrue(workspace.preferences().playMusic(), "a write that failed on disk must not land in memory");

		Files.delete(configFile);
		workspace.setMusicEnabled(false);
		drainWrites();

		assertEquals(1, writeFailures.size(), "the lane still runs writes queued after a failure");
		assertFalse(workspace.preferences().playMusic());
	}

	@Test
	void pendingGroupChangesComparesTheSavedDesireWithTheAppliedSelection() throws Exception {
		SelectedModpackTarget target = install("group01", true);
		InstalledPacks.Pack pack = workspace.installedPack("group01");
		assertNotNull(pack);
		assertFalse(workspace.pendingGroupChanges(pack), "the saved desire is the applied one");

		storage.selections().put("group01", SelectionIntent.ofEnabled(Set.of()));
		assertTrue(workspace.pendingGroupChanges(pack), "a different saved selection is pending work");

		ClientPlatform other = ClientPlatform.current() == ClientPlatform.WINDOWS ? ClientPlatform.LINUX
				: ClientPlatform.WINDOWS;
		storage.selections().put("group01", target.selection().intent().withPlatform(other));
		assertTrue(workspace.pendingGroupChanges(pack), "a platform override is pending work even when the sets match");
	}

	@Test
	void packFactsReadLaunchConsentOriginAndTheSavedSelection() throws Exception {
		SelectedModpackTarget target = install("facts01", true);
		InstalledPacks.Pack pack = workspace.installedPack("facts01");
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("play.example.com:25565"),
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, null);
		ConnectionStore.saveConnection(storage, "facts01", connection);

		workspace.setLaunchWritesUnverified(pack, true);
		drainWrites();
		PackWorkspace.PackFacts facts = workspace.packFacts(pack);
		assertTrue(facts.launchWritesUnverified());
		assertFalse(facts.pendingGroupChanges());
		assertEquals(target.selection().intent(), facts.savedSelection());
		assertEquals("play.example.com", facts.origin(), "the default port is not shown");
	}

	@Test
	void catalogueLookupsSeeTheStagedActivePack() throws Exception {
		SelectedModpackTarget target = install("lookup1", true);

		List<InstalledPacks.Pack> installed = workspace.installed();
		assertEquals(1, installed.size());
		InstalledPacks.Pack pack = workspace.installedPack("lookup1");
		assertNotNull(pack);
		assertTrue(pack.active());
		assertEquals("lookup1", workspace.packName("lookup1"));
		assertEquals("lookup1", workspace.activeModpackId());
		assertEquals(target.document().contentToken(), workspace.activeRecord("lookup1").contentToken());
		assertEquals(target.document().contentToken(), workspace.newestRecord("lookup1").contentToken());
		assertNull(workspace.activeRecord("other1"), "a non-active id has no active record");
	}

	@Test
	void stopSyncingDetachesTheActivePack() throws Exception {
		install("detach1", true);

		workspace.stopSyncing("detach1");

		assertTrue(storage.readActiveState().detached);
		InstalledPacks.Pack pack = workspace.installedPack("detach1");
		assertNotNull(pack);
		assertTrue(pack.detached());
	}

	@Test
	void forgetRemovesAnInactivePackAndItsSelection() throws Exception {
		install("forget1", false);
		assertNotNull(workspace.installedPack("forget1"));

		workspace.forget("forget1");

		assertNull(workspace.installedPack("forget1"));
		assertTrue(storage.selections().get("forget1").isEmpty());
	}

	@Test
	void withoutAnActivePackSharingIsTheGeneratedPacksSwitch() throws Exception {
		assertEquals(new PackWorkspace.SharingState("", "", true), workspace.sharingState());

		workspace.setShared("", false);

		assertEquals(new PackWorkspace.SharingState("", "", false), workspace.sharingState());
		assertEquals(
				PackAbsence.Kind.GENERATED_NOT_SHARED,
				HostRole.open(EnvironmentType.CLIENT, storage.gameDirectory(), null).absence().kind());
	}

	@Test
	void relayConsentIsReadAndWrittenForTheActivePack() throws Exception {
		install("relay01", true);
		assertEquals(new PackWorkspace.SharingState("relay01", "relay01", false), workspace.sharingState());

		workspace.setShared("relay01", true);

		assertEquals(new PackWorkspace.SharingState("relay01", "relay01", true), workspace.sharingState());
	}

	@Test
	void groupNamesFallBackToTheGroupId() {
		GroupManifest manifest = TestPacks.manifest("Main group", "config/a.toml", "hello");
		Map<String, String> names = PackWorkspace.groupNames(manifest);
		assertEquals("main", names.get("main"));
	}

	@Test
	void theTimelineIsNewestFirstAndOnlyForgetOlderShortensIt() throws Exception {
		snapshot("one");
		snapshot("two");

		List<TimelinePoint> points = workspace.timeline();
		assertEquals(2, points.size());
		assertEquals(StateHistory.Restorability.CURRENT, points.get(0).view().restorability());
		assertEquals(
				StateHistory.FileGate.AVAILABLE,
				workspace.stateFileGates(List.of("mods/live.jar")).get("mods/live.jar"));

		long newest = points.get(0).view().snapshot().seq();
		workspace.cleanUp(CleanUpChoice.ONLY_UNNEEDED);
		assertEquals(2, workspace.timeline().size());
		workspace.cleanUp(new CleanUpChoice(newest, Set.of()));

		List<TimelinePoint> kept = workspace.timeline();
		assertEquals(1, kept.size());
		assertEquals(newest, kept.get(0).view().snapshot().seq());
	}

	@Test
	void historyProjectsTheActiveGenerationAndLeavesInactivePacksAtTheHead() throws Exception {
		install("histor1", true);
		PackWorkspace.HistoryView active = workspace.history("histor1");
		assertTrue(active.activePack());
		assertEquals(1, active.journal().size());
		assertEquals(active.journal().get(0).seq(), active.currentSeq());
		assertTrue(active.restorableSeqs().isEmpty());

		install("histor2", false);
		PackWorkspace.HistoryView inactive = workspace.history("histor2");
		assertFalse(inactive.activePack());
		assertEquals(-1, inactive.currentSeq());
		assertTrue(inactive.restorableSeqs().isEmpty());
	}

	/** Between a fetched update and the restart that applies it, the export is what the player has, not what is coming. */
	@Test
	void exportWritesTheInstalledVersionOfAnActivePack() throws Exception {
		SelectedModpackTarget installed = TestPacks.generation(
				storage, "export1", "fabric", "0.16.9", "1.21.1", Map.of("mods/a.jar", "installed"), Set.of(), null,
				TestPacks.CREATED);
		storage.selections().put("export1", installed.selection().intent());
		storage.writeActiveState(new ActivePointer(installed.document(), installed.selection().intent()));
		TestPacks.generation(
				storage, "export1", "fabric", "0.16.9", "1.21.1", Map.of("mods/a.jar", "fetched"), Set.of(), installed,
				null);

		Environment previous = TestEnvironment.swap(
				EnvironmentType.CLIENT, ModPlatform.FABRIC, "fabric", "1.21.1", "0.16.9", "test",
				TestEnvironment.outerJar());
		LauncherPacks packs;
		try {
			packs = workspace.exportPacks(workspace.installedPack("export1"), PlatformSourceLookup.none());
		} finally {
			TestEnvironment.restore(previous);
		}

		Path exports = storage.gameDirectory().resolve("automodpack/exports");
		assertEquals(exports.resolve("export1.mrpack"), packs.mrpack().file());
		assertEquals(exports.resolve("export1.zip"), packs.curseForge().file());
		for (LauncherPacks.Archive archive : List.of(packs.mrpack(), packs.curseForge())) {
			try (ZipFile zip = new ZipFile(archive.file().toFile())) {
				byte[] mod = zip.getInputStream(zip.getEntry("overrides/mods/a.jar")).readAllBytes();
				assertEquals("installed", new String(mod, StandardCharsets.UTF_8));
			}
		}
	}

	@Test
	void serialExecutorReportsFailuresAndKeepsRunningQueuedWrites() {
		List<Runnable> scheduled = new ArrayList<>();
		List<Throwable> failures = new ArrayList<>();
		SerialExecutor executor = new SerialExecutor(scheduled::add, failures::add);
		List<String> ran = new ArrayList<>();

		executor.execute(() -> {
			ran.add("failed");
			throw new IllegalStateException("expected write failure");
		});
		executor.execute(() -> ran.add("after"));
		scheduled.remove(0).run();

		assertEquals(List.of("failed", "after"), ran);
		assertEquals(1, failures.size());
		assertEquals("expected write failure", failures.get(0).getMessage());
	}

	@Test
	void serialExecutorKeepsSubmissionOrderAndSurvivesFailures() {
		List<Runnable> scheduled = new ArrayList<>();
		SerialExecutor executor = new SerialExecutor(scheduled::add);
		List<String> ran = new ArrayList<>();

		executor.execute(() -> ran.add("first"));
		executor.execute(() -> {
			ran.add("second");
			throw new IllegalStateException("expected test failure");
		});
		executor.execute(() -> ran.add("third"));
		assertEquals(List.of(), ran, "nothing runs until the shared runner drains");
		assertEquals(1, scheduled.size(), "one drain task serves the whole burst");

		scheduled.remove(0).run();
		assertEquals(List.of("first", "second", "third"), ran);

		executor.execute(() -> {
			ran.add("fourth");
			executor.execute(() -> ran.add("fifth"));
		});
		executor.execute(() -> ran.add("sixth"));
		scheduled.remove(0).run();
		assertEquals(List.of("first", "second", "third", "fourth", "sixth", "fifth"), ran);
	}

	/** Drains the lane the way the shared screen runner would. */
	private void drainWrites() {
		while (!background.isEmpty()) background.remove(0).run();
	}

	/** One staged generation, saved under a selection; active also makes it the installed pointer. */
	private SelectedModpackTarget install(String modpackId, boolean active) throws Exception {
		SelectedModpackTarget target = TestPacks.generation(
				storage, modpackId, Map.of("config/" + modpackId + ".toml", "hello " + modpackId), Set.of(), null,
				TestPacks.CREATED);
		storage.selections().put(modpackId, target.selection().intent());
		if (active) storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		return target;
	}

	/** Writes one tracked game file and snapshots it, the shape an editor change leaves on the timeline. */
	private void snapshot(String content) throws Exception {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		Path file = storage.gamePath("mods/live.jar");
		Files.createDirectories(file.getParent());
		Files.write(file, bytes);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
		StateHistory.snapshotIfDirty(
				storage, Set.of(new InstanceTree.Key(UpdatePlan.Root.GAME_DIR, "", "mods/live.jar")),
				ClientStateJournal.Kind.LIVE, "", "txn-" + content);
	}
}
