package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.launchers.LauncherVersionSwapper;
import pl.skidam.automodpack_core.loader.LoaderManagerService.EnvironmentType;
import pl.skidam.automodpack_core.loader.LoaderManagerService.ModPlatform;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientSelectionStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.Key;
import pl.skidam.automodpack_core.update.InstanceTree.LiveIdentity;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;

class ClientStateJournalTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void snapshotsRoundTripAndShareIdenticalTrees() throws Exception {
		ClientStorage storage = storage();
		InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "mods/a.jar", hash("a"), 1)));
		tree.write(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(tree.sha1(), Kind.LIVE, "", "txn-1");
		journal.append(tree.sha1(), Kind.INSTALL, "abc1234", "txn-2");
		assertThrows(Exception.class, () -> journal.append(new Snapshot(2, 1, tree.sha1(), Kind.UPDATE, "abc1234", "txn-3", Instant.parse("2026-09-18T00:00:00Z"))));

		List<Snapshot> entries = ClientStateJournal.open(storage).entries();
		assertEquals(2, entries.size());
		assertEquals(Kind.LIVE, entries.get(0).kind());
		assertEquals(tree.sha1(), entries.get(1).treeSha1());
		assertEquals(InstanceTree.read(storage, entries.get(0).treeSha1()).sha1(), tree.sha1());
	}

	@Test
	void dirtySnapshotThenAfterAndForgetPrefix() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.modsDirectory());
		byte[] bytes = "player-mod".getBytes(StandardCharsets.UTF_8);
		Files.write(storage.gamePath("mods/player.jar"), bytes);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);

		StateHistory.snapshotIfDirty(storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.LIVE, "", "before");
		assertEquals(1, StateHistory.entries(storage).size());
		StateHistory.snapshotIfDirty(storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.LIVE, "", "before");
		assertEquals(1, StateHistory.entries(storage).size(), "Identical live is not a second row");

		Files.write(storage.gamePath("mods/player.jar"), "changed".getBytes(StandardCharsets.UTF_8));
		byte[] changed = "changed".getBytes(StandardCharsets.UTF_8);
		String changedHash = HashUtils.sha1(changed);
		ClientObjectStore.storeObject(storage, changedHash, changed);
		StateHistory.snapshotIfDirty(storage, Set.of(new Key(Root.GAME_DIR, "", "mods/player.jar")), Kind.UPDATE, "abc1234", "after");
		assertEquals(2, StateHistory.entries(storage).size());

		StateHistory.forgetOlderThan(storage, StateHistory.entries(storage).get(1).seq());
		assertEquals(1, StateHistory.entries(storage).size());
		assertEquals(Kind.UPDATE, StateHistory.entries(storage).get(0).kind());
	}

	@Test
	void fileRestoreRefusesOwnedAndOverwrite() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "player-mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "oldmods/player.jar", hash, bytes.length)));
		tree.write(storage);
		ClientStateJournal.open(storage).append(tree.sha1(), Kind.UPDATE, "abc1234", "txn-1");

		assertThrows(Exception.class, () -> StateHistory.restoreFile(storage, 1, Root.PROJECTION, "mods/player.jar"));
		PackDocument document = TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file"));
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document, SelectionIntent.ofEnabled(Set.of("main")));
		Path restored = StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "oldmods/player.jar");
		assertEquals("player-mod", Files.readString(restored, StandardCharsets.UTF_8));
		assertEquals(Kind.FILE_RESTORE, StateHistory.entries(storage).get(StateHistory.entries(storage).size() - 1).kind());
		assertFalse(storage.readActiveState().detached);

		Files.writeString(restored, "changed by hand", StandardCharsets.UTF_8);
		assertThrows(Exception.class, () -> StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "oldmods/player.jar"));
		Path copy = StateHistory.saveFileCopy(storage, 1, Root.GAME_DIR, "", "oldmods/player.jar");
		assertEquals("player-mod", Files.readString(copy, StandardCharsets.UTF_8));
	}

	@Test
	void theRunningModJarIsNeverTrackedOrRestoredOver() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "automodpack-jar".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		Path runningJar = storage.gamePath("mods/automodpack-9.9.9.jar");
		Files.createDirectories(runningJar.getParent());
		Files.write(runningJar, bytes);
		Environment previousEnvironment = TestEnvironment.swap(EnvironmentType.CLIENT, ModPlatform.FABRIC, "fabric", "test", "test", "test", runningJar);
		try {
			Set<Key> extra = Set.of(new Key(Root.GAME_DIR, "", "mods/automodpack-9.9.9.jar"));
			StateHistory.snapshotIfDirty(storage, extra, Kind.LIVE, "", "txn-1");
			InstanceTree head = InstanceTree.read(storage, ClientStateJournal.open(storage).head().treeSha1());
			assertEquals(List.of(), head.files());
			assertEquals(StateHistory.FileGate.PROTECTED, StateHistory.fileRestoreGate(storage, Root.GAME_DIR, "mods/automodpack-9.9.9.jar"));
			assertThrows(Exception.class, () -> StateHistory.restoreFile(storage, 1, Root.GAME_DIR, "mods/automodpack-9.9.9.jar"));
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
		String token = hash("token");
		InstanceTree tree = InstanceTree.of(new LiveIdentity("abc1234", token, false, null, List.of()),
				List.of(new TrackedFile(Root.GAME_DIR, "", "config/pack.txt", hash, bytes.length)));
		tree.write(storage);
		ClientStateJournal.open(storage).append(tree.sha1(), Kind.INSTALL, "abc1234", "txn-1");
		Path live = storage.gamePath("config/pack.txt");
		Files.createDirectories(live.getParent());
		Files.writeString(live, "current", StandardCharsets.UTF_8);

		assertEquals(StateHistory.Restorability.READY, StateHistory.views(storage).get(0).restorability());
		StateHistory.checkout(storage, 1);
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
		storage.writeActiveState(document, selection);
		new ClientSelectionStore(storage.selectionFile()).put(document.manifest().modpackId(), selection);
		InstanceTree installed = InstanceTree.of(new LiveIdentity(document.manifest().modpackId(), document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "config/pack.txt", hash, bytes.length)));
		installed.write(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(installed.sha1(), Kind.INSTALL, document.manifest().modpackId(), "install");
		Path projected = storage.activePath("config/pack.txt");
		Files.createDirectories(projected.getParent());
		Files.write(projected, bytes);

		storage.clearActiveState();
		new ClientSelectionStore(storage.selectionFile()).remove(document.manifest().modpackId());
		Files.delete(projected);
		InstanceTree removed = InstanceTree.of(LiveIdentity.empty(), List.of());
		removed.write(storage);
		journal.append(removed.sha1(), Kind.REMOVAL, document.manifest().modpackId(), "remove");
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		generations.forgetModpack(document.manifest().modpackId());

		assertTrue(Files.exists(storage.historyJournalFile(document.manifest().modpackId())));
		assertTrue(generations.installedPackIds().isEmpty());
		generations.compact();
		assertTrue(Files.exists(storage.objectFile(document.policySha1())));
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertEquals(StateHistory.Restorability.READY, StateHistory.views(storage).get(0).restorability());
		StateHistory.checkout(storage, 1);
		assertEquals("restored pack file", Files.readString(projected, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());

		storage.clearActiveState();
		new ClientSelectionStore(storage.selectionFile()).remove(document.manifest().modpackId());
		Files.delete(projected);
		journal = ClientStateJournal.open(storage);
		journal.append(removed.sha1(), Kind.REMOVAL, document.manifest().modpackId(), "remove-again");
		generations.forgetModpack(document.manifest().modpackId());
		StateHistory.forgetOlderThan(storage, ClientStateJournal.open(storage).head().seq());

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
		GroupManifest.Group group = new GroupManifest.Group("", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest("abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		InstanceTree target = InstanceTree.of(new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", hash, bytes.length)));
		target.write(storage);
		ClientStateJournal.open(storage).append(target.sha1(), Kind.INSTALL, "abc1234", "install");

		StateHistory.CheckoutResult result = StateHistory.checkout(storage, 1);

		assertEquals("", storage.activeModpackId());
		assertNull(storage.readActiveState());
		assertEquals("mod", Files.readString(storage.activePath("mods/test.jar"), StandardCharsets.UTF_8));
		assertEquals(RestartDemand.REQUIRED, result.restartDemand());
		assertEquals(1, result.changes().changes().size());
		assertEquals(Kind.RESTORE, ClientStateJournal.open(storage).head().kind());
	}

	@Test
	void checkoutClearsThePointerForAPreInstallSnapshotAndKeepsTheClaim() throws Exception {
		ClientStorage storage = storage();
		byte[] currentBytes = "current".getBytes(StandardCharsets.UTF_8);
		String currentHash = HashUtils.sha1(currentBytes);
		ClientObjectStore.storeObject(storage, currentHash, currentBytes);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(currentBytes.length, false, currentHash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest("abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(document, selection);
		new ClientSelectionStore(storage.selectionFile()).put("abc1234", selection);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, currentBytes);
		InstanceTree empty = InstanceTree.of(LiveIdentity.empty(), List.of());
		empty.write(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(empty.sha1(), Kind.REMOVAL, "abc1234", "before-pack");
		InstanceTree installed = InstanceTree.of(new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", currentHash, currentBytes.length)));
		installed.write(storage);
		journal.append(installed.sha1(), Kind.INSTALL, "abc1234", "install");

		StateHistory.CheckoutResult result = StateHistory.checkout(storage, 1);

		assertEquals("", storage.activeModpackId());
		assertNull(storage.readActiveState());
		assertEquals(selection, new ClientSelectionStore(storage.selectionFile()).get("abc1234").orElseThrow());
		assertFalse(Files.exists(projected));
		assertEquals(RestartDemand.REQUIRED, result.restartDemand());
		assertEquals(Kind.RESTORE, ClientStateJournal.open(storage).head().kind());
		assertEquals(StateHistory.Restorability.CURRENT, StateHistory.views(storage).get(0).restorability());
	}

	@Test
	void checkoutDetachesWithoutOpeningTheCasObject() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		Path object = storage.objectFile(hash);
		GroupManifest.GroupFile mod = new GroupManifest.GroupFile(bytes.length, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "test pack", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", mod));
		GroupManifest manifest = new GroupManifest("abc1234", "test pack", "", "", "", "", Map.of(), Map.of("main", group));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(document, selection);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		VerifiedFileTransfer.linkAtomic(object, projected, bytes.length, hash, null);
		InstanceTree installed = InstanceTree.of(new LiveIdentity("abc1234", document.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", hash, bytes.length)));
		installed.write(storage);
		ClientStateJournal.open(storage).append(installed.sha1(), Kind.INSTALL, "abc1234", "install");
		assertTrue(ImmutableFiles.isProtected(object));

		StateHistory.checkout(storage, 1);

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
		GroupManifest aManifest = TestPacks.manifest("pack a", "mods/a.jar", "a");
		PackDocument aDocument = TestPacks.document(aManifest);
		TestPacks.stageGeneration(storage, aDocument);
		GroupManifest.GroupFile bMod = new GroupManifest.GroupFile(bBytes.length, false, bHash, null);
		GroupManifest.Group bGroup = new GroupManifest.Group("", "pack b", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/b.jar", bMod));
		GroupManifest bManifest = new GroupManifest("def5678", "pack b", "", "", "", "", Map.of(), Map.of("main", bGroup));
		PackDocument bDocument = TestPacks.document(bManifest);
		TestPacks.stageGeneration(storage, bDocument);
		SelectionIntent aSelection = SelectionIntent.ofEnabled(Set.of("main"));
		SelectionIntent bSelection = SelectionIntent.ofEnabled(Set.of("main"));
		new ClientSelectionStore(storage.selectionFile()).put("abc1234", aSelection);
		new ClientSelectionStore(storage.selectionFile()).put("def5678", bSelection);
		storage.writeActiveState(bDocument, bSelection);
		InstanceTree aTree = InstanceTree.of(new LiveIdentity("abc1234", aDocument.contentToken(), false, aSelection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/a.jar", aHash, aBytes.length)));
		InstanceTree bTree = InstanceTree.of(new LiveIdentity("def5678", bDocument.contentToken(), false, bSelection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/b.jar", bHash, bBytes.length)));
		aTree.write(storage);
		bTree.write(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(bTree.sha1(), Kind.INSTALL, "def5678", "install-b");
		journal.append(aTree.sha1(), Kind.INSTALL, "abc1234", "install-a");

		StateHistory.checkout(storage, 2);

		assertEquals("abc1234", storage.readActiveState().modpackId);
		assertEquals(aDocument.contentToken(), storage.readActiveState().contentToken);
		assertTrue(storage.readActiveState().detached);
		assertEquals("abc1234", storage.activeModpackId());
		assertEquals(aSelection, new ClientSelectionStore(storage.selectionFile()).get("abc1234").orElseThrow());
		assertEquals(bSelection, new ClientSelectionStore(storage.selectionFile()).get("def5678").orElseThrow());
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
		GroupManifest v1Manifest = TestPacks.manifest("generation one", "mods/test.jar", "one");
		PackDocument v1 = TestPacks.document(v1Manifest);
		GroupManifest.GroupFile v2Mod = new GroupManifest.GroupFile(two.length, false, twoHash, null);
		GroupManifest.Group v2Group = new GroupManifest.Group("", "generation two", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("mods/test.jar", v2Mod));
		GroupManifest v2Manifest = new GroupManifest("abc1234", "generation two", "", "", "", "", Map.of(), Map.of("main", v2Group));
		PackDocument v2 = TestPacks.document(v2Manifest);
		TestPacks.stageGeneration(storage, v1);
		TestPacks.stageGeneration(storage, v2);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		new ClientSelectionStore(storage.selectionFile()).put("abc1234", selection);
		storage.writeActiveState(v2, selection);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, two);
		InstanceTree v1Tree = InstanceTree.of(new LiveIdentity("abc1234", v1.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", oneHash, one.length)));
		InstanceTree v2Tree = InstanceTree.of(new LiveIdentity("abc1234", v2.contentToken(), false, selection, List.of()),
				List.of(new TrackedFile(Root.PROJECTION, "", "mods/test.jar", twoHash, two.length)));
		v1Tree.write(storage);
		v2Tree.write(storage);
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(v1Tree.sha1(), Kind.INSTALL, "abc1234", "install");
		journal.append(v2Tree.sha1(), Kind.UPDATE, "abc1234", "update");

		StateHistory.checkout(storage, 1);

		assertEquals("abc1234", storage.readActiveState().modpackId);
		assertEquals(v1.contentToken(), storage.readActiveState().contentToken);
		assertTrue(storage.readActiveState().detached);
		assertEquals("one", Files.readString(projected, StandardCharsets.UTF_8));
	}

	@Test
	void checkoutClearsPendingInstallWhenRestoringNoPackSnapshot() throws Exception {
		ClientStorage storage = storage();
		InstanceTree target = InstanceTree.of(LiveIdentity.empty(), List.of());
		target.write(storage);
		ClientStateJournal.open(storage).append(target.sha1(), Kind.DEACTIVATION, "abc1234", "deactivate");
		storage.writePendingInstall("abc1234");

		StateHistory.CheckoutResult result = StateHistory.checkout(storage, 1);

		assertEquals("", storage.activeModpackId());
		assertEquals("", storage.pendingInstallId());
		assertNull(storage.readActiveState());
		assertEquals(RestartDemand.NONE, result.restartDemand());
		assertTrue(result.changes().changes().isEmpty());
		assertEquals(Kind.DEACTIVATION, ClientStateJournal.open(storage).head().kind());
	}

	@Test
	void checkoutDefersLockedFilesAndRestoresTombstonesAndLauncherVersionsOnReplay() throws Exception {
		ClientStorage storage = storage();
		Path mmcPack = storage.gameDirectory().getParent().resolve("mmc-pack.json");
		Files.writeString(mmcPack, """
				{"formatVersion":1,"components":[{"uid":"net.minecraft","version":"1.21.1"},{"uid":"net.neoforged","version":"21.1.10"}]}
				""", StandardCharsets.UTF_8);
		byte[] bytes = "mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		GroupManifest manifest = TestPacks.manifest("pack", "mods/test.jar", "mod");
		PackDocument doc = TestPacks.document(manifest);
		TestPacks.stageGeneration(storage, doc);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		new ClientSelectionStore(storage.selectionFile()).put(manifest.modpackId(), selection);
		storage.writeOverlayState(manifest.modpackId(), Set.of("config/deleted.txt"));
		StateHistory.snapshotIfDirty(storage, Set.of(), Kind.LIVE, "", "pre-install");

		storage.writeActiveState(doc, selection);
		storage.writeOverlayState(manifest.modpackId(), Set.of("config/other.txt"));
		Files.writeString(mmcPack, """
				{"formatVersion":1,"components":[{"uid":"net.minecraft","version":"1.21.4"},{"uid":"net.neoforged","version":"21.4.2"}]}
				""", StandardCharsets.UTF_8);
		Path projected = storage.activePath("mods/test.jar");
		Files.createDirectories(projected.getParent());
		Files.write(projected, bytes);
		StateHistory.snapshotIfDirty(storage, Set.of(new Key(Root.PROJECTION, "", "mods/test.jar")), Kind.INSTALL, manifest.modpackId(), "install");

		UpdateCommit lockingCommit = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(projected)) throw new FileSystemException(target.toString(), null, "The process cannot access the file because it is being used by another process");
			}
		});
		UpdateCommit.Outcome deferred = lockingCommit.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(StateHistory.buildRestoreTransaction(storage, 1)), null));
		assertTrue(deferred instanceof UpdateCommit.Deferred);
		assertTrue(Files.exists(storage.transactionFile()));

		UpdateCommit.Outcome recovered = new UpdateCommit(storage).run(new UpdateCommit.Recover(null));
		assertTrue(recovered instanceof UpdateCommit.Applied);
		assertFalse(Files.exists(storage.transactionFile()));
		assertNull(storage.readActiveState());
		assertEquals("", storage.activeModpackId());
		assertFalse(Files.exists(projected));
		assertEquals(List.of("config/deleted.txt"), storage.readOverlayState(manifest.modpackId()).deletedPaths);
		assertEquals(new LauncherVersionSwapper.Versions("neoforge", "21.1.10", "1.21.1"), LauncherVersionSwapper.currentVersions(storage.gameDirectory()));
	}

	@Test
	void checkoutRefusesWhileAnUpdateTransactionIsPending() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "restored".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "config/pack.txt", hash, bytes.length)));
		tree.write(storage);
		ClientStateJournal.open(storage).append(tree.sha1(), Kind.LIVE, "", "txn-1");
		Files.createDirectories(storage.transactionFile().getParent());
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);

		assertEquals(StateHistory.Restorability.UPDATE_PENDING, StateHistory.views(storage).get(0).restorability());
		IOException error = assertThrows(IOException.class, () -> StateHistory.checkout(storage, 1));
		assertTrue(error.getMessage().contains("pending"));
		error = assertThrows(IOException.class, () -> StateHistory.forgetOlderThan(storage, 1));
		assertTrue(error.getMessage().contains("pending"));
	}

	@Test
	void timelinePinsReachTheReferenceSweep() throws Exception {
		ClientStorage storage = storage();
		String installed = store(storage, "installed-bytes");
		InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.PROJECTION, "", "mods/installed.jar", installed, "installed-bytes".length())));
		tree.write(storage);
		ClientStateJournal.open(storage).append(tree.sha1(), Kind.INSTALL, "abc1234", "txn-1");
		assertTrue(ClientObjectStore.referencedHashes(storage).contains(installed));
	}

	/**
	 * rc.7 named a tree by the compact form of the selection it wrote as three legacy fields. The name is proven against
	 * those bytes and the selection migrates in memory, so the stored file keeps answering its snapshots.
	 */
	@Test
	void readsARc7TreeAgainstTheHashOfTheSelectionItStored() throws Exception {
		ClientStorage storage = storage();
		String file = hash("player-jar");
		String stored = "{\"activeModpackId\":\"abc1234\",\"contentToken\":\"" + hash("generation") + "\",\"detached\":false,\"requestedGroups\":[\"extras\"],"
				+ "\"requestedCategories\":[],\"excludedGroups\":[\"old\"],\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"mods/player.jar\",\"sha1\":\""
				+ file + "\",\"size\":1}]}";
		String storedName = HashUtils.sha1(stored);
		Path treeFile = storage.stateHistoryTreeFile(storedName);
		Files.createDirectories(treeFile.getParent());
		String onDisk = ConfigTools.GSON.toJson(JsonParser.parseString(stored));
		Files.writeString(treeFile, onDisk, StandardCharsets.UTF_8);

		InstanceTree tree = InstanceTree.read(storage, storedName);

		SelectionIntent selection = tree.identity().selection();
		assertEquals(Set.of("extras"), selection.enabled());
		assertEquals(Set.of("old"), selection.disabled());
		assertEquals(List.of(new TrackedFile(Root.GAME_DIR, "", "mods/player.jar", file, 1)), tree.files());
		assertEquals(onDisk, Files.readString(treeFile, StandardCharsets.UTF_8), "The content-addressed file keeps the bytes its name hashes");
	}

	@Test
	void autoPruneKeepsRecentSnapshotsByCountAndAgeAndReclaimsUnreachableObjects() throws Exception {
		ClientStorage storage = storage();
		ClientStateJournal journal = ClientStateJournal.open(storage);
		String orphanHash = store(storage, "orphan-object");
		String keptHash = store(storage, "kept-object");
		InstanceTree keptTree = InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "config/kept.txt", keptHash, "kept-object".length())));
		keptTree.write(storage);

		int total = StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS + 3;
		for (int i = 0; i < total; i++) {
			String oldHash = store(storage, "snap-" + i);
			InstanceTree tree = i == total - 1
					? keptTree
					: InstanceTree.of(LiveIdentity.empty(), List.of(new TrackedFile(Root.GAME_DIR, "", "config/s" + i + ".txt", oldHash, ("snap-" + i).length())));
			tree.write(storage);
			journal.append(tree.sha1(), Kind.UPDATE, "abc1234", "tx-" + i);
		}

		// Within 30 days: all snapshots are kept, but unreachable orphan object is still reclaimed.
		StateHistory.AutoPruneResult recent = StateHistory.autoPrune(storage, Instant.now());
		assertEquals(0, recent.prunedSnapshots());
		assertEquals(total, ClientStateJournal.open(storage).entries().size());
		assertFalse(Files.exists(storage.objectFile(orphanHash)));
		assertTrue(Files.exists(storage.objectFile(keptHash)));

		// After 31 days: the 3 snapshots beyond AUTO_PRUNE_KEEP_SNAPSHOTS are pruned and their objects reclaimed.
		StateHistory.AutoPruneResult aged = StateHistory.autoPrune(storage, Instant.now().plus(StateHistory.AUTO_PRUNE_MAX_AGE).plusSeconds(3600));
		assertEquals(3, aged.prunedSnapshots());
		assertEquals(StateHistory.AUTO_PRUNE_KEEP_SNAPSHOTS, ClientStateJournal.open(storage).entries().size());
		assertTrue(Files.exists(storage.objectFile(keptHash)));
	}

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
}
