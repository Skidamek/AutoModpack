package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Held projections, full disks, and stacked in-game actions that still owe work at the next boot.
 */
class CommitCrashHeldTest extends CommitCrashFixtures {
	// ---- held projections, full disks, stacked actions ----

	@Test
	void aHeldLiveFileFinishesAtTheNextBootWithoutReplanningAModsRewrite() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit inGame = HeldFiles.inGame(fixture.storage, path -> path.equals(fixture.storage.gamePath(CONFIG)));
		UpdateCommit.Outcome deferred = inGame
				.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null));
		assertInstanceOf(UpdateCommit.Deferred.class, deferred, String.valueOf(deferred));
		assertArrayEquals(CRLF, Files.readAllBytes(fixture.storage.gamePath(CONFIG)));
		assertFalse(Files.exists(fixture.storage.activePath(CONFIG)));
		UpdateJournal.Cursor owed = new UpdateJournal(fixture.storage).read();
		assertTrue(
				owed.transaction()
						.plan()
						.operations()
						.stream()
						.anyMatch(
								operation -> operation.root() == Root.GAME_DIR
										&& operation.relativePath().equals(CONFIG)));
		write(fixture.storage.gamePath(CONFIG), CRLF);
		assertInstanceOf(UpdateCommit.Applied.class, commits(fixture.storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		})));
		assertArrayEquals(LF, Files.readAllBytes(fixture.storage.gamePath(CONFIG)));
		assertArrayEquals(LF, Files.readAllBytes(fixture.storage.activePath(CONFIG)));
		assertEquals(fixture.target.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);
		assertInstanceOf(UpdateCommit.Idle.class, commits(fixture.storage).run(new UpdateCommit.Recover(null)));
	}

	@Test
	void aFullDiskInAnyLanguageFailsInsteadOfDeferring() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit full = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(fixture.storage.gamePath(CONFIG))) {
					throw new FileSystemException(target.toString(), null, "Brak miejsca na urządzeniu");
				}
			}
		});
		StorageConditions.Stores real = StorageConditions.stores;
		try {
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 4096);
			UpdateExecutionException failure = assertThrows(
					UpdateExecutionException.class, () -> full.run(
							new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
			assertTrue(failure.getMessage().contains("the disk is full"), failure.getMessage());
		} finally {
			StorageConditions.stores = real;
		}
		assertEquals(
				UpdateTransaction.Status.FAILED, new UpdateJournal(fixture.storage).read().transaction().resultStatus);
	}

	@Test
	void aFullDiskFailsWithItsReasonInsteadOfDeferring() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit full = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(fixture.storage.gamePath(CONFIG))) {
					throw new FileSystemException(target.toString(), null, "No space left on device");
				}
			}
		});
		UpdateExecutionException failure = assertThrows(
				UpdateExecutionException.class, () -> full
						.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
		assertTrue(failure.getMessage().contains("the disk is full"), failure.getMessage());
		UpdateTransaction journal = new UpdateJournal(fixture.storage).read().transaction();
		assertEquals(UpdateTransaction.Status.FAILED, journal.resultStatus);
		assertTrue(journal.resultMessage.contains("the disk is full"), journal.resultMessage);
	}

	@Test
	void aHeldProjectionFileLeavesTheTransactionOwedUntilTheNextRecovery() throws Exception {
		Generation fixture = twoGenerations();
		Path held = fixture.storage.activePath(CONFIG);
		UpdateCommit inGame = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws FileSystemException {
				if (target.equals(held)) {
					throw new FileSystemException(
							target.toString(), null,
							"The process cannot access the file because it is being used by another process");
				}
			}
		});
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				inGame.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
		UpdateJournal.Cursor owed = new UpdateJournal(fixture.storage).read();
		assertEquals(UpdateTransaction.Phase.LIVE_APPLIED, owed.phase());
		assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, owed.transaction().resultStatus);
		assertFalse(
				Files.exists(fixture.storage.activePath("mods/old.jar")),
				"the held install does not block the removal that ran before it");
		assertFalse(Files.exists(held));
		assertEquals(fixture.oldTarget.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);

		assertInstanceOf(UpdateCommit.Applied.class, commits(fixture.storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		})));
		assertArrayEquals(LF, Files.readAllBytes(held));
		assertFalse(Files.exists(fixture.storage.activePath("mods/old.jar")));
		assertEquals(fixture.target.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);
	}

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void consecutiveInGameActionsWithAHeldFileConvergeOnTheLatestTargetAtRestart(int actions) throws Exception {
		ClientStorage storage = storage();
		ServerGeneration current = install(storage, 0);
		UpdateCommit inGame = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)));
		byte[] edit = bytes("player edit");
		// The live file, not the projection, is what the running instance holds; the projection stays whole either way.
		for (int action = 1; action <= actions; action++) {
			ServerGeneration next = generation(storage, current, action, action == 1 ? action : 1);
			UpdatePlan plan = stackedPlan(storage, current, next);
			String supersedes = UpdateTestFixtures.pendingId(storage);
			UpdateCommit.Outcome outcome = inGame
					.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), supersedes, null));
			assertInstanceOf(UpdateCommit.Deferred.class, outcome, String.valueOf(outcome));
			assertArrayEquals(bytes(MANAGED, 0), Files.readAllBytes(storage.gamePath(MANAGED)));
			assertArrayEquals(bytes(MOD, 0), Files.readAllBytes(storage.activePath(MOD)));
			UpdateJournal.Cursor owed = new UpdateJournal(storage).read();
			assertEquals(
					List.of(MANAGED),
					owed.transaction()
							.plan()
							.operations()
							.stream()
							.filter(operation -> operation.root() != Root.PROJECTION)
							.map(FileEdit::relativePath)
							.toList());
			assertTrue(owed.started());
			assertFalse(owed.published());
			if (action == 1) {
				assertArrayEquals(bytes(EDITABLE, 1), Files.readAllBytes(storage.gamePath(EDITABLE)));
				write(storage.gamePath(EDITABLE), edit);
			}
			current = next;
		}
		UpdateCommit.Outcome restart = commits(storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		}));
		assertInstanceOf(UpdateCommit.Applied.class, restart, String.valueOf(restart));
		assertArrayEquals(bytes(MANAGED, actions), Files.readAllBytes(storage.gamePath(MANAGED)));
		assertArrayEquals(edit, Files.readAllBytes(storage.gamePath(EDITABLE)));
		assertArrayEquals(bytes(MOD, actions), Files.readAllBytes(storage.activePath(MOD)));
		assertEquals(current.target.packTarget().contentToken(), storage.readActiveState().contentToken);
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertInstanceOf(UpdateCommit.Idle.class, commits(storage).run(new UpdateCommit.Recover(null)));
	}

	@ParameterizedTest
	@ValueSource(strings = {MANAGED, EDITABLE})
	void aHeldFileRewrittenBeforeItsWriteLandedStillGetsTheTarget(String held) throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		UpdateCommit inGame = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(held)));
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				inGame.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null)));
		byte[] rewrite = bytes("rewritten while held");
		write(storage.gamePath(held), rewrite);
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(held, 1), Files.readAllBytes(storage.gamePath(held)));
		assertTrue(
				ClientStateJournal.open(storage)
						.entries()
						.stream()
						.map(ClientStateJournal.Snapshot::tree)
						.anyMatch(
								tree -> tree.files()
										.stream()
										.anyMatch(
												file -> file.path().equals(held)
														&& file.sha1().equals(HashUtils.sha1(rewrite)))));
	}

	@Test
	void aHeldEditableFileStillKeepsTheRunningGamesShutdownWriteWhenReplayedAtBoot() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		UpdateCommit inGame = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(EDITABLE)))
				.gameRunning(true);
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				inGame.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null)));
		assertTrue(storage.sessionWrites().started());

		byte[] shutdownWrite = bytes("a1 saved on exit");
		write(storage.gamePath(EDITABLE), shutdownWrite);
		InGameSession.settle(storage);
		assertTrue(storage.sessionWrites().started(), "launched bases stay until the owed transaction replays");

		assertInstanceOf(
				UpdateCommit.Applied.class, commits(storage).gameRunning(false).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(EDITABLE, 1), Files.readAllBytes(storage.gamePath(EDITABLE)));
		byte[] launchedBase = bytes(EDITABLE, 0);
		var overlay = OverlayRows.row(
				storage, installed.target.manifest().modpackId(), EDITABLE, HashUtils.sha1(launchedBase),
				launchedBase.length);
		assertNotNull(overlay, "the game's exit write is kept against the launched version");
		assertEquals(HashUtils.sha1(shutdownWrite), overlay.state().sha1());
		byte[] targetBase = bytes(EDITABLE, 1);
		assertNull(
				OverlayRows.row(
						storage, installed.target.manifest().modpackId(), EDITABLE, HashUtils.sha1(targetBase),
						targetBase.length));
		assertFalse(storage.sessionWrites().started());
	}

	/**
	 * A player who quits right after an in-game update wrote its files can stop the game before the commit retires its
	 * journal. The next boot finishes that journal and may apply a newer pack right after; the boot after it must run on
	 * the newest files, never put the in-game update's editable files back.
	 */
	@Test
	void anInGameWriteNeverReturnsAfterItsCommittedJournalAndALaterUpdate() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		UpdateCommit quitAtCommitted = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step step) {
				if (step == UpdateCommit.Step.COMMITTED) throw new GameStopped();
			}
		}).gameRunning(true);
		assertThrows(
				GameStopped.class,
				() -> quitAtCommitted.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null)));
		assertEquals(UpdateTransaction.Phase.COMMITTED, new UpdateJournal(storage).read().phase());
		assertFalse(storage.sessionWrites().isEmpty());

		InGameSession.settle(storage);
		assertInstanceOf(
				UpdateCommit.Applied.class, commits(storage).gameRunning(false).run(new UpdateCommit.Recover(null)));
		ServerGeneration newer = generation(storage, next, 2, 2);
		UpdatePlan newerPlan = stackedPlan(storage, next, newer);
		assertInstanceOf(
				UpdateCommit.Applied.class, commits(storage).gameRunning(false)
						.run(new UpdateCommit.Fresh(() -> built(storage, newerPlan, newer.target), null)));
		assertArrayEquals(bytes(EDITABLE, 2), Files.readAllBytes(storage.gamePath(EDITABLE)));

		InGameSession.settle(storage);
		assertArrayEquals(
				bytes(EDITABLE, 2), Files.readAllBytes(storage.gamePath(EDITABLE)),
				"the boot after keeps the newest editable file");
		assertFalse(storage.sessionWrites().started());
	}

	/**
	 * One in-game update writes an editable file; a newer one in the same session finds it held and owes it. The boot
	 * that replays the newer update writes that file, so the boot after must keep it instead of the first update's copy.
	 */
	@Test
	void anInGameWriteNeverReturnsOverTheReplayOfALaterHeldUpdate() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration first = generation(storage, installed, 1, 1);
		UpdatePlan firstPlan = stackedPlan(storage, installed, first);
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
						.gameRunning(true)
						.run(new UpdateCommit.Fresh(() -> built(storage, firstPlan, first.target), null)));
		assertArrayEquals(bytes(EDITABLE, 1), Files.readAllBytes(storage.gamePath(EDITABLE)));
		ServerGeneration second = generation(storage, first, 2, 2);
		UpdatePlan secondPlan = stackedPlan(storage, first, second);
		String supersedes = UpdateTestFixtures.pendingId(storage);
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				HeldFiles
						.inGame(
								storage,
								path -> path.equals(storage.gamePath(MANAGED))
										|| path.equals(storage.gamePath(EDITABLE)))
						.gameRunning(true)
						.run(
								new UpdateCommit.Fresh(
										() -> built(storage, secondPlan, second.target), supersedes, null)));

		InGameSession.settle(storage);
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
						.gameRunning(false)
						.run(new UpdateCommit.Recover(null)),
				"another program can still hold a file after the game exits");
		assertArrayEquals(bytes(EDITABLE, 2), Files.readAllBytes(storage.gamePath(EDITABLE)));
		assertInstanceOf(
				UpdateCommit.Applied.class, commits(storage).gameRunning(false).run(new UpdateCommit.Recover(null)));

		InGameSession.settle(storage);
		assertArrayEquals(
				bytes(EDITABLE, 2), Files.readAllBytes(storage.gamePath(EDITABLE)),
				"the boot after keeps the replayed editable file");
		assertFalse(storage.sessionWrites().started());
	}

	@Test
	void anActionReplacingAJournalWithAnOwedLivePathConvergesOntoItsOwnTarget() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration first = generation(storage, installed, 1, 1);
		UpdatePlan firstPlan = stackedPlan(storage, installed, first);
		assertInstanceOf(
				UpdateCommit.Deferred.class, HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
						.run(new UpdateCommit.Fresh(() -> built(storage, firstPlan, first.target), null)));
		ServerGeneration second = generation(storage, first, 2, 2);
		UpdatePlan secondPlan = stackedPlan(storage, first, second);
		String supersedes = UpdateTestFixtures.pendingId(storage);
		assertInstanceOf(
				UpdateCommit.Deferred.class,
				HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
						.run(
								new UpdateCommit.Fresh(
										() -> built(storage, secondPlan, second.target), supersedes, null)));
		assertArrayEquals(bytes(MOD, 0), Files.readAllBytes(storage.activePath(MOD)));
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(MOD, 2), Files.readAllBytes(storage.activePath(MOD)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(storage.activePath(MANAGED)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(storage.gamePath(MANAGED)));
		assertEquals(second.target.packTarget().contentToken(), storage.readActiveState().contentToken);
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
	}

	@Test
	void aFreshCommitThatDoesNotNameThePendingTransactionLeavesItsJournalAlone() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration first = generation(storage, installed, 1, 1);
		UpdatePlan firstPlan = stackedPlan(storage, installed, first);
		assertInstanceOf(
				UpdateCommit.Deferred.class, HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
						.run(new UpdateCommit.Fresh(() -> built(storage, firstPlan, first.target), null)));
		byte[] journalBefore = Files.readAllBytes(storage.transactionFile());
		ServerGeneration second = generation(storage, first, 2, 2);
		UpdatePlan secondPlan = stackedPlan(storage, first, second);
		UpdateCommit.Outcome stale = commits(storage)
				.run(new UpdateCommit.Fresh(() -> built(storage, secondPlan, second.target), null, cause -> {
					throw new AssertionError("a pending refusal never rebuilds");
				}));
		assertInstanceOf(UpdateCommit.ReplanRequired.class, stale);
		assertEquals(UpdateCommit.PENDING_TRANSACTION, ((UpdateCommit.ReplanRequired) stale).operation());
		assertArrayEquals(journalBefore, Files.readAllBytes(storage.transactionFile()));
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(MANAGED, 1), Files.readAllBytes(storage.gamePath(MANAGED)));
	}

	@Test
	void anOwedJournalSpeaksOnlyTheReleaseCandidateSchema() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
				.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null));
		Set<String> written = keys(JsonParser.parseString(documentLine(storage.transactionFile())), "");
		Set<String> released = new TreeSet<>();
		for (String release : List.of(
				"rc.4-deferred-publication.json", "rc.4-tombstone-delete-failed.json", "rc.5-deferred-publication.json",
				"rc.5-tombstone-delete-failed.json")) {
			try (var fixture = CommitCrashHeldTest.class.getResourceAsStream("journals/" + release)) {
				released.addAll(
						keys(JsonParser.parseString(new String(fixture.readAllBytes(), StandardCharsets.UTF_8)), ""));
			}
		}
		released.addAll(
				Set.of(
						"planDigest", "resultOperation", "resultPath", "planInputs", "planInputs.pinnedModIds",
						"planInputs.syncVersions", "targetSelection", "targetSelection.enabled",
						"targetSelection.disabled", "targetSelection.platform", "expectedPriorSelection",
						"expectedPriorSelection.enabled", "expectedPriorSelection.disabled",
						"expectedPriorSelection.platform", "plan.files", "plan.files[].root",
						"plan.files[].relativePath", "plan.files[].after", "plan.files[].after.sha1",
						"plan.files[].after.size", "plan.files[].before", "plan.files[].before.sha1",
						"plan.files[].before.size", "plan.files[].landed"));
		Set<String> unknown = new TreeSet<>(written);
		unknown.removeAll(released);
		assertTrue(unknown.isEmpty(), "unexpected UpdateTransaction keys written: " + unknown);
		UpdateJournal.Cursor owed = new UpdateJournal(storage).read();
		assertTrue(Set.of(UpdateTransaction.Phase.PLANNED, UpdateTransaction.Phase.PREPARING).contains(owed.phase()));
		assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, owed.transaction().resultStatus);
	}

	private record Generation(
			ClientStorage storage,
			SelectedModpackTarget oldTarget,
			String oldHash,
			SelectedModpackTarget target,
			UpdatePlan plan) {}

	private Generation twoGenerations() throws Exception {
		ClientStorage storage = storage();
		String old = UpdateTestFixtures.store(storage, OLD_JAR);
		SelectedModpackTarget oldTarget = UpdateTestFixtures
				.target(storage, "mods/old.jar", "mod", false, old, OLD_JAR.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(oldTarget, "mods/old.jar", OLD_JAR), oldTarget));
		String lf = UpdateTestFixtures.store(storage, LF);
		var manifest = GroupManifestValidator
				.validate(UpdateTestFixtures.fields(CONFIG, "config", true, lf, LF.length));
		PackDocument document = PackDocument.create(
				manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, oldTarget.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(
				document, SelectionIntent.ofEnabled(Set.of("main")), SelectionIntent.ofEnabled(Set.of("main")),
				ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, lf, LF.length, null),
						PlanRows.operation(Root.PROJECTION, "mods/old.jar", OperationType.DELETE, null, -1, old),
						PlanRows.operation(
								Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, lf, LF.length,
								HashUtils.sha1(CRLF)))
						.stream()
						.sorted(FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(Root.PROJECTION, CONFIG, true, lf, LF.length),
						PlanRows.projected(Root.PROJECTION, "mods/old.jar", false, null, -1),
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, lf, LF.length))
						.stream()
						.sorted(
								Comparator.comparing((FileEdit row) -> row.root().ordinal())
										.thenComparing(FileEdit::relativePath))
						.toList());
		write(storage.gamePath(CONFIG), CRLF);
		return new Generation(storage, oldTarget, old, target, plan);
	}

	private static String documentLine(Path journal) throws IOException {
		return Files.readString(journal, StandardCharsets.UTF_8).split("\n", 2)[0];
	}

	private static Set<String> keys(JsonElement element, String prefix) {
		Set<String> keys = new TreeSet<>();
		if (element.isJsonObject()) {
			for (var entry : element.getAsJsonObject().entrySet()) {
				String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
				keys.add(key);
				keys.addAll(keys(entry.getValue(), key));
			}
		} else if (element.isJsonArray()) {
			for (JsonElement item : element.getAsJsonArray()) keys.addAll(keys(item, prefix + "[]"));
		}
		return keys;
	}

	private static void write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		Files.write(path, bytes);
	}

	private record ServerGeneration(SelectedModpackTarget target, Map<String, byte[]> files) {}

	private static byte[] bytes(String path, int version) {
		return (path + " v" + version).getBytes(StandardCharsets.UTF_8);
	}

	private static ServerGeneration install(ClientStorage storage, int version) throws Exception {
		ServerGeneration installed = generation(storage, null, version, version);
		UpdatePlan plan = stackedPlan(storage, null, installed);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commits(storage).run(new UpdateCommit.Fresh(() -> built(storage, plan, installed.target), null)));
		return installed;
	}

	private static ServerGeneration generation(
			ClientStorage storage,
			ServerGeneration parent,
			int version,
			int editableVersion) throws Exception {
		Map<String, byte[]> files = new LinkedHashMap<>();
		files.put(MOD, bytes(MOD, version));
		files.put(MANAGED, bytes(MANAGED, version));
		files.put(EDITABLE, bytes(EDITABLE, editableVersion));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			String hash = UpdateTestFixtures.store(storage, entry.getValue());
			groupFiles.put(
					entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(entry.getValue().length), entry.getKey().equals(EDITABLE), hash, "0"));
		}
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		SelectionIntent main = SelectionIntent.ofEnabled(Set.of("main"));
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: PackDocument.create(
						manifest, TestPacks.policySha1(manifest),
						Instant.parse("2026-01-01T00:00:00Z").plusSeconds(version),
						parent.target.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return new ServerGeneration(
				SelectedModpackTarget.prepare(document, parent == null ? null : main, main, ClientPlatform.LINUX),
				files);
	}

	private static UpdatePlan stackedPlan(ClientStorage storage, ServerGeneration previous, ServerGeneration next)
			throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> finalState = new ArrayList<>();
		for (var entry : next.files.entrySet()) {
			String path = entry.getKey();
			String hash = HashUtils.sha1(entry.getValue());
			long size = entry.getValue().length;
			finalState.add(PlanRows.projected(Root.PROJECTION, path, true, hash, size));
			if (previous == null || !Arrays.equals(previous.files.get(path), entry.getValue())) {
				operations
						.add(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, size, null));
			}
			if (path.startsWith("mods/")) continue;
			finalState.add(PlanRows.projected(Root.GAME_DIR, path, true, hash, size));
			Path live = storage.gamePath(path);
			byte[] observed = Files.exists(live) ? Files.readAllBytes(live) : null;
			boolean shipped = previous != null && Arrays.equals(previous.files.get(path), entry.getValue());
			if (shipped || Arrays.equals(observed, entry.getValue())) continue;
			operations.add(
					PlanRows.operation(
							Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, size,
							observed == null ? null : HashUtils.sha1(observed)));
		}
		operations.sort(FileEdit.ORDER);
		finalState.sort(
				Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return UpdateTestFixtures.plan(next.target, operations, finalState);
	}

	private static UpdateCommit.Built built(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target)
			throws IOException {
		return new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target);
	}

	private static final class GameStopped extends Error {}
}
