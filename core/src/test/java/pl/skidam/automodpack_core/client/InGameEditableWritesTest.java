package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationReconcile;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.HeldFiles;
import pl.skidam.automodpack_core.update.InGameSession;
import pl.skidam.automodpack_core.update.OverlayRows;
import pl.skidam.automodpack_core.update.SessionWrites;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * An update applied while the game runs writes the new editable files, but the running game still holds what it loaded
 * at launch and may save that back over them before it exits. What it writes is an edit of the launched version, never
 * of the new one: the next boot keeps it against the launched version and puts the server's new file back.
 */
class InGameEditableWritesTest {
	private static final String PACK = "packaa1";
	private static final String OTHER = "packbb1";
	private static final String RELOADED = "config/reloaded.txt";
	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	@Test
	void aFileThePlayerBroughtBackWhilePlayingIsStillThereAfterTheRestart(@TempDir Path root) throws Exception {
		ClientScenario client = ClientScenario.open(root);
		var first = client
				.apply(client.pack("abc1234", Map.of("config/a.txt", "a", "config/b.txt", "b"), "config/b.txt"));
		long installed = ClientStateJournal.open(client.storage).head().seq();
		client.playing(path -> false).apply(client.next(first, Map.of("config/a.txt", "a2")));
		assertFalse(client.exists("config/b.txt"));

		client.restoreFile(installed, "config/b.txt");
		client.restart();
		assertEquals("b", client.read("config/b.txt"));
	}

	@Test
	void aFileThatStillWaitsToBeRemovedStaysEvenWhenItsStoredCopyIsGone() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", G, "g")));
		long installed = ClientStateJournal.open(client.storage).head().seq();
		client.playing(path -> path.equals(client.storage.gamePath(E))).apply(client.next(first, files(G, "g2")));
		assertTrue(client.exists(E), "the held file waits for its removal");
		ImmutableFiles.deleteIfExists(client.storage.objectFile(sha1("a1")));

		client.restoreFile(installed, E);
		client.restart();
		assertEquals("a1", client.read(E));
		assertEquals("g2", client.read(G));
	}

	@Test
	void aRestoredFileOnlySaysItWaitsWhenItsOwnPathIsInUse() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String free = "config/free.txt";
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", free, "f", G, "g")));
		long installed = ClientStateJournal.open(client.storage).head().seq();
		SelectedModpackTarget second = client.apply(client.next(first, files(E, "a2", free, "f", G, "g")));
		client.playing(path -> path.equals(client.storage.gamePath(E))).apply(client.next(second, files(G, "g2")));

		assertFalse(client.restoreFile(installed, free), "it is back although another file still waits");
		assertEquals("f", client.read(free));
		assertTrue(client.restoreFile(installed, E));
		assertEquals("a2", client.read(E));

		client.restart();
		assertEquals("a1", client.read(E));
		assertEquals("f", client.read(free));
	}

	@Test
	void aFileWhoseBytesAreGoneIsRefusedAndTheWaitingChangeStillFinishes() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", G, "g")));
		long installed = ClientStateJournal.open(client.storage).head().seq();
		client.playing(path -> path.equals(client.storage.gamePath(G))).apply(client.next(first, files(G, "g2")));
		assertFalse(client.exists(E));
		ImmutableFiles.deleteIfExists(client.storage.objectFile(sha1("a1")));

		assertThrows(IOException.class, () -> client.restoreFile(installed, E));
		client.restart();
		assertFalse(client.exists(E));
		assertEquals("g2", client.read(G));
	}

	@SuppressWarnings("unchecked")
	private static <T extends Throwable> RuntimeException unchecked(Throwable failure) throws T {
		throw (T) failure;
	}

	@Test
	void anEditOfAFileWrittenBeforeTheDiskFilledUpStays() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", G, "g"), E));
		SelectedModpackTarget second = client.next(first, files(E, "a2", G, "g2"), E);
		client.playing(path -> {
			if (path.equals(client.storage.gamePath(G))) {
				throw unchecked(new FileSystemException(path.toString(), null, "No space left on device"));
			}
			return false;
		}).gameRunning(false);
		assertThrows(Exception.class, () -> client.apply(second));
		assertEquals("a2", client.read(E));

		client.write(E, "mine").restart();
		assertEquals("mine", client.read(E));
	}

	@Test
	void anEditOfAFileWrittenBeforeAnUnreachableOneStays() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String unreachable = "kubejs/pack.txt";
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", unreachable, "g"), E));
		SelectedModpackTarget second = client.next(first, files(E, "a2", unreachable, "g2"), E);
		client.playing(path -> {
			if (path.equals(client.storage.gamePath(unreachable))) {
				try {
					FileTrees.delete(path.getParent());
					Files.createSymbolicLink(path.getParent(), path.getParent());
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
				throw unchecked(new FileSystemException(path.toString(), null, "No space left on device"));
			}
			return false;
		}).gameRunning(false);
		assertThrows(Exception.class, () -> client.apply(second));
		assertEquals("a2", client.read(E));
		Files.delete(client.storage.gamePath("kubejs"));

		client.write(E, "mine").restart();
		assertEquals("mine", client.read(E));
	}

	@Test
	void aFileTheInterruptedChangeGivesToThePackIsNotRestoredBesideIt() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String jar = "mods/own.jar";
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(G, "g")));
		client.write(jar, "own");
		StateHistory.recordModsFolder(client.storage);
		long withJar = ClientStateJournal.open(client.storage).head().seq();
		client.delete(jar);
		interrupt(client, client.next(first, files(G, "g", jar, "from the pack")));

		assertThrows(IOException.class, () -> client.restoreFile(withJar, jar));
		client.restart();
		assertFalse(client.exists(jar));
		assertTrue(Files.exists(client.storage.activePath(jar)));
	}

	@Test
	void anInterruptedChangeThatCanNeverFinishLeavesNothingInTheNextOne() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(G, "g")));
		SelectedModpackTarget lost = client.pack(OTHER, files(E, "lost", G, "lost too"));
		interrupt(client, lost);
		FileTrees.delete(client.storage.generationPackDirectory(OTHER));
		ImmutableFiles.deleteIfExists(client.storage.objectFile(lost.document().policySha1()));

		client.apply(client.next(first, files(G, "g2")));
		client.restart();
		assertEquals("g2", client.read(G));
		assertFalse(client.exists(E));
		assertFalse(Files.exists(client.storage.activePath(E)));
	}

	@Test
	void aRestoredModStillNeedsItsRestartInTheNextChange() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		String jar = "mods/own.jar";
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", G, "g")));
		client.write(jar, "own");
		StateHistory.recordModsFolder(client.storage);
		long withJar = ClientStateJournal.open(client.storage).head().seq();
		client.delete(jar);
		client.playing(path -> path.equals(client.storage.gamePath(G)));
		SelectedModpackTarget second = client.apply(client.next(first, files(E, "a1", G, "g2")));
		client.restoreFile(withJar, jar);
		client.apply(client.next(second, files(E, "a2", G, "g2")));

		UpdateTransaction waiting = new UpdateJournal(client.storage).read().transaction();
		assertTrue(waiting.plan().restartReasons().contains(UpdatePlan.RestartReason.CORRECTED_FILE_LOCATIONS));
	}

	@Test
	void aPackFileRenamedOnlyByCaseWhileItStillWaitsArrivesOnce() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(G, "g")));
		client.playing(path -> path.equals(client.storage.gamePath(G)));
		SelectedModpackTarget second = client.apply(client.next(first, files(G, "g2", "mods/Foo.jar", "jar")));
		assertFalse(Files.exists(client.storage.activePath("mods/Foo.jar")), "the pack files wait behind the held one");
		client.apply(client.next(second, files(G, "g2", "mods/foo.jar", "jar")));

		List<String> arriving = new UpdateJournal(client.storage).read()
				.transaction()
				.plan()
				.files()
				.stream()
				.filter(file -> file.root() == UpdatePlan.Root.PROJECTION && file.after() != null)
				.map(UpdatePlan.FileEdit::relativePath)
				.filter(path -> path.startsWith("mods/"))
				.toList();
		assertEquals(List.of("mods/foo.jar"), arriving);
	}

	/** Journals the change to {@code target} and stops there, like a crash before anything else was written. */
	private static void interrupt(ClientScenario client, SelectedModpackTarget target) throws Exception {
		UpdateTransaction transaction = TestApplyPath
				.updateTransaction(client.storage, target, ExistingMods.NONE, client.loader, "fabric");
		new UpdateJournal(client.storage).write(transaction, UpdateTransaction.Phase.PREPARING);
	}

	@Test
	void theGameSavingItsLaunchedCopyIsKeptAsAnEditOfThatVersionAndTheBootPutsTheUpdateBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1", G, "g"), E));
		client.gameRunning(true);
		client.apply(client.next(launched, files(E, "a2", G, "g"), E));
		assertEquals("a2", client.read(E));
		SessionWrites.Entry written = client.storage.sessionWrites().get(E);
		assertEquals(sha1("a1"), written.baseSha1(), "the base is the version the running game launched with");
		assertEquals(sha1("a2"), written.written().sha1());

		client.write(E, "a1 saved on exit");
		client.gameRunning(false);
		InGameSession.settle(client.storage);

		assertEquals("a2", client.read(E), "the boot runs on the server's new file");
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertNull(OverlayRows.row(client.storage, PACK, E, sha1("a2"), 2), "nothing was edited over the new version");
		assertTrue(client.storage.sessionWrites().isEmpty());

		client.apply(launched);
		assertEquals("a1 saved on exit", client.read(E), "rolling back gives the launched version's edit back");
	}

	@Test
	void aReloadedOptionsFileKeepsTheNextWriteInsteadOfPuttingTheOldUpdateBack() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files("options.txt", "a1"), "options.txt"));
		client.gameRunning(true);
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
				return changes.containsKey("options.txt") ? Set.of("options.txt") : Set.of();
			}
		}));
		try {
			client.apply(client.next(launched, files("options.txt", "a2"), "options.txt"));
		} finally {
			LoaderServices.setLiveReloaders(List.of());
		}
		client.write("options.txt", "a3 edited by the game");
		client.gameRunning(false);
		InGameSession.settle(client.storage);

		assertEquals("a3 edited by the game", client.read("options.txt"));
	}

	@Test
	void anUntouchedWriteSettlesToNothing() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1"), E));
		client.gameRunning(true);
		client.apply(client.next(launched, files(E, "a2"), E));
		client.gameRunning(false);

		InGameSession.settle(client.storage);

		assertEquals("a2", client.read(E));
		assertTrue(client.storage.readOverlayRows(PACK).isEmpty());
		assertTrue(client.storage.sessionWrites().isEmpty());
	}

	@Test
	void aSecondInGameUpdateKeepsTheGamesSaveAgainstTheLaunchedVersion() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1"), E));
		client.gameRunning(true);
		SelectedModpackTarget second = client.apply(client.next(launched, files(E, "a2"), E));
		client.write(E, "a1 saved mid-session");
		client.apply(client.next(second, files(E, "a3"), E));

		assertEquals("a3", client.read(E), "the save was not an edit of a2, so the server's a3 lands");
		assertEquals(
				sha1("a1 saved mid-session"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertNull(OverlayRows.row(client.storage, PACK, E, sha1("a2"), 2));
		SessionWrites.Entry written = client.storage.sessionWrites().get(E);
		assertEquals(sha1("a1"), written.baseSha1(), "stacked writes keep the version the game launched with");
		assertEquals(sha1("a3"), written.written().sha1());
	}

	@Test
	void aRemovalWrittenInGameIsRemovedAgainAtBoot() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1", G, "g"), E));
		client.gameRunning(true);
		client.apply(client.next(launched, files(G, "g")));
		assertNull(client.read(E));

		client.write(E, "a1 saved on exit");
		client.gameRunning(false);
		InGameSession.settle(client.storage);

		assertNull(client.read(E), "the update dropped the file, and the boot keeps it dropped");
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
	}

	@Test
	void anUpdateAppliedBeforeLaunchRecordsNothing() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1"), E));
		client.apply(client.next(launched, files(E, "a2"), E));
		assertFalse(client.storage.sessionWrites().started());
	}

	@Test
	void aLaterCommitKeepsTheGamesSaveWithThePackTheGameLaunched() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack(PACK, files(E, "a1"), E));
		client.gameRunning(true);
		// The switch leaves the identical file alone, so only the launch record still knows the game runs on this pack.
		SelectedModpackTarget other = client.apply(client.pack(OTHER, files(E, "a1"), E));
		client.apply(client.next(other, files(E, "b2"), E));
		client.write(E, "a1 saved on exit");
		client.gameRunning(false);
		InGameSession.settle(client.storage);

		assertEquals("b2", client.read(E));
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertTrue(client.storage.readOverlayRows(OTHER).isEmpty(), "the other pack never ran in this game");
		assertFalse(client.storage.sessionWrites().started());
	}

	@Test
	void aSessionThatWroteNothingIsClearedAtBoot() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1", G, "g1"), E));
		client.gameRunning(true);
		client.apply(client.next(launched, files(E, "a1", G, "g2"), E));
		assertTrue(client.storage.sessionWrites().started());
		assertTrue(client.storage.sessionWrites().isEmpty());
		client.gameRunning(false);

		InGameSession.settle(client.storage);

		assertFalse(client.storage.sessionWrites().started());
	}

	@Test
	void aReloadedFileDoesNotForgetWhatTheGameLaunchedAnotherWith() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", RELOADED, "r1"), E, RELOADED));
		client.playing(path -> path.equals(client.storage.gamePath(E)));
		reloading(() -> client.apply(client.next(first, files(E, "a2", RELOADED, "r2"), E, RELOADED)));

		client.write(E, "a1 saved on exit").restart();
		assertEquals("a2", client.read(E));
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
	}

	@Test
	void aReloadedFileDoesNotForgetWhichPackTheGameLaunched() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack(PACK, files(E, "a1", RELOADED, "r1"), E, RELOADED));
		client.playing(path -> false);
		SelectedModpackTarget other = client.pack(OTHER, files(E, "a1", RELOADED, "r2"), E, RELOADED);
		reloading(() -> client.apply(other));
		client.apply(client.next(other, files(E, "b2", RELOADED, "r2"), E, RELOADED));

		client.write(E, "a1 saved on exit").restart();
		assertEquals("b2", client.read(E));
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertTrue(client.storage.readOverlayRows(OTHER).isEmpty(), "the other pack never ran in this game");
	}

	/** After a reload the game holds that version, so what it saves over a later one is an edit of the reloaded version. */
	@Test
	void whatTheGameSavesAfterAReloadIsAnEditOfTheReloadedVersion() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		client.apply(client.pack(PACK, files(E, "a1", RELOADED, "r1"), E, RELOADED));
		client.playing(path -> false);
		SelectedModpackTarget other = client.pack(OTHER, files(E, "a2", RELOADED, "r2"), E, RELOADED);
		reloading(() -> client.apply(other));
		client.apply(client.next(other, files(E, "a2", RELOADED, "r3"), E, RELOADED));

		client.write(RELOADED, "r2 saved on exit").restart();
		assertEquals("r3", client.read(RELOADED));
		assertEquals(
				sha1("r2 saved on exit"),
				OverlayRows.row(client.storage, OTHER, RELOADED, sha1("r2"), 2).state().sha1());
	}

	/** Another program can keep a file after the game exits, so the next game starts on the old version of that one only. */
	@Test
	void theNextGameStartsOnTheOldVersionOfAFileThatStillWaits() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1", RELOADED, "r1"), E, RELOADED));
		client.playing(path -> true);
		SelectedModpackTarget second = client.apply(client.next(first, files(E, "a2", RELOADED, "r2"), E, RELOADED));
		InGameSession.settle(client.storage);
		HeldFiles.inGame(client.storage, path -> path.equals(client.storage.gamePath(E)))
				.gameRunning(false)
				.run(new UpdateCommit.Recover());
		InGameSession.settle(client.storage);
		assertEquals("a1", client.read(E));
		assertEquals("r2", client.read(RELOADED));

		client.playing(path -> path.equals(client.storage.gamePath(E)));
		client.apply(client.next(second, files(E, "a3", RELOADED, "r3"), E, RELOADED));
		client.write(E, "a1 saved on exit").write(RELOADED, "r2 saved on exit").restart();
		assertEquals("a3", client.read(E));
		assertEquals("r3", client.read(RELOADED));
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertEquals(
				sha1("r2 saved on exit"),
				OverlayRows.row(client.storage, PACK, RELOADED, sha1("r2"), 2).state().sha1());
	}

	/** A boot can find a file in use too, and that game starts on the old version of it just the same. */
	@Test
	void anEditOfAFileAnUpdateAtBootCouldNotWriteIsKept() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget first = client.apply(client.pack(PACK, files(E, "a1"), E));
		client.playing(path -> path.equals(client.storage.gamePath(E))).gameRunning(false);
		client.apply(client.next(first, files(E, "a2"), E));
		assertEquals("a1", client.read(E));

		client.write(E, "a1 edited").restart();
		assertEquals("a2", client.read(E));
		assertEquals(sha1("a1 edited"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
	}

	private interface Change {
		void make() throws Exception;
	}

	/** Makes a change in a game that reads {@link #RELOADED} again right after the change wrote it. */
	private static void reloading(Change change) throws Exception {
		LoaderServices.setLiveReloaders(List.of(new LiveReloader() {
			@Override
			public Phase phase() {
				return Phase.CONFIGS;
			}

			@Override
			public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
				return changes.containsKey(RELOADED) ? Set.of(RELOADED) : Set.of();
			}

			@Override
			public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
				return claim(gameDirectory, changes);
			}
		}));
		try {
			change.make();
		} finally {
			LoaderServices.setLiveReloaders(List.of());
		}
	}

	@Test
	void respelledSessionWritesFoldToOneEntry() {
		SessionWrites session = SessionWrites
				.launched(List.of(new SessionWrites.Base(PACK, "config/Mod.cfg", sha1("a1"), 2)), Map.of())
				.plus(Map.of("config/Mod.cfg", new UpdatePlan.FileState(sha1("a2"), 2, true)), Set.of())
				.plus(Map.of("config/mod.cfg", new UpdatePlan.FileState(sha1("a3"), 2, true)), Set.of());
		assertEquals(1, session.entries().size());
		assertEquals(sha1("a3"), session.get("config/Mod.cfg").written().sha1());
		assertEquals(sha1("a3"), session.get("config/mod.cfg").written().sha1());
		assertEquals(sha1("a1"), session.get("config/mod.cfg").baseSha1());
	}

	@Test
	void missingCasDuringSettleRetainsSessionEntrySoNextReconcileDoesNotMislabelNewVersion() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget launched = client.apply(client.pack(PACK, files(E, "a1", G, "g1"), E));
		client.gameRunning(true);
		SelectedModpackTarget second = client.apply(client.next(launched, files(E, "a2", G, "g1"), E));
		client.write(E, "a1 saved on exit");
		client.gameRunning(false);

		Path missingObject = client.storage.objectFile(sha1("a2"));
		missingObject.toFile().setWritable(true);
		Files.delete(missingObject);
		Path activeCopy = client.storage.activePath(E);
		activeCopy.toFile().setWritable(true);
		Files.delete(activeCopy);

		InGameSession.settle(client.storage);

		assertTrue(client.storage.sessionWrites().started(), "unrestored entry stays in session");
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
		assertNull(OverlayRows.row(client.storage, PACK, E, sha1("a2"), 2));

		// A later reconcile while the game's bytes are still on disk must not mislabel them as an edit of a2.
		SelectedModpackTarget third = client.next(second, files(E, "a3", G, "g2"), E);
		ClientGenerationDiff.Result observed = ClientGenerationInventory
				.plan(client.storage, third, new ClientConfigJsons.ClientConfigFieldsV3());
		ClientGenerationReconcile.reconcile(client.storage, observed);
		assertNull(OverlayRows.row(client.storage, PACK, E, sha1("a2"), 2));
		assertEquals(sha1("a1 saved on exit"), OverlayRows.row(client.storage, PACK, E, sha1("a1"), 2).state().sha1());
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}
}
