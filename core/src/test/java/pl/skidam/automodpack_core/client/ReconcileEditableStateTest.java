package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** Reconciliation after an apply: an editable file's removal or edit is the player's, a pack-owned file's drift is reset. */
class ReconcileEditableStateTest {
	@TempDir
	Path temporaryDirectory;

	private static final String PACK_ID = "abc1234";
	private static final String EDITABLE_PATH = "config/settings.json";
	private static final String REPLACED_HASH = "2222222222222222222222222222222222222222";

	@Test
	void removedEditableFileStaysDeletedUntilThePackReplacesIt() throws Exception {
		ClientStorage storage = storage();
		SelectedModpackTarget packTarget = install(storage);
		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);

		// A same-content update keeps the removal; the pack replacing the content spends it and the file comes back.
		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);
		reconcile(storage, replaced(storage));
		assertTrue(storage.readOverlayState(PACK_ID).deletedPaths.isEmpty());
		assertFalse(Files.exists(storage.gamePath(EDITABLE_PATH)));
	}

	@Test
	void editedEditableFileIsCapturedAsOverlay() throws Exception {
		ClientStorage storage = storage();
		SelectedModpackTarget packTarget = install(storage);
		byte[] edited = "player-edit".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), edited);
		reconcile(storage, packTarget);

		assertTrue(storage.readOverlayState(PACK_ID).deletedPaths.isEmpty());
		assertTrue(Arrays.equals(edited, Files.readAllBytes(storage.overlayFile(PACK_ID, EDITABLE_PATH))));
		assertTrue(Arrays.equals(edited, Files.readAllBytes(storage.gamePath(EDITABLE_PATH))));
	}

	@Test
	void reconciliationDropsTombstonesThePackNoLongerShipsAsEditable() throws Exception {
		// #580: a tombstone left behind by a recovered update (rc.4/rc.5 only cleaned them on the live path) must not
		// suppress the file once a later generation ships the path again.
		ClientStorage storage = storage();
		SelectedModpackTarget packTarget = install(storage);
		storage.writeOverlayState(PACK_ID, Set.of(EDITABLE_PATH, "config/removed-long-ago.toml"));
		reconcile(storage, packTarget);
		assertEquals(List.of(EDITABLE_PATH), storage.readOverlayState(PACK_ID).deletedPaths);
	}

	@Test
	void aPackOwnedFileAModRewroteAfterItsUpdateIsResetWhileAnEditableOneIsKept() throws Exception {
		// The in-game apply landed both files; the running game then rewrote them on its way out.
		ClientStorage storage = storage();
		SelectedModpackTarget packTarget = install(storage, false);
		byte[] rewrite = "rewritten-by-mod".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), rewrite);
		reconcile(storage, packTarget);
		assertTrue(Arrays.equals("server-default".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(storage.gamePath(EDITABLE_PATH))));
		assertTrue(Files.isRegularFile(storage.objectFile(HashUtils.sha1(rewrite))), "the rewrite is kept in the object store for history");

		ClientStorage editable = TestDataRoot.open(temporaryDirectory.resolve("editable-game"), temporaryDirectory.resolve("editable-data"));
		SelectedModpackTarget editableTarget = install(editable, true);
		write(editable.gamePath(EDITABLE_PATH), rewrite);
		reconcile(editable, editableTarget);
		assertTrue(Arrays.equals(rewrite, Files.readAllBytes(editable.gamePath(EDITABLE_PATH))));
		assertTrue(Arrays.equals(rewrite, Files.readAllBytes(editable.overlayFile(PACK_ID, EDITABLE_PATH))));
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static void reconcile(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		try (FileCache cache = FileCache.open(storage.fileCacheFile()); ModFileCache mods = ModFileCache.open(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(target, storage.clientConfig().current(), ClientGenerationDiff.Scope.PLAN), cache, mods, request -> {});
			ClientGenerationDiff.reconcile(storage, observed, cache);
		}
	}

	private static SelectedModpackTarget replaced(ClientStorage storage) throws Exception {
		byte[] replaced = "server-replaced".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(replaced), replaced);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK_ID;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(EDITABLE_PATH, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(replaced.length), true, HashUtils.sha1(replaced), "0"));
		group.files = files;
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private static SelectedModpackTarget install(ClientStorage storage) throws Exception {
		return install(storage, true);
	}

	private static SelectedModpackTarget install(ClientStorage storage, boolean editable) throws Exception {
		byte[] packBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(packBytes), packBytes);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK_ID;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(EDITABLE_PATH, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(packBytes.length), editable, HashUtils.sha1(packBytes), "0"));
		group.files = files;
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		storage.selections().put(document.manifest().modpackId(), target.selection().intent());
		storage.writeActiveState(document);
		return target;
	}

	private static Path write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		if (Files.exists(path) && ImmutableFiles.isProtected(path)) Files.delete(path);
		return Files.write(path, bytes);
	}
}
