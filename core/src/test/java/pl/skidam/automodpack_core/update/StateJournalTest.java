package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.json.AppendLog;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.LiveIdentity;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The instance timeline: append-only snapshots, their folds, restores, checkouts, rc.7 migration, and pruning. The
 * timeline is unique state, so a corrupt line is set aside whole and a failed migration leaves the original untouched.
 */
class StateJournalTest {
	@TempDir
	Path temporaryDirectory;

	private static final int SNAPSHOTS = 2_000;
	private static final int FILES = 300;

	// ---- snapshots, folds, and restores ----

	@Test
	void snapshotsRoundTripAndShareIdenticalTrees() throws Exception {
		ClientStorage storage = storage();
		InstanceTree tree = InstanceTree
				.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "mods/a.jar", hash("a"), 1)));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(tree, Kind.LIVE, "", "txn-1");
		journal.append(tree, Kind.INSTALL, "abc1234", "txn-2");
		assertThrows(
				Exception.class, () -> journal.append(
						new Snapshot(2, Kind.UPDATE, "abc1234", "txn-3", Instant.parse("2026-09-18T00:00:00Z"), tree)));
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		assertEquals(2, entries.size());
		assertEquals(Kind.LIVE, entries.get(0).kind());
		assertEquals(tree.sha1(), entries.get(1).treeSha1());
		assertEquals(tree.sha1(), entries.get(0).tree().sha1());
	}

	@Test
	void aLineProvenOnceStillFailsWhenItsRowsChange() throws Exception {
		ClientStorage storage = storage();
		InstanceTree tree = InstanceTree
				.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "mods/a.jar", hash("a"), 1)));
		ClientStateJournal.open(storage).append(tree, Kind.LIVE, "", "txn-1");
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
		Path journal = storage.stateHistoryJournalFile();
		Files.writeString(
				journal, Files.readString(journal, StandardCharsets.UTF_8).replace(hash("a"), hash("b")),
				StandardCharsets.UTF_8);
		ClientStorageMutation.keep(storage, ClientStateJournal.class, null);
		assertTrue(ClientStateJournal.open(storage).entries().isEmpty());
	}

	@Test
	void dirtySnapshotThenAfterAndForgetOlder() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.modsDirectory());
		byte[] bytes = "player-mod".getBytes(StandardCharsets.UTF_8);
		Files.write(storage.gamePath("mods/player.jar"), bytes);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		StateHistory.snapshotIfDirty(
				storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.LIVE, "", "before");
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
		StateHistory.snapshotIfDirty(
				storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.LIVE, "", "before");
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
		byte[] changed = "changed".getBytes(StandardCharsets.UTF_8);
		Files.write(storage.gamePath("mods/player.jar"), changed);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(changed), changed);
		StateHistory.snapshotIfDirty(
				storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.UPDATE, "abc1234", "after");
		assertEquals(2, ClientStateJournal.open(storage).entries().size());
		StateHistory.cleanUp(storage);
		assertEquals(2, ClientStateJournal.open(storage).entries().size());
		StateHistory.forgetOlder(storage, 2);
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
		assertEquals(Kind.UPDATE, ClientStateJournal.open(storage).entries().get(0).kind());
	}

	@Test
	void viewsMarkOnlyTheNewestMatchingEntryCurrent() throws Exception {
		ClientStorage storage = storage();
		Set<Key> extra = Set.of(new Key(Root.GAME_DIR, "", "mods/a.jar"));
		writeTrackedObject(storage, "one");
		StateHistory.snapshotIfDirty(storage, extra, Kind.INSTALL, "abc1234", "txn-1");
		writeTrackedObject(storage, "two");
		StateHistory.snapshotIfDirty(storage, extra, Kind.UPDATE, "abc1234", "txn-2");
		writeTrackedObject(storage, "one");
		StateHistory.snapshotIfDirty(storage, extra, Kind.RESTORE, "abc1234", "txn-3");
		List<StateHistory.SnapshotView> views = StateHistory.views(storage);
		assertEquals(3, views.size());
		assertEquals(StateHistory.Restorability.READY, views.get(0).restorability());
		assertEquals(StateHistory.Restorability.READY, views.get(1).restorability());
		assertEquals(StateHistory.Restorability.CURRENT, views.get(2).restorability());
		assertEquals(1, views.get(1).restoreDiff().size());
		assertEquals(3, views.get(1).restoreDiff().get(0).after().size());
		assertEquals(0, views.get(1).missingObjects());
		assertEquals(3, views.get(1).treeBytes());
	}

	@Test
	void goingBackAndForthBetweenTwoStatesMovesNoRow() throws Exception {
		ClientStorage storage = storage();
		Set<Key> extra = Set.of(new Key(Root.GAME_DIR, "", "mods/a.jar"));
		writeTrackedObject(storage, "oldest");
		StateHistory.snapshotIfDirty(storage, extra, Kind.UPDATE, "abc1234", "txn-0");
		writeTrackedObject(storage, "before");
		StateHistory.snapshotIfDirty(storage, extra, Kind.LIVE, "abc1234", "txn-1");
		writeTrackedObject(storage, "installed");
		StateHistory.snapshotIfDirty(storage, extra, Kind.INSTALL, "abc1234", "txn-1");
		for (int round = 0; round < StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS; round++) {
			boolean toBefore = round % 2 == 0;
			UpdateTestFixtures.restore(storage, toBefore ? 2 : 3);
			List<StateHistory.TimelineState> states = StateHistory.states(StateHistory.views(storage));
			assertEquals(
					List.of(Kind.INSTALL, Kind.LIVE, Kind.UPDATE),
					states.stream().map(state -> state.origin().snapshot().kind()).toList());
			assertEquals(StateHistory.Restorability.CURRENT, states.get(toBefore ? 1 : 0).latest().restorability());
		}
		Instant expired = Instant.now().plus(StateHistory.AUTO_PRUNE_MAX_AGE).plusSeconds(60);
		assertEquals(0, StateHistory.autoPrune(storage, expired).prunedSnapshots());
		writeTrackedObject(storage, "before");
		StateHistory.snapshotIfDirty(storage, extra, Kind.REMOVAL, "abc1234", "txn-2");
		assertEquals(3, StateHistory.states(StateHistory.views(storage)).size());
	}

	/** A timeline from 5.0.0-rc.10 never says which mods the player had, so it must not claim they are new or delete them. */
	@Test
	void aTimelineFromBeforeModsWereRecordedLeavesTheUnrecordedOnesAlone() throws Exception {
		ClientStorage storage = storage();
		try (InputStream fixture = StateJournalTest.class.getResourceAsStream("journals/rc.10-timeline.jsonl")) {
			Files.createDirectories(storage.stateHistoryJournalFile().getParent());
			Files.write(storage.stateHistoryJournalFile(), fixture.readAllBytes());
		}
		Path own = storage.gamePath("mods/own.jar");
		Files.createDirectories(own.getParent());
		Files.writeString(own, "own", StandardCharsets.UTF_8);

		StateHistory.recordModsFolder(storage);
		StateHistory.recordModsFolder(storage);

		List<StateHistory.SnapshotView> views = StateHistory.views(storage);
		assertEquals(6, views.size());
		assertTrue(views.get(5).snapshot().modsFolder());
		assertTrue(views.get(5).unchanged());
		assertEquals(List.of(), views.get(0).restoreDiff());
		List<StateHistory.TimelineState> states = StateHistory.states(views);
		assertEquals(List.of(2L, 1L), states.stream().map(state -> state.origin().snapshot().seq()).toList());
		assertEquals(StateHistory.Restorability.CURRENT, states.get(1).latest().restorability());

		UpdateTestFixtures.restore(storage, 1);
		assertEquals("own", Files.readString(own, StandardCharsets.UTF_8));

		Files.writeString(storage.gamePath("mods/added.jar"), "added", StandardCharsets.UTF_8);
		StateHistory.recordModsFolder(storage);
		long added = ClientStateJournal.open(storage).head().seq();
		assertEquals(3, StateHistory.states(StateHistory.views(storage)).size());
		UpdateTestFixtures.restore(storage, 6);
		assertFalse(Files.exists(storage.gamePath("mods/added.jar")));
		UpdateTestFixtures.restore(storage, added);
		assertEquals("added", Files.readString(storage.gamePath("mods/added.jar"), StandardCharsets.UTF_8));
	}

	@Test
	void anInstanceWithoutATimelineRecordsNothing() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.modsDirectory());
		Files.writeString(storage.gamePath("mods/own.jar"), "own", StandardCharsets.UTF_8);
		StateHistory.recordModsFolder(storage);
		StateHistory.recordNow(storage);
		assertTrue(ClientStateJournal.open(storage).entries().isEmpty());
	}

	private static void writeTrackedObject(ClientStorage storage, String content) throws IOException {
		byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
		Path file = storage.gamePath("mods/a.jar");
		Files.createDirectories(file.getParent());
		Files.write(file, bytes);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
	}

	@Test
	void fileRestoreRefusesOwnedAndOverwrite() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "player-mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		InstanceTree tree = InstanceTree.of(
				LiveIdentity.empty(),
				List.of(new TrackedFile(Root.GAME_DIR, "", "oldmods/player.jar", hash, bytes.length)));
		ClientStateJournal.open(storage).append(tree, Kind.UPDATE, "abc1234", "txn-1");
		assertThrows(Exception.class, () -> StateHistory.restoreFile(storage, 1, Root.PROJECTION, "mods/player.jar"));
		PackDocument document = TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file"));
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(new ActivePointer(document, SelectionIntent.ofEnabled(Set.of("main"))));
		Path restored = StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "oldmods/player.jar");
		assertEquals("player-mod", Files.readString(restored, StandardCharsets.UTF_8));
		List<Snapshot> restoredEntries = ClientStateJournal.open(storage).entries();
		assertEquals(Kind.FILE_RESTORE, restoredEntries.get(restoredEntries.size() - 1).kind());
		assertFalse(storage.readActiveState().detached);
		Files.writeString(restored, "changed by hand", StandardCharsets.UTF_8);
		assertThrows(Exception.class, () -> StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "oldmods/player.jar"));
		Path copy = StateHistory.saveFileCopy(storage, 1, Root.GAME_DIR, "oldmods/player.jar");
		assertEquals("player-mod", Files.readString(copy, StandardCharsets.UTF_8));
	}

	@Test
	void theRunningModJarIsNeverTrackedOrRestoredOver() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "automodpack-jar".getBytes(StandardCharsets.UTF_8);
		Path runningJar = storage.gamePath("mods/automodpack-9.9.9.jar");
		Files.createDirectories(runningJar.getParent());
		Files.write(runningJar, bytes);
		Environment previousEnvironment = TestEnvironment
				.swap(EnvironmentType.CLIENT, ModPlatform.FABRIC, "fabric", "test", "test", "test", runningJar);
		try {
			Set<Key> extra = Set.of(new Key(Root.GAME_DIR, "", "mods/automodpack-9.9.9.jar"));
			StateHistory.snapshotIfDirty(storage, extra, Kind.LIVE, "", "txn-1");
			assertEquals(List.of(), ClientStateJournal.open(storage).head().tree().files());
			assertEquals(
					StateHistory.FileGate.PROTECTED,
					StateHistory.fileRestoreGates(storage, List.of("mods/automodpack-9.9.9.jar"))
							.get("mods/automodpack-9.9.9.jar"));
			assertThrows(
					Exception.class,
					() -> StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "mods/automodpack-9.9.9.jar"));
			assertEquals("automodpack-jar", Files.readString(runningJar, StandardCharsets.UTF_8));
		} finally {
			TestEnvironment.restore(previousEnvironment);
		}
	}

	@Test
	void checkoutRestoresFilesWhenPackHistoryIsGone() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "restored".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		InstanceTree tree = InstanceTree.of(
				new LiveIdentity("abc1234", hash("token"), false, null, List.of()),
				List.of(new TrackedFile(Root.GAME_DIR, "", "config/pack.txt", hash, bytes.length)));
		ClientStateJournal.open(storage).append(tree, Kind.INSTALL, "abc1234", "txn-1");
		Path live = storage.gamePath("config/pack.txt");
		Files.createDirectories(live.getParent());
		Files.writeString(live, "current", StandardCharsets.UTF_8);
		assertEquals(StateHistory.Restorability.READY, StateHistory.views(storage).get(0).restorability());
		UpdateTestFixtures.restore(storage, 1);
		assertEquals("restored", Files.readString(live, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());
	}

	@Test
	void removedPackCanBeRestoredUntilItsTimelineCheckpointIsForgotten() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "restored pack file".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		PackDocument document = TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "restored pack file"));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		storage.selections().put(document.manifest().modpackId(), selection);
		InstanceTree installed = InstanceTree.of(
				new LiveIdentity(document.manifest().modpackId(), document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "config/pack.txt", hash, bytes.length)));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(installed, Kind.INSTALL, document.manifest().modpackId(), "install");
		Path projected = storage.activePath("config/pack.txt");
		Files.createDirectories(projected.getParent());
		Files.write(projected, bytes);
		storage.clearActiveState();
		storage.selections().remove(document.manifest().modpackId());
		ImmutableFiles.deleteIfExists(projected);
		InstanceTree removed = InstanceTree.of(LiveIdentity.empty(), List.of());
		journal.append(removed, Kind.REMOVAL, document.manifest().modpackId(), "remove");
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		new PackLifecycle(storage).forgetModpack(document.manifest().modpackId());
		assertTrue(Files.exists(storage.historyJournalFile(document.manifest().modpackId())));
		assertTrue(generations.installedPackIds().isEmpty());
		ClientObjectStore.pruneUnreachableObjects(storage);
		assertTrue(Files.exists(storage.objectFile(document.policySha1())));
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertEquals(StateHistory.Restorability.READY, StateHistory.views(storage).get(0).restorability());
		UpdateTestFixtures.restore(storage, 1);
		assertEquals("restored pack file", Files.readString(projected, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());
		storage.clearActiveState();
		storage.selections().remove(document.manifest().modpackId());
		ImmutableFiles.deleteIfExists(projected);
		journal = ClientStateJournal.open(storage);
		journal.append(removed, Kind.REMOVAL, document.manifest().modpackId(), "remove-again");
		new PackLifecycle(storage).forgetModpack(document.manifest().modpackId());
		StateHistory.cleanUp(storage);
		assertTrue(Files.exists(storage.objectFile(hash)));
		writeTrackedObject(storage, "own mod");
		StateHistory.recordModsFolder(storage);
		StateHistory.forgetOlder(storage, ClientStateJournal.open(storage).head().seq());
		assertFalse(Files.exists(storage.historyJournalFile(document.manifest().modpackId())));
		assertFalse(Files.exists(storage.objectFile(hash)));
		assertFalse(Files.exists(storage.objectFile(document.policySha1())));
	}

	@Test
	void checkoutRestoresDetachedSelectionAndReportsRestartWork() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(bytes.length, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest(
				"abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		InstanceTree target = InstanceTree.of(
				new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", hash, bytes.length)));
		ClientStateJournal.open(storage).append(target, Kind.INSTALL, "abc1234", "install");
		UpdatePlan restored = UpdateTestFixtures.restore(storage, 1).transaction().plan();
		assertEquals("", storage.activeModpackId());
		assertNull(storage.readActiveState());
		assertEquals("mod", Files.readString(storage.activePath("mods/test.jar"), StandardCharsets.UTF_8));
		assertEquals(RestartDemand.REQUIRED, RestartPolicy.inGame(restored.restartReasons(), restored.changedPaths()));
		assertEquals(1, restored.consequences().changes().size());
		assertEquals(Kind.RESTORE, ClientStateJournal.open(storage).head().kind());
	}

	@Test
	void checkoutClearsThePointerForAPreInstallSnapshotAndKeepsTheClaim() throws Exception {
		ClientStorage storage = storage();
		byte[] currentBytes = "current".getBytes(StandardCharsets.UTF_8);
		String currentHash = HashUtils.sha1(currentBytes);
		ClientObjectStore.storeObject(storage, currentHash, currentBytes);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(currentBytes.length, false, currentHash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest(
				"abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		storage.selections().put("abc1234", selection);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, currentBytes);
		InstanceTree empty = InstanceTree.of(LiveIdentity.empty(), List.of());
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(empty, Kind.REMOVAL, "abc1234", "before-pack");
		InstanceTree installed = InstanceTree.of(
				new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", currentHash, currentBytes.length)));
		journal.append(installed, Kind.INSTALL, "abc1234", "install");
		UpdatePlan restored = UpdateTestFixtures.restore(storage, 1).transaction().plan();
		assertEquals("", storage.activeModpackId());
		assertNull(storage.readActiveState());
		assertEquals(selection, storage.selections().get("abc1234").orElseThrow());
		assertFalse(Files.exists(projected));
		assertEquals(RestartDemand.REQUIRED, RestartPolicy.inGame(restored.restartReasons(), restored.changedPaths()));
		assertEquals(Kind.RESTORE, ClientStateJournal.open(storage).head().kind());
		List<StateHistory.SnapshotView> views = StateHistory.views(storage);
		assertEquals(StateHistory.Restorability.READY, views.get(0).restorability());
		assertEquals(StateHistory.Restorability.CURRENT, views.get(views.size() - 1).restorability());
	}

	@Test
	void checkoutUsesTheStoredGenerationRecordWhenThePolicyObjectIsUnreadable() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(bytes.length, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest(
				"abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		InstanceTree installed = InstanceTree.of(
				new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", hash, bytes.length)));
		ClientStateJournal.open(storage).append(installed, Kind.INSTALL, "abc1234", "install");
		Path policy = storage.objectFile(document.policySha1());
		Set<PosixFilePermission> permissions;
		try {
			permissions = Files.getPosixFilePermissions(policy);
		} catch (UnsupportedOperationException e) {
			Assumptions.assumeTrue(false, "POSIX permissions are needed to make the policy document unreadable");
			return;
		}
		Files.setPosixFilePermissions(policy, Set.of());
		try {
			Assumptions.assumeFalse(Files.isReadable(policy), "the test user can read a file without permissions");
			UpdateTestFixtures.restore(storage, 1);
			assertEquals(document.contentToken(), storage.readActiveState().contentToken);
		} finally {
			Files.setPosixFilePermissions(policy, permissions);
		}
	}

	@Test
	void checkoutDetachesWithoutOpeningTheCasObject() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		Path object = storage.objectFile(hash);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(bytes.length, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest(
				"abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						object, projected, bytes.length, hash, VerifiedFileTransfer.How.LINK,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE));
		InstanceTree installed = InstanceTree.of(
				new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", hash, bytes.length)));
		ClientStateJournal.open(storage).append(installed, Kind.INSTALL, "abc1234", "install");
		assertTrue(ImmutableFiles.isProtected(object));
		UpdateTestFixtures.restore(storage, 1);
		assertTrue(storage.readActiveState().detached);
		assertTrue(ImmutableFiles.isProtected(object));
		assertFalse(ImmutableFiles.isProtected(projected));
		Files.writeString(projected, "edited", StandardCharsets.UTF_8);
		assertEquals("mod", Files.readString(object, StandardCharsets.UTF_8));
	}

	@Test
	void checkoutPointsAtThePackTheSnapshotRanAndKeepsBothClaims() throws Exception {
		ClientStorage storage = storage();
		byte[] aBytes = "a".getBytes(StandardCharsets.UTF_8);
		byte[] bBytes = "b".getBytes(StandardCharsets.UTF_8);
		String aHash = HashUtils.sha1(aBytes);
		String bHash = HashUtils.sha1(bBytes);
		ClientObjectStore.storeObject(storage, aHash, aBytes);
		ClientObjectStore.storeObject(storage, bHash, bBytes);
		PackDocument aDocument = TestPacks.document(TestPacks.manifest("pack a", "mods/a.jar", "a"));
		TestPacks.stageGeneration(storage, aDocument);
		GroupManifest.GroupFile bMod = new GroupManifest.GroupFile(bBytes.length, false, bHash, null);
		GroupManifest.Group bGroup = new GroupManifest.Group(
				"", "pack b", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/b.jar", bMod));
		GroupManifest bManifest = new GroupManifest(
				"def5678", "pack b", "", "", "", "", Map.of(), Map.of("main", bGroup));
		PackDocument bDocument = TestPacks.document(bManifest);
		TestPacks.stageGeneration(storage, bDocument);
		SelectionIntent aSelection = SelectionIntent.ofEnabled(Set.of("main"));
		SelectionIntent bSelection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.selections().put("abc1234", aSelection);
		storage.selections().put("def5678", bSelection);
		storage.writeActiveState(new ActivePointer(bDocument, bSelection));
		InstanceTree aTree = InstanceTree.of(
				new LiveIdentity("abc1234", aDocument.contentToken(), false, aSelection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/a.jar", aHash, aBytes.length)));
		InstanceTree bTree = InstanceTree.of(
				new LiveIdentity("def5678", bDocument.contentToken(), false, bSelection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/b.jar", bHash, bBytes.length)));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(bTree, Kind.INSTALL, "def5678", "install-b");
		journal.append(aTree, Kind.INSTALL, "abc1234", "install-a");
		UpdateTestFixtures.restore(storage, 2);
		assertEquals("abc1234", storage.readActiveState().modpackId);
		assertEquals(aDocument.contentToken(), storage.readActiveState().contentToken);
		assertTrue(storage.readActiveState().detached);
		assertEquals("abc1234", storage.activeModpackId());
		assertEquals(aSelection, storage.selections().get("abc1234").orElseThrow());
		assertEquals(bSelection, storage.selections().get("def5678").orElseThrow());
		assertEquals("a", Files.readString(storage.activePath("mods/a.jar"), StandardCharsets.UTF_8));
		assertEquals("abc1234", ClientStateJournal.open(storage).head().modpackId());
	}

	@Test
	void checkoutPointsAtTheOlderGenerationTheSnapshotRan() throws Exception {
		ClientStorage storage = storage();
		byte[] one = "one".getBytes(StandardCharsets.UTF_8);
		byte[] two = "two".getBytes(StandardCharsets.UTF_8);
		String oneHash = HashUtils.sha1(one);
		String twoHash = HashUtils.sha1(two);
		ClientObjectStore.storeObject(storage, oneHash, one);
		ClientObjectStore.storeObject(storage, twoHash, two);
		PackDocument v1 = TestPacks.document(TestPacks.manifest("generation one", "mods/test.jar", "one"));
		GroupManifest.GroupFile v2Mod = new GroupManifest.GroupFile(two.length, false, twoHash, null);
		GroupManifest.Group v2Group = new GroupManifest.Group(
				"", "generation two", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(),
				Map.of("mods/test.jar", v2Mod));
		GroupManifest v2Manifest = new GroupManifest(
				"abc1234", "generation two", "", "", "", "", Map.of(), Map.of("main", v2Group));
		PackDocument v2 = TestPacks.document(v2Manifest);
		TestPacks.stageGeneration(storage, v1);
		TestPacks.stageGeneration(storage, v2);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.selections().put("abc1234", selection);
		storage.writeActiveState(new ActivePointer(v2, selection));
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, two);
		InstanceTree v1Tree = InstanceTree.of(
				new LiveIdentity("abc1234", v1.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", oneHash, one.length)));
		InstanceTree v2Tree = InstanceTree.of(
				new LiveIdentity("abc1234", v2.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", twoHash, two.length)));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(v1Tree, Kind.INSTALL, "abc1234", "install");
		journal.append(v2Tree, Kind.UPDATE, "abc1234", "update");
		UpdateTestFixtures.restore(storage, 1);
		assertEquals("abc1234", storage.readActiveState().modpackId);
		assertEquals(v1.contentToken(), storage.readActiveState().contentToken);
		assertTrue(storage.readActiveState().detached);
		assertEquals("one", Files.readString(projected, StandardCharsets.UTF_8));
	}

	@Test
	void checkoutClearsPendingInstallWhenRestoringNoPackSnapshot() throws Exception {
		ClientStorage storage = storage();
		InstanceTree target = InstanceTree.of(LiveIdentity.empty(), List.of());
		ClientStateJournal.open(storage).append(target, Kind.DEACTIVATION, "abc1234", "deactivate");
		storage.writePendingInstall("abc1234");
		UpdatePlan restored = UpdateTestFixtures.restore(storage, 1).transaction().plan();
		assertEquals("", storage.activeModpackId());
		assertEquals("", storage.pendingInstallId());
		assertNull(storage.readActiveState());
		assertEquals(RestartDemand.NONE, RestartPolicy.inGame(restored.restartReasons(), restored.changedPaths()));
		assertTrue(restored.consequences().changes().isEmpty());
		assertEquals(Kind.DEACTIVATION, ClientStateJournal.open(storage).head().kind());
	}

	@Test
	void checkoutRestoresTombstonesAndLauncherVersionsWithoutTouchingTheOldProjection() throws Exception {
		ClientStorage storage = storage();
		Path mmcPack = storage.gameDirectory().getParent().resolve("mmc-pack.json");
		Files.writeString(
				mmcPack,
				"""
						{"formatVersion":1,"components":[{"uid":"net.minecraft","version":"1.21.1"},{"uid":"net.neoforged","version":"21.1.10"}]}
						""",
				StandardCharsets.UTF_8);
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		GroupManifest manifest = TestPacks.manifest("pack", "mods/test.jar", "mod");
		PackDocument doc = TestPacks.document(manifest);
		TestPacks.stageGeneration(storage, doc);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.selections().put(manifest.modpackId(), selection);
		OverlayRows.removeLegacy(storage, manifest.modpackId(), "config/deleted.txt");
		StateHistory.snapshotIfDirty(storage, Set.of(), Kind.LIVE, "", "pre-install");
		storage.writeActiveState(new ActivePointer(doc, selection));
		OverlayRows.removeLegacy(storage, manifest.modpackId(), "config/other.txt");
		Files.writeString(
				mmcPack,
				"""
						{"formatVersion":1,"components":[{"uid":"net.minecraft","version":"1.21.4"},{"uid":"net.neoforged","version":"21.4.2"}]}
						""",
				StandardCharsets.UTF_8);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, bytes);
		StateHistory.snapshotIfDirty(
				storage, Set.of(new Key(Root.PROJECTION, "", "mods/test.jar")), Kind.INSTALL, manifest.modpackId(),
				"install");
		// A held projection file defers the restore; the next recovery finishes only that path and the rest of the plan.
		UpdateCommit stagingCommit = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(projected)) {
					throw new FileSystemException(
							target.toString(), null,
							"The process cannot access the file because it is being used by another process");
				}
			}
		});
		UpdateCommit.Outcome deferred = stagingCommit.run(
				new UpdateCommit.Fresh(
						() -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, 1)), null));
		assertInstanceOf(UpdateCommit.Deferred.class, deferred);
		assertEquals(UpdateTransaction.Phase.LIVE_APPLIED, new UpdateJournal(storage).read().phase());
		assertTrue(
				Files.exists(projected), "a held old projection file stays owned by the pending transaction: "
						+ ProjectionTestFixtures.tree(storage));

		UpdateCommit.Outcome applied = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));
		assertTrue(applied instanceof UpdateCommit.Applied);
		assertFalse(Files.exists(storage.transactionFile()));
		assertNull(storage.readActiveState());
		assertEquals("", storage.activeModpackId());
		assertFalse(Files.exists(projected));
		// The timeline restores files, never the player's edit rows: both removals still answer their versions.
		assertEquals(
				Set.of("config/deleted.txt", "config/other.txt"), OverlayRows.removals(storage, manifest.modpackId()));
		assertEquals(
				new LauncherVersionSwapper.Versions("neoforge", "21.1.10", "1.21.1"),
				LauncherVersionSwapper.currentVersions(storage.gameDirectory()));
	}

	@Test
	void checkoutRefusesWhileAnUpdateTransactionIsPending() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "restored".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		InstanceTree tree = InstanceTree.of(
				LiveIdentity.empty(),
				List.of(new TrackedFile(Root.GAME_DIR, "", "config/pack.txt", hash, bytes.length)));
		ClientStateJournal.open(storage).append(tree, Kind.LIVE, "", "txn-1");
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/pending.jar", "mod", false, hash, bytes.length);
		new UpdateJournal(storage).write(
				UpdateTestFixtures
						.createTransaction(storage, UpdateTestFixtures.plan(target, List.of(), List.of()), target));
		byte[] journalBefore = Files.readAllBytes(storage.transactionFile());
		assertEquals(StateHistory.Restorability.UPDATE_PENDING, StateHistory.views(storage).get(0).restorability());
		IOException error = assertThrows(IOException.class, () -> UpdateTestFixtures.restore(storage, 1));
		assertTrue(error.getMessage().contains("pending"));
		assertArrayEquals(journalBefore, Files.readAllBytes(storage.transactionFile()));
		error = assertThrows(IOException.class, () -> StateHistory.cleanUp(storage));
		assertTrue(error.getMessage().contains("pending"));
	}

	@Test
	void timelinePinsReachTheReferenceSweep() throws Exception {
		ClientStorage storage = storage();
		String installed = store(storage, "installed-bytes");
		InstanceTree tree = InstanceTree.of(
				LiveIdentity.empty(),
				List.of(
						new TrackedFile(
								Root.PROJECTION, "", "mods/installed.jar", installed, "installed-bytes".length())));
		ClientStateJournal.open(storage).append(tree, Kind.INSTALL, "abc1234", "txn-1");
		assertEquals(0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(installed)));
	}

	@Test
	void migratesAnRc7TreeAgainstTheHashOfTheSelectionItStored() throws Exception {
		ClientStorage storage = storage();
		String file = hash("player-jar");
		String storedName = writeRc7Tree(
				storage,
				"{\"activeModpackId\":\"abc1234\",\"contentToken\":\"" + hash("generation")
						+ "\",\"detached\":false,\"requestedGroups\":[\"extras\"],"
						+ "\"requestedCategories\":[],\"excludedGroups\":[\"old\"],\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"mods/player.jar\",\"sha1\":\""
						+ file + "\",\"size\":1}]}");
		writeRc7Journal(storage, rc7Line(1, storedName));
		ClientStateJournal.migrateRc7(storage);
		InstanceTree tree = ClientStateJournal.open(storage).head().tree();
		SelectionIntent selection = tree.identity().selection();
		assertEquals(Set.of("extras"), selection.enabled());
		assertEquals(Set.of("old"), selection.disabled());
		assertEquals(List.of(new TrackedFile(Root.GAME_DIR, "", "mods/player.jar", file, 1)), tree.files());
		assertFalse(Files.exists(storage.stateHistoryTreesDirectory()));
	}

	@Test
	void anRc7SnapshotWithAMissingTreeKeepsTheOriginalTimelineAsEvidence() throws Exception {
		ClientStorage storage = storage();
		String kept = writeRc7Tree(storage, rc7Tree("mods/kept.jar"));
		writeRc7Journal(storage, rc7Line(1, hash("never-written")) + rc7Line(2, kept));
		ClientStateJournal.migrateRc7(storage);
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		assertEquals(1, entries.size());
		assertEquals(2, entries.get(0).seq());
		assertEquals("mods/kept.jar", entries.get(0).tree().files().get(0).path());
		List<Path> evidence;
		try (var listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			evidence = listing.filter(path -> path.getFileName().toString().startsWith("rc7-timeline.corrupt-"))
					.toList();
		}
		assertEquals(1, evidence.size());
		assertTrue(Files.isRegularFile(evidence.get(0).resolve(storage.stateHistoryJournalFile().getFileName())));
		assertTrue(
				Files.isRegularFile(
						evidence.get(0).resolve(storage.stateHistoryTreesDirectory().getFileName()).resolve(kept)));
		assertFalse(Files.exists(storage.stateHistoryTreesDirectory()));
	}

	@Test
	void anRc7TreeThatCannotBeReadLeavesTheTimelineUntouched() throws Exception {
		ClientStorage storage = storage();
		String unreadable = hash("unreadable");
		Files.createDirectories(storage.stateHistoryTreeFile(unreadable));
		String journal = rc7Line(1, unreadable);
		writeRc7Journal(storage, journal);
		assertThrows(IOException.class, () -> ClientStateJournal.migrateRc7(storage));
		assertEquals(journal, Files.readString(storage.stateHistoryJournalFile(), StandardCharsets.UTF_8));
		assertTrue(Files.isDirectory(storage.stateHistoryTreeFile(unreadable)));
	}

	@Test
	void anRc7SelectionOfTheWrongShapeBecomesUnusableTreeEvidence() throws Exception {
		ClientStorage storage = storage();
		String storedName = writeRc7Tree(
				storage, "{\"activeModpackId\":\"abc1234\",\"contentToken\":\"" + hash("generation")
						+ "\",\"detached\":false,\"requestedGroups\":\"not-an-array\",\"tombstones\":[],\"files\":[]}");
		writeRc7Journal(storage, rc7Line(1, storedName));
		assertThrows(InstanceTree.UnusableTreeException.class, () -> InstanceTree.readRc7(storage, storedName));
		ClientStateJournal.migrateRc7(storage);
		ClientStateJournal.migrateRc7(storage);
		assertFalse(Files.exists(storage.stateHistoryJournalFile()));
		assertTrue(ClientStateJournal.open(storage).entries().isEmpty());
		List<Path> evidence;
		try (var listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			evidence = listing.filter(path -> path.getFileName().toString().startsWith("rc7-timeline.corrupt-"))
					.toList();
		}
		assertEquals(1, evidence.size());
		assertTrue(Files.isRegularFile(evidence.get(0).resolve(storage.stateHistoryJournalFile().getFileName())));
		assertTrue(
				Files.isRegularFile(
						evidence.get(0)
								.resolve(storage.stateHistoryTreesDirectory().getFileName())
								.resolve(storedName)));
	}

	@Test
	void theStreamedTreeHashIsTheHashOfTheStoredJson() throws Exception {
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main", "extras"));
		List<InstanceTree.Tombstone> tombstones = List
				.of(new InstanceTree.Tombstone("abc1234", List.of("config/<gone>&'=.txt")));
		LiveIdentity full = new LiveIdentity(
				"abc1234", hash("token"), true, selection, tombstones,
				LauncherVersionSwapper.Versions.of("neoforge", "21.1.10", "1.21.1"));
		List<TrackedFile> files = List.of(
				new TrackedFile(Root.PROJECTION, "", "mods/plain.jar", hash("plain"), 0), new TrackedFile(
						Root.OVERLAY, "abc1234", "config/\u00e9 'quoted' [html]&=.toml", hash("odd"), Long.MAX_VALUE));
		for (InstanceTree tree : List.of(
				InstanceTree.of(LiveIdentity.empty(), List.of()), InstanceTree.of(LiveIdentity.empty(), files),
				InstanceTree.of(full, files))) {
			assertEquals(
					HashUtils.sha1(ConfigTools.COMPACT.toJson(tree.toFields()).getBytes(StandardCharsets.UTF_8)),
					tree.sha1());
		}
	}

	@Test
	void oneLockedOperationSharesOneTimelineRead() throws Exception {
		ClientStorage storage = storage();
		InstanceTree tree = InstanceTree.of(
				LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options"), 9)));
		ClientStateJournal held = ClientStorageMutation.run(storage, () -> {
			ClientStateJournal first = ClientStateJournal.open(storage);
			first.append(tree, Kind.LIVE, "", "txn-1");
			assertTrue(first == ClientStateJournal.open(storage));
			return first;
		});
		ClientStateJournal later = ClientStateJournal.open(storage);
		assertFalse(held == later);
		assertEquals(List.of(tree.sha1()), later.entries().stream().map(Snapshot::treeSha1).toList());
	}

	@Test
	void deltaLinesFoldBackToTheTreesTheyWereWrittenFrom() throws Exception {
		ClientStorage storage = storage();
		TrackedFile kept = new TrackedFile(Root.PROJECTION, "", "mods/kept.jar", hash("kept"), 4);
		TrackedFile changed = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-1"), 9);
		TrackedFile dropped = new TrackedFile(Root.OVERLAY, "abc1234", "config/old.toml", hash("old"), 3);
		InstanceTree first = InstanceTree.of(LiveIdentity.empty(), List.of(kept, changed, dropped));
		TrackedFile edited = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-2"), 10);
		TrackedFile added = new TrackedFile(Root.PROJECTION, "", "mods/new.jar", hash("new"), 3);
		InstanceTree second = InstanceTree.of(LiveIdentity.empty(), List.of(kept, edited, added));
		InstanceTree third = InstanceTree.of(
				new LiveIdentity("abc1234", hash("generation"), true, null, List.of()), List.of(kept, edited, added));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		for (InstanceTree tree : List.of(first, second, third)) {
			journal.append(tree, Kind.UPDATE, "abc1234", "txn-" + tree.sha1());
		}
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		assertEquals(
				List.of(first.files(), second.files(), third.files()),
				entries.stream().map(entry -> entry.tree().files()).toList());
		assertEquals(
				List.of(first.sha1(), second.sha1(), third.sha1()),
				entries.stream().map(entry -> entry.tree().sha1()).toList());
		List<ClientStorageJsons.SnapshotFields> lines = lines(storage);
		assertFalse(lines.get(0).delta);
		assertEquals(3, lines.get(0).tree.files.size());
		assertTrue(lines.get(1).delta);
		assertEquals(
				Set.of("options.txt", "mods/new.jar"),
				Set.copyOf(lines.get(1).tree.files.stream().map(row -> row.path).toList()));
		assertEquals(List.of("config/old.toml"), lines.get(1).removed.stream().map(row -> row.path).toList());
		assertTrue(lines.get(2).tree.files.isEmpty());
		journal.replaceAll(entries.subList(1, 3));
		List<Snapshot> remaining = ClientStateJournal.open(storage).entries();
		assertEquals(
				List.of(second.sha1(), third.sha1()), remaining.stream().map(entry -> entry.tree().sha1()).toList());
		assertFalse(lines(storage).get(0).delta);
	}

	@Test
	void aLineThatFoldsToADifferentTreeKeepsTheIntactPrefix() throws Exception {
		ClientStorage storage = storage();
		TrackedFile file = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-1"), 9);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(file)), Kind.LIVE, "", "txn-1");
		journal.append(
				InstanceTree.of(
						LiveIdentity.empty(),
						List.of(new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-2"), 9))),
				Kind.LIVE, "", "txn-2");
		Path journalFile = storage.stateHistoryJournalFile();
		Files.writeString(
				journalFile,
				Files.readString(journalFile, StandardCharsets.UTF_8).replace(hash("options-2"), hash("options-3")),
				StandardCharsets.UTF_8);
		byte[] original = Files.readAllBytes(journalFile);
		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		assertEquals(1, entries.size());
		assertEquals(1, entries.get(0).seq());
		assertTrue(Files.exists(journalFile));
		int firstNewline = 0;
		while (original[firstNewline] != '\n') firstNewline++;
		assertArrayEquals(Arrays.copyOf(original, firstNewline + 1), Files.readAllBytes(journalFile));
		List<Path> evidence;
		try (var listing = Files.list(journalFile.getParent())) {
			evidence = listing
					.filter(path -> path.getFileName().toString().startsWith(journalFile.getFileName() + ".corrupt-"))
					.toList();
		}
		assertEquals(1, evidence.size());
		assertArrayEquals(original, Files.readAllBytes(evidence.get(0)));
	}

	@Test
	void aLineWithoutTheMergesItNamesIsCorrupt() throws Exception {
		ClientStorage storage = storage();
		ClientStateJournal journal = ClientStateJournal.open(storage);
		for (int i = 1; i <= 2; i++) {
			TrackedFile file = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-" + i), 9);
			journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(file)), Kind.LIVE, "", "txn-" + i);
		}
		Path journalFile = storage.stateHistoryJournalFile();
		List<String> lines = Files.readAllLines(journalFile);
		String damaged = lines.get(1).replaceFirst("\\{", "{\"merges\":{\"pack\":{\"options.txt\":null}},");
		Files.writeString(journalFile, lines.get(0) + "\n" + damaged + "\n");
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
	}

	@Test
	void aNewerTimelineSchemaFailsInPlaceAndRefusesWrites() throws Exception {
		ClientStorage storage = storage();
		TrackedFile file = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-1"), 9);
		ClientStateJournal.open(storage)
				.append(InstanceTree.of(LiveIdentity.empty(), List.of(file)), Kind.LIVE, "", "txn-1");
		Path journalFile = storage.stateHistoryJournalFile();
		Files.writeString(
				journalFile, Files.readString(journalFile, StandardCharsets.UTF_8)
						+ "{\"schemaVersion\":4,\"seq\":2,\"parentSeq\":1}\n",
				StandardCharsets.UTF_8);
		byte[] original = Files.readAllBytes(journalFile);
		ClientStorageMutation.keep(storage, ClientStateJournal.class, null);
		IOException failure = assertThrows(IOException.class, () -> ClientStateJournal.open(storage));
		assertTrue(failure.getMessage().contains("newer AutoModpack"));
		assertArrayEquals(original, Files.readAllBytes(journalFile));
		try (var listing = Files.list(journalFile.getParent())) {
			assertEquals(0, listing.filter(path -> path.getFileName().toString().contains(".corrupt-")).count());
		}
	}

	@Test
	void aCorruptCurrentLineSurvivesTheBootMigrationWithItsPrefix() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("boot-game"));
		Path data = temporaryDirectory.resolve("boot-data");
		ClientStorage storage = TestDataRoot.open(game, data);
		InstanceTree first = InstanceTree.of(
				LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-1"), 9)));
		InstanceTree second = InstanceTree.of(
				LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("options-2"), 9)));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(first, Kind.LIVE, "", "txn-1");
		journal.append(second, Kind.LIVE, "", "txn-2");
		Path journalFile = storage.stateHistoryJournalFile();
		Files.writeString(
				journalFile,
				Files.readString(journalFile, StandardCharsets.UTF_8).replace("\"parentSeq\":1", "\"parentSeq\":9"),
				StandardCharsets.UTF_8);
		byte[] original = Files.readAllBytes(journalFile);
		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, data);
		List<Snapshot> entries = ClientStateJournal.open(reopened).entries();
		assertEquals(1, entries.size());
		assertEquals(1, entries.get(0).seq());
		List<Path> evidence;
		try (var listing = Files.list(journalFile.getParent())) {
			evidence = listing
					.filter(path -> path.getFileName().toString().startsWith(journalFile.getFileName() + ".corrupt-"))
					.toList();
		}
		assertEquals(1, evidence.size());
		assertArrayEquals(original, Files.readAllBytes(evidence.get(0)));
	}

	@Test
	void warmOpenReceiptPinsEverySnapshotHash() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("warm-game"));
		Path data = temporaryDirectory.resolve("warm-data");
		ClientStorage storage = TestDataRoot.open(game, data);
		String seed = "warm-" + System.nanoTime();
		TrackedFile first = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash(seed + "-1"), 9);
		TrackedFile second = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash(seed + "-2"), 10);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(first)), Kind.LIVE, "", "txn-1");
		journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(second)), Kind.UPDATE, "", "txn-2");
		String orphan = store(storage, "orphan-object-" + seed);
		ClientStorage.forget(game);

		ClientStorage reopened = TestDataRoot.open(game, data);
		List<String> pinned = ConfigTools
				.read(
						reopened.dataLocation()
								.layout()
								.objectOwnersDirectory()
								.resolve(reopened.dataLocation().ownerId() + ".client.json"),
						StorageJsons.ObjectOwnershipFields.class)
				.orElseThrow().objectHashes;
		assertTrue(pinned.contains(first.sha1()), "the warm receipt pins the first snapshot hash");
		assertTrue(pinned.contains(second.sha1()), "the warm receipt pins the latest snapshot hash");

		assertEquals(1, ClientObjectStore.pruneUnreachableObjects(reopened).deletedObjectCount());
		assertFalse(Files.exists(reopened.objectFile(orphan)));
	}

	@Test
	void collectionProvesTimelineTreesEvenAfterAReceiptOnlyBoot() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("proof-game"));
		Path data = temporaryDirectory.resolve("proof-data");
		ClientStorage storage = TestDataRoot.open(game, data);
		TrackedFile file = new TrackedFile(Root.GAME_DIR, "", "options.txt", hash("proof-" + System.nanoTime()), 9);
		ClientStateJournal.open(storage)
				.append(InstanceTree.of(LiveIdentity.empty(), List.of(file)), Kind.LIVE, "", "txn-1");
		Path journalFile = storage.stateHistoryJournalFile();
		String journal = Files.readString(journalFile, StandardCharsets.UTF_8);
		String field = "\"treeSha1\":\"";
		int fieldStart = journal.indexOf(field) + field.length();
		int fieldEnd = journal.indexOf('"', fieldStart);
		String recorded = hash("wrong-tree-" + System.nanoTime());
		Files.writeString(
				journalFile, journal.substring(0, fieldStart) + recorded + journal.substring(fieldEnd),
				StandardCharsets.UTF_8);
		ClientStorage.forget(game);

		ClientStorage reopened = TestDataRoot.open(game, data);
		assertThrows(IOException.class, () -> ClientObjectStore.pruneUnreachableObjects(reopened));
		assertTrue(Files.exists(journalFile), "collection refusal leaves the unique timeline in place");
	}

	@Test
	void autoPruneKeepsRecentSnapshotsByCountAndAgeAndReclaimsUnreachableObjects() throws Exception {
		ClientStorage storage = storage();
		ClientStateJournal journal = ClientStateJournal.open(storage);
		String orphanHash = store(storage, "orphan-object");
		String keptHash = store(storage, "kept-object");
		InstanceTree keptTree = InstanceTree.of(
				LiveIdentity.empty(),
				List.of(new TrackedFile(Root.GAME_DIR, "", "config/kept.txt", keptHash, "kept-object".length())));
		int total = StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS + 3;
		for (int i = 0; i < total; i++) {
			String oldHash = store(storage, "snap-" + i);
			InstanceTree tree = i == total - 1 ? keptTree
					: InstanceTree.of(
							LiveIdentity.empty(),
							List.of(
									new TrackedFile(
											Root.GAME_DIR, "", "config/s" + i + ".txt", oldHash,
											("snap-" + i).length())));
			journal.append(tree, Kind.UPDATE, "abc1234", "tx-" + i);
		}
		StateHistory.AutoPruneResult recent = StateHistory.autoPrune(storage, Instant.now());
		assertEquals(0, recent.prunedSnapshots());
		assertEquals(total, ClientStateJournal.open(storage).entries().size());
		assertFalse(Files.exists(storage.objectFile(orphanHash)));
		assertTrue(Files.exists(storage.objectFile(keptHash)));
		StateHistory.AutoPruneResult aged = StateHistory
				.autoPrune(storage, Instant.now().plus(StateHistory.AUTO_PRUNE_MAX_AGE).plusSeconds(3600));
		assertEquals(3, aged.prunedSnapshots());
		assertEquals(StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS, ClientStateJournal.open(storage).entries().size());
		assertTrue(Files.exists(storage.objectFile(keptHash)));
	}

	// ---- rc.7 migration under a bounded heap ----

	@Test
	void migratesALongTimelineIdenticallyInABoundedHeap() throws Exception {
		ClientStorage fixtureStorage = TestDataRoot
				.open(temporaryDirectory.resolve("fixture-game"), temporaryDirectory.resolve("fixture-data"));
		writeRc7Timeline(fixtureStorage);
		Path reference = writesTheOldFullRewrite(fixtureStorage, temporaryDirectory.resolve("reference"));
		Path staging = temporaryDirectory.resolve("staging");
		Files.createDirectories(staging);
		Path stagedJournal = staging.resolve("journal.jsonl");
		Path stagedTrees = staging.resolve("trees");
		Files.move(fixtureStorage.stateHistoryJournalFile(), stagedJournal);
		Files.move(fixtureStorage.stateHistoryTreesDirectory(), stagedTrees);
		Path childGame = temporaryDirectory.resolve("child-game");
		Path childData = temporaryDirectory.resolve("child-data");
		Process process = new ProcessBuilder(
				javaCommand(), "-Xmx96m", "-cp", testClasspath(), Rc7MigrationSmallHeap.class.getName(),
				childGame.toString(), childData.toString(), stagedJournal.toString(), stagedTrees.toString())
				.redirectErrorStream(true)
				.start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertEquals(0, process.waitFor(), () -> "The streaming migration did not finish in a 96 MB heap:\n" + output);
		Path migrated = childGame.resolve(StoragePaths.CLIENT_STATE_HISTORY_DIR).resolve("journal.jsonl");
		assertArrayEquals(Files.readAllBytes(reference), Files.readAllBytes(migrated));
	}

	@Test
	void aFailureBeforeTheReplaceLeavesTheRc7TimelineUntouched() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("failure-game"), temporaryDirectory.resolve("failure-data"));
		String first = writeRc7Tree(storage, rc7Tree("mods/first.jar", 0));
		String unreadable = HashUtils.sha1("unreadable-tree".getBytes(StandardCharsets.UTF_8));
		Files.createDirectories(storage.stateHistoryTreeFile(unreadable));
		String journal = rc7Line(1, first) + rc7Line(2, unreadable);
		writeRc7Journal(storage, journal);
		assertThrows(IOException.class, () -> ClientStateJournal.migrateRc7(storage));
		assertEquals(journal, Files.readString(storage.stateHistoryJournalFile(), StandardCharsets.UTF_8));
		assertTrue(Files.isRegularFile(storage.stateHistoryTreeFile(first)));
		assertTrue(Files.isDirectory(storage.stateHistoryTreeFile(unreadable)));
		try (var listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			assertFalse(
					listing.anyMatch(path -> path.getFileName().toString().endsWith(DurableFiles.TEMPORARY_SUFFIX)));
		}
	}

	private static void writeRc7Timeline(ClientStorage storage) throws IOException {
		Files.createDirectories(storage.stateHistoryTreesDirectory());
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		List<ClientStorageJsons.InstanceTreeFields.FileFields> rows = new ArrayList<>(FILES);
		for (int index = 0; index < FILES; index++) rows.add(fileRow(index, 0));
		StringBuilder journal = new StringBuilder(SNAPSHOTS * 200);
		for (int snapshot = 1; snapshot <= SNAPSHOTS; snapshot++) {
			rows.set((snapshot * 2) % FILES, fileRow((snapshot * 2) % FILES, snapshot));
			rows.set((snapshot * 2 + 1) % FILES, fileRow((snapshot * 2 + 1) % FILES, snapshot));
			ClientStorageJsons.InstanceTreeFields tree = new ClientStorageJsons.InstanceTreeFields();
			tree.activeModpackId = "";
			tree.contentToken = "";
			tree.detached = false;
			tree.tombstones = List.of();
			tree.files = List.copyOf(rows);
			String compact = ConfigTools.COMPACT.toJson(tree);
			String name = HashUtils.sha1(compact);
			Files.writeString(storage.stateHistoryTreeFile(name), compact, StandardCharsets.UTF_8);
			journal.append(rc7Line(snapshot, name));
		}
		Files.writeString(storage.stateHistoryJournalFile(), journal, StandardCharsets.UTF_8);
	}

	private static Path writesTheOldFullRewrite(ClientStorage storage, Path referenceRoot) throws Exception {
		List<ClientStorageJsons.SnapshotFields> lines = new AppendLog(
				storage.stateHistoryJournalFile(), "test", AppendLog.Fate.REBUILDABLE).observe(line -> {
					ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT
							.fromJson(line, ClientStorageJsons.SnapshotFields.class);
					if (fields == null) throw new IllegalArgumentException("Snapshot is missing");
					return fields;
				});
		List<Snapshot> migrated = new ArrayList<>(lines.size());
		for (ClientStorageJsons.SnapshotFields fields : lines) {
			InstanceTree tree = InstanceTree.readRc7(storage, fields.treeSha1);
			migrated.add(
					new Snapshot(
							fields.seq, Kind.valueOf(fields.kind), fields.modpackId, fields.transactionId,
							Instant.parse(fields.createdAt), tree, false, null, Map.of()));
		}
		ClientStorage referenceStorage = TestDataRoot
				.open(referenceRoot.resolve("game"), referenceRoot.resolve("data"));
		ClientStateJournal.open(referenceStorage).replaceAll(migrated);
		return referenceStorage.stateHistoryJournalFile();
	}

	private static ClientStorageJsons.InstanceTreeFields.FileFields fileRow(int index, int version) {
		String path = "mods/mod-" + index + ".jar";
		ClientStorageJsons.InstanceTreeFields.FileFields row = new ClientStorageJsons.InstanceTreeFields.FileFields();
		row.root = Root.GAME_DIR.name();
		row.overlayPackId = "";
		row.path = path;
		row.sha1 = HashUtils.sha1((path + "#" + version).getBytes(StandardCharsets.UTF_8));
		row.size = version + 1;
		return row;
	}

	// ---- pruning evidence ----

	@Test
	void autoPruneKeepsEveryObjectNamedByFailedRc7Evidence() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("evidence-game"), temporaryDirectory.resolve("evidence-data"));
		String liveHash = store(storage, "live");
		String usableEvidenceHash = store(storage, "only-in-usable-evidence-tree");
		String unparseableEvidenceHash = store(storage, "only-in-unparseable-evidence-tree");
		String liveTree = writeRc7Tree(storage, rc7Tree("mods/live.jar", liveHash, "live".length()));
		String evidenceTreeName = hash("evidence-tree-name");
		Files.writeString(
				storage.stateHistoryTreeFile(evidenceTreeName),
				ConfigTools.GSON.toJson(JsonParser.parseString(rc7Tree("mods/evidence.jar", usableEvidenceHash, 5))),
				StandardCharsets.UTF_8);
		String unparseableTreeName = hash("unparseable-tree-name");
		Files.writeString(
				storage.stateHistoryTreeFile(unparseableTreeName),
				"{\"files\":[{\"sha1\":\"" + unparseableEvidenceHash + "\"}", StandardCharsets.UTF_8);
		writeRc7Journal(storage, rc7Line(1, liveTree) + rc7Line(2, evidenceTreeName) + rc7Line(3, unparseableTreeName));
		ClientStateJournal.migrateRc7(storage);
		List<Path> evidence;
		try (Stream<Path> listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			evidence = listing.filter(path -> path.getFileName().toString().startsWith("rc7-timeline.corrupt-"))
					.toList();
		}
		assertEquals(1, evidence.size());
		assertTrue(Files.isRegularFile(evidence.get(0).resolve(storage.stateHistoryJournalFile().getFileName())));
		assertTrue(
				Files.isRegularFile(
						evidence.get(0)
								.resolve(storage.stateHistoryTreesDirectory().getFileName())
								.resolve(evidenceTreeName)));
		StateHistory.autoPrune(storage);
		assertTrue(Files.exists(storage.objectFile(liveHash)));
		assertTrue(Files.exists(storage.objectFile(usableEvidenceHash)));
		assertTrue(Files.exists(storage.objectFile(unparseableEvidenceHash)));
		assertEquals(0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount());
		assertTrue(Files.exists(evidence.get(0)));
	}

	@Test
	void autoPruneKeepsEveryObjectNamedByACorruptLiveJournalFile() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("corrupt-game"), temporaryDirectory.resolve("corrupt-data"));
		String evidenceHash = store(storage, "only-in-corrupt-live-journal");
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		String corrupt = "{\"schemaVersion\":3,\"seq\":1,\"parentSeq\":0,\"treeSha1\":\"" + hash("tree")
				+ "\",\"kind\":\"LIVE\",\"transactionId\":\"txn\","
				+ "\"createdAt\":\"2026-09-18T00:00:00Z\",\"tree\":{\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"mods/evidence.jar\",\"sha1\":\""
				+ evidenceHash + "\",\"size\":1}]}}\n{}\n";
		Files.writeString(storage.stateHistoryJournalFile(), corrupt, StandardCharsets.UTF_8);
		StateHistory.autoPrune(storage, Instant.now());
		assertEquals(0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(evidenceHash)));
		try (Stream<Path> listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			assertTrue(
					listing.anyMatch(
							path -> path.getFileName()
									.toString()
									.startsWith(storage.stateHistoryJournalFile().getFileName() + ".corrupt-")));
		}
	}

	// ---- helpers ----

	private ClientStorage storage() throws Exception {
		return TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
	}

	private static String store(ClientStorage storage, String text) throws Exception {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		return hash;
	}

	private static String hash(String text) {
		return HashUtils.sha1(text.getBytes(StandardCharsets.UTF_8));
	}

	private static String rc7Tree(String path) {
		return "{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\""
				+ path + "\",\"sha1\":\"" + hash(path) + "\",\"size\":1}]}";
	}

	private static String rc7Tree(String path, int version) {
		return "{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\""
				+ path + "\",\"sha1\":\"" + HashUtils.sha1((path + "#" + version).getBytes(StandardCharsets.UTF_8))
				+ "\",\"size\":1}]}";
	}

	private static String rc7Tree(String path, String hash, long size) {
		return "{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\""
				+ path + "\",\"sha1\":\"" + hash + "\",\"size\":" + size + "}]}";
	}

	private static String writeRc7Tree(ClientStorage storage, String compact) throws IOException {
		String name = HashUtils.sha1(compact);
		Path file = storage.stateHistoryTreeFile(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, ConfigTools.GSON.toJson(JsonParser.parseString(compact)), StandardCharsets.UTF_8);
		return name;
	}

	private static String rc7Line(long seq, String treeSha1) {
		return "{\"seq\":" + seq + ",\"parentSeq\":" + (seq - 1) + ",\"treeSha1\":\"" + treeSha1
				+ "\",\"kind\":\"UPDATE\",\"modpackId\":\"\",\"transactionId\":\"txn-" + seq
				+ "\",\"createdAt\":\"2026-09-18T00:00:00Z\"}\n";
	}

	private static void writeRc7Journal(ClientStorage storage, String text) throws IOException {
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		Files.writeString(storage.stateHistoryJournalFile(), text, StandardCharsets.UTF_8);
	}

	private static List<ClientStorageJsons.SnapshotFields> lines(ClientStorage storage) throws IOException {
		return Files.readAllLines(storage.stateHistoryJournalFile(), StandardCharsets.UTF_8)
				.stream()
				.map(line -> ConfigTools.COMPACT.fromJson(line, ClientStorageJsons.SnapshotFields.class))
				.toList();
	}

	private static String javaCommand() {
		boolean windows = System.getProperty("os.name").startsWith("Windows");
		return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
	}

	private static String testClasspath() {
		LinkedHashSet<String> entries = new LinkedHashSet<>();
		String systemPath = System.getProperty("java.class.path");
		if (systemPath != null) Collections.addAll(entries, systemPath.split(File.pathSeparator));
		ClassLoader loader = StateJournalTest.class.getClassLoader();
		while (loader != null) {
			if (loader instanceof URLClassLoader urls) {
				for (URL url : urls.getURLs()) {
					if (!"file".equals(url.getProtocol())) continue;
					try {
						entries.add(Path.of(url.toURI()).toString());
					} catch (Exception ignored) {
						// Not a local classpath entry: the child only needs the file URLs.
					}
				}
			}
			loader = loader.getParent();
		}
		return String.join(File.pathSeparator, entries);
	}
}
