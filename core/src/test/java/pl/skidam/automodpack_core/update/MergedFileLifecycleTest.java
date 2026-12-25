package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * A merged file is the player's own file with the pack's settings in it. Whatever else touches it, such as repair, the
 * timeline, the running game, or turning the pack off, must keep both halves and still know which is which.
 */
class MergedFileLifecycleTest {
	private static final String OPTIONS = "options.txt";
	private static final String FML = "config/fml.toml";
	private static final String OWN_OPTIONS = "version:4000\nfov:0.5\nguiScale:3\nlang:en_us\nresourcePacks:[\"vanilla\"]\n";
	private static final String OWN_FML = "# FML\ncontrol = true\nthreads = 4\n";
	private static final Merge FOV = new Merge(OPTIONS, "fov:0.8\n", true);
	private static final Merge CONTROL = new Merge(FML, "control = false\n", false);

	private record Merge(String path, String patch, boolean editable) {}

	private final String packId = ModpackId.generate();
	private Path gameDir;
	private ClientStorage storage;

	@BeforeEach
	void open(@TempDir Path tempDir) throws Exception {
		gameDir = tempDir.resolve("client");
		Files.createDirectories(gameDir.resolve("config"));
		write(OPTIONS, OWN_OPTIONS);
		write(FML, OWN_FML);
		storage = ClientStorage.open(gameDir);
	}

	// --- Repair ---

	@Test
	void repairLeavesAHealthyPacksMergedFilesAlone() throws Exception {
		sync(FOV, CONTROL);
		// The game saved the same number in its own spelling
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.80"));
		String options = read(OPTIONS);
		SelectedModpackTarget target = target(packId, FOV, CONTROL);

		OfflineRepair.Prepared prepared = new OfflineRepair(storage).inspect(repairOf(target));
		assertTrue(prepared.healthy(), () -> prepared.findings().toString());
		assertEquals(List.of(), prepared.editableResetCandidates());
		assertEquals(options, read(OPTIONS));
	}

	@Test
	void repairPutsAnEnforcedSettingBackAndKeepsTheRestOfTheFile() throws Exception {
		sync(FOV, CONTROL);
		String merged = read(FML);
		write(FML, OWN_FML.replace("threads = 4", "threads = 8"));

		SelectedModpackTarget target = target(packId, FOV, CONTROL);
		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Receipt receipt = repair.apply(repair.inspect(repairOf(target)));
		assertTrue(receipt.complete(), () -> receipt.after().findings().toString());
		assertEquals(1, receipt.repairedMaterializedFiles());
		assertEquals(merged.replace("threads = 4", "threads = 8"), read(FML));

		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_FML.replace("threads = 4", "threads = 8"), read(FML), "repair must keep the receipt current");
	}

	@Test
	void aDamagedMergeFileAndTheSettingItBringsAreRepairedTogether() throws Exception {
		sync(CONTROL);
		String merged = read(FML);
		SelectedModpackTarget target = target(packId, CONTROL);
		Path patch = storage.objectFile(HashUtils.sha1(CONTROL.patch().getBytes(StandardCharsets.UTF_8)));
		ImmutableFiles.deleteIfExists(patch);
		Files.writeString(patch, "control = maybe\n");
		write(FML, OWN_FML);

		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Receipt receipt = repair.apply(repair.inspect(repairOf(target)));
		assertTrue(receipt.complete(), () -> receipt.after().findings().toString());
		assertEquals(merged, read(FML));
	}

	@Test
	void repairPutsBackChangedPresetsOnlyInTheFilesThePlayerPicked() throws Exception {
		Merge presets = new Merge(OPTIONS, "fov:0.8\ngamma:1.0\nresourcePacks:[\"...\",\"file/A.zip\"]\n", true);
		Merge threads = new Merge(FML, "threads = 2\n", true);
		sync(presets, threads);
		String packOptions = read(OPTIONS);
		write(
				OPTIONS,
				packOptions.replace("fov:0.8", "fov:0.6")
						.replace(",\"file/A.zip\"", "")
						.replace("guiScale:3", "guiScale:1"));
		write(FML, read(FML).replace("threads = 2", "threads = 8"));
		String ownFml = read(FML);
		String changedOptions = HashUtils.sha1(Files.readAllBytes(gameDir.resolve(OPTIONS)));
		SelectedModpackTarget target = target(packId, presets, threads);

		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Prepared prepared = repair.inspect(repairOf(target));
		assertTrue(prepared.healthy(), "a changed preset is not damage");
		assertEquals(
				List.of(FML, OPTIONS),
				prepared.editableResetCandidates()
						.stream()
						.map(OfflineRepair.EditableResetCandidate::logicalPath)
						.toList());
		assertTrue(prepared.editableResetCandidates().stream().allMatch(OfflineRepair.EditableResetCandidate::merged));

		OfflineRepair.Receipt receipt = repair.apply(prepared, Set.of(OPTIONS), Set.of());
		assertEquals(1, receipt.resetEditableFiles());
		assertEquals(0, receipt.repairedMaterializedFiles());
		assertEquals(packOptions.replace("guiScale:3", "guiScale:1"), read(OPTIONS), "the rest is the player's");
		assertEquals(ownFml, read(FML), "a file the player did not pick stays");
		assertTrue(
				ClientStateJournal.open(storage)
						.entries()
						.stream()
						.flatMap(entry -> entry.tree().instanceFiles().stream())
						.anyMatch(file -> file.sha1().equals(changedOptions)),
				"the timeline keeps what the player had");
		assertEquals(
				List.of(FML),
				receipt.after()
						.editableResetCandidates()
						.stream()
						.map(OfflineRepair.EditableResetCandidate::logicalPath)
						.toList());

		sync(presets, threads);
		assertEquals(packOptions.replace("guiScale:3", "guiScale:1"), read(OPTIONS));
		assertEquals(ownFml, read(FML));
	}

	// --- Turning the pack off and on ---

	@Test
	void whatThePlayerChangedBackStaysThatWayAfterThePackWasOff() throws Exception {
		Merge both = new Merge(OPTIONS, "fov:0.8\ngamma:1.0\nresourcePacks:[\"...\",\"file/A.zip\"]\n", true);
		sync(both);
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.6").replace(",\"file/A.zip\"", ""));
		String chosen = read(OPTIONS);

		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertFalse(read(OPTIONS).contains("gamma"), "only what the player left in place is taken out");
		sync(both);
		assertEquals(lines(chosen), lines(read(OPTIONS)));

		sync(new Merge(OPTIONS, "fov:0.9\n", true));
		assertTrue(read(OPTIONS).contains("fov:0.9"), "a value the server changed is offered again");
	}

	@Test
	void anotherPackInBetweenDoesNotBringAnOptedOutSettingBack() throws Exception {
		sync(FOV);
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.6"));
		String other = ModpackId.generate();
		ConfigMergeEndToEndTest.commitUpdate(storage, target(other, new Merge(OPTIONS, "guiScale:2\n", true)));
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.6").replace("guiScale:3", "guiScale:2"), read(OPTIONS));
		sync(FOV);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.6"), read(OPTIONS));
	}

	@Test
	void aRememberedOptOutDoesNotKeepAnotherPacksWholeFile() throws Exception {
		sync(FOV);
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.6"));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		String own = read(OPTIONS);

		ConfigMergeEndToEndTest.commitUpdate(storage, wholeFileTarget("fov:1.0\n"));
		assertEquals("fov:1.0\n", read(OPTIONS));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(own, read(OPTIONS));

		sync(FOV);
		assertEquals(own, read(OPTIONS), "the setting stays turned down");
	}

	// --- The timeline ---

	@Test
	void goingBackToBeforeThePackOnlySkipsPresetsThePlayerTurnedDown() throws Exception {
		Merge presets = new Merge(OPTIONS, "fov:0.8\nguiScale:2\nresourcePacks:[\"...\",\"file/A.zip\"]\n", true);
		sync(presets);
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.6"));
		StateRecorder.recordNow(storage);

		restore(1);
		assertEquals(OWN_OPTIONS, read(OPTIONS));
		sync(presets);
		assertEquals(
				OWN_OPTIONS.replace("guiScale:3", "guiScale:2").replace("\"vanilla\"", "\"vanilla\",\"file/A.zip\""),
				read(OPTIONS));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS, read(OPTIONS));
	}

	@Test
	void goingBackToBeforeAnUpdateTouchedThePlayersFileGivesThatFileBack() throws Exception {
		sync(CONTROL);
		long before = ClientStateJournal.open(storage).head().seq();
		sync(CONTROL, FOV);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		restore(before);
		assertEquals(OWN_OPTIONS, read(OPTIONS));
		assertEquals(OWN_FML.replace("true", "false"), read(FML));
	}

	@Test
	void goingBackToWhenAPresetWasInTheFileTakesItUpAgain() throws Exception {
		sync(FOV);
		long untouched = ClientStateJournal.open(storage).head().seq();
		write(OPTIONS, read(OPTIONS).replace("fov:0.8", "fov:0.6"));
		StateRecorder.recordNow(storage);

		restore(untouched);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		ConfigMergeEndToEndTest.commitUpdate(storage, target(ModpackId.generate(), CONTROL));
		sync(FOV);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
	}

	@Test
	void goingBackToAPointWithThePackBringsBackWhatThePackPutThere() throws Exception {
		sync(FOV);
		long withPack = ClientStateJournal.open(storage).head().seq();
		ConfigMergeEndToEndTest.commitRemoval(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.replaceAll(journal.entries().stream().filter(entry -> entry.seq() >= withPack).toList());
		restore(withPack);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));

		sync(FOV);
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS, read(OPTIONS), "the restored file must still know the player's own value");
	}

	@Test
	void aDeletedFileBroughtBackFromTheTimelineStillKnowsThePlayersOwnValues() throws Exception {
		sync(FOV);
		long withPack = ClientStateJournal.open(storage).head().seq();
		sync(FOV, CONTROL);
		Files.delete(gameDir.resolve(OPTIONS));
		sync(FOV, CONTROL);
		assertEquals("fov:0.8\n", read(OPTIONS), "a deleted file starts over from the pack");
		Files.delete(gameDir.resolve(OPTIONS));

		StateRestore.restoreFile(storage, withPack, UpdatePlan.Root.GAME_DIR, OPTIONS);
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS, read(OPTIONS));
		assertEquals(OWN_FML, read(FML));
	}

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void aFileRestoreACrashInterruptedIsFinishedByTheNextLaunch(UpdateCommit.Step crash) throws Exception {
		sync(FOV);
		long withPack = ClientStateJournal.open(storage).head().seq();
		Files.delete(gameDir.resolve(OPTIONS));
		UpdateCommit crashes = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step step) {
				if (step == crash) throw new IllegalStateException("crash");
			}
		});
		// Nothing of the pack's own files changes, so that step is never reached.
		if (crash != UpdateCommit.Step.PROJECTION_CONVERGED) {
			assertThrows(
					IllegalStateException.class,
					() -> StateRestore.restoreFile(storage, crashes, withPack, UpdatePlan.Root.GAME_DIR, OPTIONS));
			new UpdateCommit(storage).run(new UpdateCommit.Recover());
		} else {
			StateRestore.restoreFile(storage, crashes, withPack, UpdatePlan.Root.GAME_DIR, OPTIONS);
		}

		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		assertEquals(ClientStateJournal.Kind.FILE_RESTORE, ClientStateJournal.open(storage).head().kind());
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS, read(OPTIONS), "the file still knows the player's own value");
	}

	@Test
	void aFileRestoredWithoutAPackLeavesThePackThatWaitsForItsInstall() throws Exception {
		sync(FOV);
		long withPack = ClientStateJournal.open(storage).head().seq();
		ConfigMergeEndToEndTest.commitRemoval(storage);
		storage.writePendingInstall("abc1234");
		Files.delete(gameDir.resolve(OPTIONS));

		StateRestore.restoreFile(storage, withPack, UpdatePlan.Root.GAME_DIR, OPTIONS);
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		assertEquals("abc1234", storage.pendingInstallId());
		assertNull(storage.activePointer());
	}

	/** The pack merges into another file, which says nothing about this one. */
	@Test
	void aFileNoPackMergedIsPutBackAfterTheGameSavesOverIt() throws Exception {
		byte[] whole = "from the pack".getBytes(StandardCharsets.UTF_8);
		byte[] patch = FOV.patch().getBytes(StandardCharsets.UTF_8);
		ConfigMergeEndToEndTest.storeCas(storage, whole);
		ConfigMergeEndToEndTest.storeCas(storage, patch);
		ConfigMergeEndToEndTest.commitUpdate(
				storage,
				target(
						packId,
						Map.of(
								OPTIONS, ConfigMergeEndToEndTest.groupFile(patch, true, true), "config/own.cfg",
								ConfigMergeEndToEndTest.groupFile(whole, true, false))));
		long withFile = ClientStateJournal.open(storage).head().seq();
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, FOV), true);
		assertFalse(Files.exists(gameDir.resolve("config/own.cfg")));

		StateRestore.restoreFile(
				storage, new UpdateCommit(storage).gameRunning(true), withFile, UpdatePlan.Root.GAME_DIR,
				"config/own.cfg");
		write("config/own.cfg", "what the game saved");
		InGameSession.settle(storage);
		assertEquals("from the pack", read("config/own.cfg"));
	}

	@Test
	void aRefusedFileRestoreKeepsWhatIsKnownAboutTheFile() throws Exception {
		sync(FOV);
		assertThrows(IOException.class, () -> StateRestore.restoreFile(storage, 1, UpdatePlan.Root.GAME_DIR, OPTIONS));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS, read(OPTIONS));
	}

	// --- Updates while the game runs ---

	@Test
	void settingsChangedAfterAnInGameUpdateAreKept() throws Exception {
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, FOV, CONTROL), true);
		// The game saves what it loaded at launch, with what the player changed since
		write(OPTIONS, OWN_OPTIONS.replace("guiScale:3", "guiScale:1"));
		write(FML, OWN_FML.replace("threads = 4", "threads = 8"));
		InGameSession.settle(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1").replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		assertEquals(OWN_FML.replace("threads = 4", "threads = 8").replace("true", "false"), read(FML));
		assertFalse(storage.sessionWrites().started());

		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1"), read(OPTIONS));
	}

	@Test
	void aGameThatReadTheNewFileKeepsThePlayersOwnValueKnown() throws Exception {
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, CONTROL), true);
		write(FML, read(FML).replace("threads = 4", "threads = 8"));
		InGameSession.settle(storage);
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_FML.replace("threads = 4", "threads = 8"), read(FML));
	}

	@Test
	void aPackTurnedOffInGameLeavesNothingBehindWhenTheGameSavesItsCopy() throws Exception {
		sync(CONTROL);
		String launched = read(FML);
		ConfigMergeEndToEndTest.commitRemoval(storage, true);
		write(FML, launched.replace("threads = 4", "threads = 8"));
		InGameSession.settle(storage);
		assertEquals(OWN_FML.replace("threads = 4", "threads = 8"), read(FML));
	}

	@Test
	void anOptionChangedAfterAPackCameAndWentInOneSessionIsKept() throws Exception {
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, FOV), true);
		ConfigMergeEndToEndTest.commitRemoval(storage, true);
		write(OPTIONS, OWN_OPTIONS.replace("guiScale:3", "guiScale:1"));
		InGameSession.settle(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1"), read(OPTIONS));
	}

	/** The game read the first update's settings, so its save holds them, and they are still the pack's and not the player's. */
	@Test
	void settingsReloadedInGameStayThePacksAfterALaterUpdate() throws Exception {
		LoaderServices.setLiveReloaders(List.of(ConfigMergeEndToEndTest.optionsOnlyReloader(new AtomicInteger())));
		try {
			ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, FOV), true);
		} finally {
			LoaderServices.setLiveReloaders(List.of());
		}
		String reloaded = read(OPTIONS);
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, new Merge(OPTIONS, "fov:0.9\n", true)), true);
		write(OPTIONS, reloaded.replace("guiScale:3", "guiScale:1"));

		InGameSession.settle(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1").replace("fov:0.5", "fov:0.9"), read(OPTIONS));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1"), read(OPTIONS));
	}

	@Test
	void anInGameUpdateThatFinishesAfterTheGameExitsKeepsWhatTheGameSaved() throws Exception {
		UpdateCommit cut = new UpdateCommit(storage).gameRunning(true).beforeProjection(() -> {
			throw new IllegalStateException("the game exits before the pack's jars are swapped");
		});
		SelectedModpackTarget target = target(packId, FOV);
		new ClientGenerationCatalog(storage).record(target.document());
		assertThrows(IllegalStateException.class, () -> ConfigMergeEndToEndTest.commitUpdate(storage, target, cut));
		write(OPTIONS, OWN_OPTIONS.replace("guiScale:3", "guiScale:1"));

		InGameSession.settle(storage);
		new UpdateCommit(storage).gameRunning(false).run(new UpdateCommit.Recover()).requireApplied();
		InGameSession.settle(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1").replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		ConfigMergeEndToEndTest.commitRemoval(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1"), read(OPTIONS));
	}

	@Test
	void anInGameUpdateStoppedByALockedFileKeepsWhatTheGameSaved() throws Exception {
		SelectedModpackTarget target = target(packId, FOV, CONTROL);
		new ClientGenerationCatalog(storage).record(target.document());
		UpdateCommit locked = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(FML))).gameRunning(true);
		assertThrows(Exception.class, () -> ConfigMergeEndToEndTest.commitUpdate(storage, target, locked));
		assertEquals(OWN_OPTIONS.replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		write(OPTIONS, OWN_OPTIONS.replace("guiScale:3", "guiScale:1"));

		InGameSession.settle(storage);
		new UpdateCommit(storage).gameRunning(false).run(new UpdateCommit.Recover()).requireApplied();
		InGameSession.settle(storage);
		assertEquals(OWN_OPTIONS.replace("guiScale:3", "guiScale:1").replace("fov:0.5", "fov:0.8"), read(OPTIONS));
		assertEquals(OWN_FML.replace("true", "false"), read(FML));
	}

	// --- Helpers ---

	private void sync(Merge... merges) throws Exception {
		ConfigMergeEndToEndTest.commitUpdate(storage, target(packId, merges));
	}

	private void restore(long seq) throws Exception {
		new UpdateCommit(storage)
				.run(
						new UpdateCommit.Fresh(
								() -> UpdateCommit.Built.of(StateRestore.buildRestoreTransaction(storage, seq)), null))
				.requireApplied();
	}

	private static OfflineRepair.Request repairOf(SelectedModpackTarget target) {
		return new OfflineRepair.Request(target, Set.of(), null, Set.of());
	}

	private SelectedModpackTarget target(String packId, Merge... merges) throws Exception {
		Map<String, GroupManifest.GroupFile> files = new LinkedHashMap<>();
		for (Merge merge : merges) {
			byte[] patch = merge.patch().getBytes(StandardCharsets.UTF_8);
			ConfigMergeEndToEndTest.storeCas(storage, patch);
			files.put(merge.path(), ConfigMergeEndToEndTest.groupFile(patch, merge.editable(), true));
		}
		return target(packId, files);
	}

	/** Another pack, which ships {@code options.txt} as a normal whole file. */
	private SelectedModpackTarget wholeFileTarget(String content) throws Exception {
		byte[] whole = content.getBytes(StandardCharsets.UTF_8);
		ConfigMergeEndToEndTest.storeCas(storage, whole);
		return target(ModpackId.generate(), Map.of(OPTIONS, ConfigMergeEndToEndTest.groupFile(whole, false, false)));
	}

	private static SelectedModpackTarget target(String packId, Map<String, GroupManifest.GroupFile> files)
			throws Exception {
		GroupManifest manifest = new GroupManifest(
				packId, "Pack", "5.0.0", "fabric", "0.16.0", "1.21.1", Map.of(),
				Map.of(
						"main", new GroupManifest.Group(
								"Main", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(), files)));
		return SelectedModpackTarget.prepareDefault(
				new PackDocument(
						manifest, ContentTree.fromManifest(manifest).token(), GenerationStore.policySha1(manifest),
						Instant.parse("2026-12-20T00:00:00Z"),
						OwnershipLedger.materialize(OwnershipLedger.empty(packId), manifest), ""),
				ClientPlatform.current());
	}

	private String read(String path) throws Exception {
		return Files.readString(gameDir.resolve(path), StandardCharsets.UTF_8);
	}

	private void write(String path, String text) throws Exception {
		Files.writeString(gameDir.resolve(path), text, StandardCharsets.UTF_8);
	}

	private static List<String> lines(String text) {
		return text.lines().sorted().toList();
	}
}
