package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.BiPredicate;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.OverlayRows;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Stacked in-game actions on a running game that holds pack files. */
class StackedInGameUpdateTest {
	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
		// These are in-game actions on a game that has been running, so preload is older than the launcher's 5.5 s
		// save-debounce window; otherwise the first launcher switch would wait it out for a launcher that is not there.
		Environment installed = Environment.current();
		Environment.restore(
				new Environment(
						installed.side(), installed.platform(), installed.loader(), installed.mcVersion(),
						installed.loaderVersion(), installed.modVersion(), installed.development(),
						installed.thisModJar(), installed.runsBeforeModsDiscovery(),
						System.currentTimeMillis() - 6_000));
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	private static final String PACK = "abc1234";
	private static final String MANAGED = "config/managed.toml";
	private static final String KEPT = "config/kept.toml";
	private static final String DROPPED = "config/dropped.toml";
	private static final String ADDED = "config/added.toml";
	private static final String FABRIC = "net.fabricmc.fabric-loader";
	private static final String UPDATED_BY_RC10 = "f6ba21d69ed231bba01b6f13127479a268ca9c48";
	private static final String INSTALLED_LOADER = "0.16.0";

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void stackedUpdatesConvergeOnTheLatestTarget(int actions) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action <= actions; action++) {
			latest = generation(instance.storage(), latest, action, INSTALLED_LOADER);
			assertHeld(instance, instance.update(latest));
			assertArrayEquals(
					bytes(KEPT, action), Files.readAllBytes(instance.storage().gamePath(KEPT)),
					"what is not held lands in-game");
		}

		instance.restart();

		assertArrayEquals(bytes(MANAGED, actions), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertArrayEquals(bytes(KEPT, actions), Files.readAllBytes(instance.storage().gamePath(KEPT)));
		assertFalse(
				Files.exists(instance.storage().gamePath(DROPPED)), "the first update's delete is never left behind");
		assertEquals(latest.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	/** Whole instances v5.0.0-rc.10 left behind: an update from "one" to "two" that waits for one file a game holds. */
	@ParameterizedTest
	@ValueSource(strings = {"rc.10-waiting-game-file", "rc.10-waiting-pack-jar"})
	void anUpdateRc10LeftWaitingFinishesAndTakesAnotherChangeOnTop(String fixture) throws Exception {
		ClientScenario finished = rc10(fixture, "finished");
		finished.restart();
		assertEquals(
				Map.of(
						"config/own.txt", "own", "config/held.txt", "two", "config/free.txt", "two", "config/new.txt",
						"two"),
				finished.tree());
		assertEquals("two", Files.readString(finished.storage.activePath("mods/pack.jar")));
		assertEquals(UPDATED_BY_RC10, finished.storage.readActiveState().contentToken);

		ClientScenario undone = rc10(fixture, "undone");
		undone.playing(path -> path.endsWith("held.txt") || path.endsWith("pack.jar"));
		undone.restore(2).restart();
		assertEquals(
				Map.of(
						"config/own.txt", "own", "config/held.txt", "one", "config/free.txt", "one", "config/gone.txt",
						"one"),
				undone.tree());
		assertEquals("one", Files.readString(undone.storage.activePath("mods/pack.jar")));
		assertEquals(
				List.of(Kind.LIVE, Kind.INSTALL, Kind.UPDATE, Kind.RESTORE),
				ClientStateJournal.open(undone.storage)
						.entries()
						.stream()
						.map(ClientStateJournal.Snapshot::kind)
						.toList());
	}

	/** The game v5.0.0-rc.10 updated from "a1" to "a2" while it ran saves what it launched with when it exits. */
	@Test
	void anEditSavedOverAnUpdateRc10MadeInGameIsKept() throws Exception {
		ClientScenario client = rc10("rc.10-in-game-update", "saved");
		client.write("config/editable.toml", "a1 saved on exit").restart();
		assertEquals("a2", client.read("config/editable.toml"));
		assertEquals(
				HashUtils.sha1("a1 saved on exit".getBytes(StandardCharsets.UTF_8)),
				OverlayRows
						.row(
								client.storage, "packaa1", "config/editable.toml",
								HashUtils.sha1("a1".getBytes(StandardCharsets.UTF_8)), 2)
						.state()
						.sha1());
	}

	private ClientScenario rc10(String fixture, String name) throws Exception {
		Path root = temporaryDirectory.resolve(name);
		try (ZipInputStream zip = new ZipInputStream(
				Objects.requireNonNull(StackedInGameUpdateTest.class.getResourceAsStream(fixture + ".zip")))) {
			for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
				ApplyScenariosFixtures.write(root.resolve(entry.getName()), zip.readAllBytes());
			}
		}
		return ClientScenario.open(root);
	}

	@Test
	void aModThatComesBackAtTheRestartIsAlreadyListed() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.write("mods/own.jar", "old");
		client.apply(client.pack(PACK, Map.of(MANAGED, "a")));
		long installed = ClientStateJournal.open(client.storage).head().seq();
		client.write("mods/own.jar", "new").restart();
		client.playing(path -> client.logical(path).equals("mods/own.jar")).restore(installed);
		assertEquals("new", client.read("mods/own.jar"), "the running game holds it");
		assertEquals(Set.of("mods/own.jar"), ExistingMods.scan(client.storage));
		client.restart();
		assertEquals("old", client.read("mods/own.jar"));
	}

	@Test
	void aFileAddedWhileAnotherWasHeldIsGoneOnceAStackedUpdateDropsIt() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget added = generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER, ADDED);
		assertHeld(instance, instance.update(added));
		assertArrayEquals(
				bytes(ADDED, 1), Files.readAllBytes(instance.storage().gamePath(ADDED)),
				"the added file lands in-game");
		SelectedModpackTarget dropped = generation(instance.storage(), added, 2, INSTALLED_LOADER);
		assertHeld(instance, instance.update(dropped));

		instance.restart();

		assertFalse(Files.exists(instance.storage().gamePath(ADDED)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertEquals(dropped.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void aRemovalStackedOnUpdatesRemovesEverythingTheyOwed(int actions) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action < actions; action++) {
			latest = generation(instance.storage(), latest, action, "0.16." + (4 + action));
			assertHeld(instance, instance.update(latest));
		}
		assertInstanceOf(UpdateCommit.Deferred.class, instance.remove());

		instance.restart();

		for (String path : List.of(MANAGED, KEPT, DROPPED)) {
			assertFalse(Files.exists(instance.storage().gamePath(path)), path);
		}
		assertNull(instance.storage().readActiveState());
		assertEquals("0.16." + (3 + actions), instance.launcherVersion(FABRIC));
	}

	@ParameterizedTest
	@CsvSource({"0.16.5 0.16.5, 0.16.5", "0.16.5 0.17.0, 0.17.0", "0.16.5 - 0.17.0, 0.17.0", "0.16.5 -, 0.16.5",
			"0.16.5 remove, 0.16.5", "0.16.5 - remove, 0.16.5", "0.16.5 @1.21.1, 0.16.5",
			"0.16.5 @1.21.1 remove, 0.16.5"})
	void stackedUpdatesEndOnTheLastLoaderSwitch(String actions, String loader) throws Exception {
		List<String> steps = Arrays.asList(actions.split(" "));
		assertEquals(
				loader, endLoader(install(temporaryDirectory.resolve("finished")).unheld(), steps, false),
				"every action finished in-game");
		assertEquals(
				loader, endLoader(install(temporaryDirectory.resolve("held")), steps, true),
				"every action stayed owed until the restart");
	}

	private static String endLoader(HeldInstance instance, List<String> steps, boolean held) throws Exception {
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action <= steps.size(); action++) {
			String step = steps.get(action - 1);
			UpdateCommit.Outcome outcome;
			if (step.equals("remove")) {
				outcome = instance.remove();
			} else {
				latest = generation(instance.storage(), latest, action, step.equals("-") ? null : step);
				outcome = instance.update(latest);
			}
			assertEquals(
					held ? UpdateCommit.Deferred.class : UpdateCommit.Applied.class, outcome.getClass(),
					String.valueOf(outcome));
			if (held) {
				assertEquals(INSTALLED_LOADER, instance.launcherVersion(FABRIC), "the switch waits for the held files");
			}
		}
		if (held) assertTrue(instance.restart().scannedFilesChanged(), "a switch landing at boot relaunches the game");
		return instance.launcherVersion(FABRIC);
	}

	/** Every pair of switches: one the launcher cannot make, or the player turned off, leaves what the one before it made. */
	@Test
	void stackedSwitchesEndWhereRestartingInBetweenEnds() {
		List<String> steps = List.of(
				"0.16.0@1.21.1 synced", "0.16.5@1.21.1 synced", "0.16.5@1.21.4 synced", "9.9.9@1.21.4 synced",
				"@1.21.4 synced", "- synced", "0.16.9@1.21.1 unsynced", "0.16.9@1.21.4 unsynced");
		Set<String> ends = new ConcurrentSkipListSet<>();
		IntStream.range(0, steps.size() * steps.size()).parallel().forEach(pair -> {
			String first = steps.get(pair / steps.size());
			String second = steps.get(pair % steps.size());
			Path directory = temporaryDirectory.resolve("pair-" + pair);
			assertDoesNotThrow(() -> {
				String restarted = switchBoth(install(directory.resolve("restarted")).unheld(), first, second);
				HeldInstance held = install(directory.resolve("held"));
				switchBoth(held, first, second);
				held.restart();
				assertEquals(restarted, launcherVersions(held), first + ", then " + second);
				ends.add(restarted);
			}, first + ", then " + second);
		});
		assertEquals(Set.of("0.16.0@1.21.1", "0.16.0@1.21.4", "0.16.5@1.21.1", "0.16.5@1.21.4"), ends);
	}

	private static String switchBoth(HeldInstance opened, String... steps) throws Exception {
		HeldInstance instance = opened.knowing((uid, version) -> !version.equals("9.9.9"));
		SelectedModpackTarget latest = instance.installed();
		for (int action = 1; action <= steps.length; action++) {
			String[] step = steps[action - 1].split(" ");
			instance.storage().clientConfig().commit(config -> {
				config.syncVersions = step[1].equals("synced");
				return config;
			});
			latest = generation(instance.storage(), latest, action, step[0].equals("-") ? null : step[0]);
			instance.update(latest);
		}
		return launcherVersions(instance);
	}

	private static String launcherVersions(HeldInstance instance) throws Exception {
		return instance.launcherVersion(FABRIC) + "@" + instance.launcherVersion("net.minecraft");
	}

	@ParameterizedTest
	@ValueSource(strings = {"remove", "-"})
	void anOfflineActionCarriesAnOwedSwitchOnAsPlanned(String step) throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget switching = generation(instance.storage(), instance.installed(), 1, "0.16.5@1.21.4");
		assertHeld(instance, instance.update(switching));
		HeldInstance offline = instance.offline();

		assertInstanceOf(
				UpdateCommit.Deferred.class, step.equals("remove") ? offline.remove()
						: offline.update(generation(instance.storage(), switching, 2, null)));
		instance.restart();

		assertEquals("0.16.5", instance.launcherVersion(FABRIC));
		assertEquals("1.21.4", instance.launcherVersion("net.minecraft"));
		assertEquals(step.equals("remove"), instance.storage().readActiveState() == null);
	}

	@Test
	void aReplayThatStopsAfterChangingScannedFilesNamesThem() throws Exception {
		HeldInstance instance = install(temporaryDirectory, "mods/a.txt", "mods/old.txt", "mods/z.txt");
		assertHeld(
				instance,
				instance.update(
						generation(
								instance.storage(), instance.installed(), 1, INSTALLED_LOADER, "mods/a.txt",
								"mods/z.txt")));
		Path blocker = instance.storage().gamePath("mods/z.txt");
		Files.delete(blocker);
		Files.createDirectories(blocker.resolve("inside"));

		UpdateCommit boot = new UpdateCommit(instance.storage());
		assertInstanceOf(UpdateCommit.Deferred.class, boot.run(new UpdateCommit.Recover()));

		assertEquals(List.of("wrote mods/a.txt", "deleted mods/old.txt"), boot.scannedChanges());
		assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
	}

	@Test
	void aStartedApplyNoReplayCanFinishStaysOwedUntilTheNextSyncConverges() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget first = generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER);
		assertHeld(instance, instance.update(first));
		ImmutableFiles.deleteIfExists(instance.storage().objectFile(HashUtils.sha1(bytes(MANAGED, 1))));

		for (int boot = 0; boot < 2; boot++) {
			assertFalse(
					new BootRecovery(instance.storage(), TestEnvironment.noopLoader()).recover().bootAsIs(),
					"the boot goes on to sync");
			assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
		}
		assertArrayEquals(bytes(KEPT, 1), Files.readAllBytes(instance.storage().gamePath(KEPT)));

		SelectedModpackTarget second = generation(instance.storage(), first, 2, INSTALLED_LOADER);
		assertInstanceOf(UpdateCommit.Applied.class, instance.unheld().update(second));

		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(instance.storage().gamePath(MANAGED)));
		assertArrayEquals(bytes(KEPT, 2), Files.readAllBytes(instance.storage().gamePath(KEPT)));
		assertFalse(Files.exists(instance.storage().gamePath(DROPPED)));
		assertFalse(Files.exists(instance.storage().transactionFile()));
		assertEquals(second.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@Test
	void aBootReplayThatFinishesClearsTheDeferredRestartGuard() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget first = generation(instance.storage(), instance.installed(), 1, INSTALLED_LOADER);
		assertHeld(instance, instance.update(first));
		String transactionId = new UpdateJournal(instance.storage()).read().transaction().transactionId;
		assertEquals(
				1, UpdateRecovery.deferredGuard(instance.storage()).evaluateAndRecord(transactionId).restarts(),
				"one deferred restart is on record");

		assertFalse(new BootRecovery(instance.storage(), TestEnvironment.noopLoader()).recover().bootAsIs());

		assertFalse(Files.exists(instance.storage().transactionFile()));
		assertEquals(first.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
		assertEquals(
				1, UpdateRecovery.deferredGuard(instance.storage()).evaluateAndRecord(transactionId).restarts(),
				"a finished replay forgets its deferred restarts");
	}

	@Test
	void aSwitchWhoseLauncherVanishedAfterTheGateFinishesOnceItIsBack() throws Exception {
		HeldInstance instance = install(temporaryDirectory);
		SelectedModpackTarget switching = generation(instance.storage(), instance.installed(), 1, "0.16.5");
		assertHeld(instance, instance.update(switching));
		byte[] launcher = Files.readAllBytes(mmcPack(instance.storage()));
		Files.delete(mmcPack(instance.storage()));

		for (int boot = 0; boot < 2; boot++) {
			assertFalse(new BootRecovery(instance.storage(), TestEnvironment.noopLoader()).recover().bootAsIs());
			assertTrue(Files.exists(instance.storage().transactionFile()), "the started journal stays owed");
		}
		assertArrayEquals(
				bytes(MANAGED, 1), Files.readAllBytes(instance.storage().gamePath(MANAGED)), "the files landed");

		Files.write(mmcPack(instance.storage()), launcher);
		assertTrue(instance.restart().scannedFilesChanged());

		assertEquals("0.16.5", instance.launcherVersion(FABRIC));
		assertEquals(switching.packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void aSwitchWhoseLauncherIsUnusableBeforeTheFirstWriteTouchesNothing(boolean deleted) throws Exception {
		HeldInstance instance = install(temporaryDirectory).unheld();
		UpdateTransaction switching = instance.plan(generation(instance.storage(), instance.installed(), 1, "0.16.5"));
		if (deleted) Files.delete(mmcPack(instance.storage()));
		else Files.writeString(mmcPack(instance.storage()), "{");

		UpdateCommit.Outcome outcome = instance.inGame()
				.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(switching), null));

		assertInstanceOf(UpdateCommit.ReplanRequired.class, outcome, String.valueOf(outcome));
		for (String path : List.of(MANAGED, KEPT, DROPPED)) {
			assertArrayEquals(bytes(path, 0), Files.readAllBytes(instance.storage().gamePath(path)), path);
		}
		assertEquals(
				instance.installed().packTarget().contentToken(), instance.storage().readActiveState().contentToken);
	}

	private static void assertHeld(HeldInstance instance, UpdateCommit.Outcome outcome) throws Exception {
		assertInstanceOf(UpdateCommit.Deferred.class, outcome, String.valueOf(outcome));
		assertArrayEquals(
				bytes(MANAGED, 0), Files.readAllBytes(instance.storage().gamePath(MANAGED)),
				"the held file never moved");
		assertArrayEquals(
				bytes(DROPPED, 0), Files.readAllBytes(instance.storage().gamePath(DROPPED)),
				"the held file never moved");
	}

	private record HeldInstance(
			ClientScenario scenario,
			BiPredicate<String, String> launcherVersionKnown,
			UpdateCommit inGame,
			SelectedModpackTarget installed) {
		ClientStorage storage() {
			return scenario.storage;
		}

		UpdateCommit.Outcome update(SelectedModpackTarget target) throws Exception {
			UpdateTransaction planned = plan(target);
			return inGame.run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(planned, target), null));
		}

		UpdateTransaction plan(SelectedModpackTarget target) throws Exception {
			ApplyPlan.PreparedPlan prepared = TestApplyPath
					.plan(storage(), target, ExistingMods.NONE, scenario.loader, "fabric", true, launcherVersionKnown);
			return UpdateTransaction
					.create(prepared.plan(), target, prepared.overlayDigest(), prepared.plannedAgainst());
		}

		HeldInstance unheld() {
			return new HeldInstance(scenario, launcherVersionKnown, new UpdateCommit(storage()), installed);
		}

		UpdateCommit.Outcome remove() throws Exception {
			ApplyPlan.Removal prepared = TestApplyPath.removal(storage(), scenario.loader, "fabric");
			UpdateTransaction transaction = UpdateTransaction.createRemoval(
					prepared.plan(), ClientPlatform.current(), prepared.expectedPriorIntent(),
					storage().overlayDigest(PACK), prepared.plannedAgainst());
			return inGame.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
		}

		UpdateCommit.Applied restart() throws Exception {
			UpdateCommit boot = new UpdateCommit(storage());
			UpdateCommit.Outcome outcome = boot.run(new UpdateCommit.Recover());
			assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
			assertFalse(Files.exists(storage().transactionFile()));
			assertFalse(Files.exists(storage().legacyIncomingDirectory()));
			assertFalse(Files.exists(storage().legacyBackupDirectory()));
			assertInstanceOf(UpdateCommit.Idle.class, boot.run(new UpdateCommit.Recover()));
			return (UpdateCommit.Applied) outcome;
		}

		String launcherVersion(String uid) throws Exception {
			for (JsonElement component : JsonParser.parseString(Files.readString(mmcPack(storage())))
					.getAsJsonObject()
					.getAsJsonArray("components")) {
				JsonObject object = component.getAsJsonObject();
				if (object.get("uid").getAsString().equals(uid)) return object.get("version").getAsString();
			}
			return null;
		}

		HeldInstance offline() {
			return knowing((uid, version) -> { throw new AssertionError("no network: " + uid + " " + version); });
		}

		HeldInstance knowing(BiPredicate<String, String> known) {
			return new HeldInstance(scenario, known, inGame, installed);
		}
	}

	private static HeldInstance install(Path root, String... extra) throws Exception {
		ClientScenario scenario = ClientScenario.open(root);
		Files.writeString(
				mmcPack(scenario.storage),
				"{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"1.21.1\"},{\"uid\":\""
						+ FABRIC + "\",\"version\":\"" + INSTALLED_LOADER + "\",\"cachedVersion\":\"" + INSTALLED_LOADER
						+ "\"}]}");
		BiPredicate<String, String> versionKnown = (uid, version) -> true;
		SelectedModpackTarget installed = generation(scenario.storage, null, 0, INSTALLED_LOADER, extra);
		HeldInstance outOfGame = new HeldInstance(
				scenario, versionKnown, new UpdateCommit(scenario.storage), installed);
		assertInstanceOf(UpdateCommit.Applied.class, outOfGame.update(installed));
		Set<Path> held = Set.of(scenario.storage.gamePath(MANAGED), scenario.storage.gamePath(DROPPED));
		return new HeldInstance(
				scenario, versionKnown,
				HeldFiles.inGame(
						scenario.storage,
						path -> held.contains(path) || path.startsWith(scenario.storage.modsDirectory())),
				installed);
	}

	private static Path mmcPack(ClientStorage storage) {
		return storage.gameDirectory().toAbsolutePath().getParent().resolve("mmc-pack.json");
	}

	private static byte[] bytes(String path, int version) {
		return (path + " v" + version).getBytes(StandardCharsets.UTF_8);
	}

	private static SelectedModpackTarget generation(
			ClientStorage storage,
			SelectedModpackTarget parent,
			int version,
			String versions,
			String... extra) throws Exception {
		List<String> paths = new ArrayList<>(List.of(MANAGED, KEPT));
		paths.addAll(List.of(extra));
		if (version == 0) paths.add(DROPPED);
		Map<String, String> files = new LinkedHashMap<>();
		for (String path : paths) files.put(path, new String(bytes(path, version), StandardCharsets.UTF_8));
		String[] parts;
		if (versions == null) {
			parts = new String[]{"", ""};
		} else {
			parts = (versions.contains("@") ? versions : versions + "@1.21.1").split("@", -1);
		}
		return TestPacks.generation(
				storage, PACK, versions == null ? "" : "fabric", parts[0], parts[1], files, Set.of(), parent,
				TestPacks.CREATED.plusSeconds(version));
	}
}
