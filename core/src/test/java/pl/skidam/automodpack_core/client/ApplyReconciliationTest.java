package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.write;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientGenerationDiff;
import pl.skidam.automodpack_core.update.ClientGenerationInventory;
import pl.skidam.automodpack_core.update.ClientGenerationReconcile;
import pl.skidam.automodpack_core.update.ClientGenerationVerdict;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.OverlayRows;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Reconciliation after an apply: edits and removals are the player's, pack drift is reset. */
class ApplyReconciliationTest {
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

	private static final String PACK_ID = "abc1234";
	private static final String EDITABLE_PATH = "config/settings.json";
	private static final byte[] DEFAULT = "server-default".getBytes(StandardCharsets.UTF_8);
	private static final String DEFAULT_SHA1 = HashUtils.sha1(DEFAULT);
	private static final long DEFAULT_SIZE = DEFAULT.length;
	private static final byte[] REPLACED = "server-replaced".getBytes(StandardCharsets.UTF_8);
	private static final String REPLACED_SHA1 = HashUtils.sha1(REPLACED);
	private static final long REPLACED_SIZE = REPLACED.length;

	@Test
	void aRemovedEditableFileStaysRemovedForTheVersionItWasRemovedFrom() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		reconcile(storage, packTarget);
		assertTrue(OverlayRows.row(storage, PACK_ID, EDITABLE_PATH, DEFAULT_SHA1, DEFAULT_SIZE).removal());

		reconcile(storage, packTarget);
		assertEquals(Set.of(EDITABLE_PATH), OverlayRows.removals(storage, PACK_ID));
		// Reconcile records what the player did to the installed version; a new server version is never answered by it.
		reconcile(storage, replaced(storage));
		assertTrue(OverlayRows.row(storage, PACK_ID, EDITABLE_PATH, DEFAULT_SHA1, DEFAULT_SIZE).removal());
		assertNull(storage.overlaySnapshot(PACK_ID).intent(EDITABLE_PATH, REPLACED_SHA1, REPLACED_SIZE));
		assertFalse(Files.exists(storage.gamePath(EDITABLE_PATH)));
	}

	@Test
	void editedEditableFileIsCapturedAsOverlay() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		byte[] edited = "player-edit".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), edited);
		reconcile(storage, packTarget);

		assertTrue(OverlayRows.removals(storage, PACK_ID).isEmpty());
		String overlayHash = OverlayRows.row(storage, PACK_ID, EDITABLE_PATH, DEFAULT_SHA1, DEFAULT_SIZE)
				.state()
				.sha1();
		assertEquals(HashUtils.sha1(edited), overlayHash);
		assertArrayEquals(edited, Files.readAllBytes(storage.objectFile(overlayHash)));
		assertArrayEquals(edited, Files.readAllBytes(storage.gamePath(EDITABLE_PATH)));
	}

	@Test
	void reconciliationSettlesALegacyRowOnTheInstalledVersionAndKeepsTheRest() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, true);
		OverlayRows.removeLegacy(storage, PACK_ID, EDITABLE_PATH);
		OverlayRows.removeLegacy(storage, PACK_ID, "config/removed-long-ago.toml");
		reconcile(storage, packTarget);
		assertNull(OverlayRows.row(storage, PACK_ID, EDITABLE_PATH, "", -1));
		assertTrue(OverlayRows.row(storage, PACK_ID, EDITABLE_PATH, DEFAULT_SHA1, DEFAULT_SIZE).removal());
		// A path the pack stopped shipping keeps its row: the version it answers may come back.
		assertTrue(OverlayRows.row(storage, PACK_ID, "config/removed-long-ago.toml", "", -1).removal());
	}

	@Test
	void aPackOwnedFileAModRewroteAfterItsUpdateIsResetWhileAnEditableOneIsKept() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		SelectedModpackTarget packTarget = install(storage, false);
		byte[] rewrite = "rewritten-by-mod".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath(EDITABLE_PATH), rewrite);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ClientGenerationReconcile.putBackDrift(
					storage, ClientGenerationVerdict.read(storage, packTarget, storage.clientConfig().current()));
		}
		assertArrayEquals(
				"server-default".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(storage.gamePath(EDITABLE_PATH)));
		assertTrue(
				Files.isRegularFile(storage.objectFile(HashUtils.sha1(rewrite))),
				"the rewrite is kept in the object store for history");

		ClientStorage editable = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("editable-game"), temporaryDirectory.resolve("editable-data"));
		SelectedModpackTarget editableTarget = install(editable, true);
		write(editable.gamePath(EDITABLE_PATH), rewrite);
		reconcile(editable, editableTarget);
		assertArrayEquals(rewrite, Files.readAllBytes(editable.gamePath(EDITABLE_PATH)));
		String overlayHash = OverlayRows.row(editable, PACK_ID, EDITABLE_PATH, DEFAULT_SHA1, DEFAULT_SIZE)
				.state()
				.sha1();
		assertEquals(HashUtils.sha1(rewrite), overlayHash);
		assertArrayEquals(rewrite, Files.readAllBytes(editable.objectFile(overlayHash)));
	}

	private static void reconcile(ClientStorage storage, SelectedModpackTarget target) throws Exception {
		try (FileCache cache = new FileCache(storage.fileCacheFile());
				ModFileCache mods = new ModFileCache(storage.modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationInventory
					.plan(storage, target, storage.clientConfig().current());
			ClientGenerationReconcile.reconcile(storage, observed);
		}
	}

	private static SelectedModpackTarget replaced(ClientStorage storage) throws Exception {
		byte[] replaced = "server-replaced".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(replaced), replaced);
		ModpackJsons.CompleteModpackContentFields fields = editableFields(replaced, true);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private static SelectedModpackTarget install(ClientStorage storage, boolean editable) throws Exception {
		byte[] packBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(packBytes), packBytes);
		ModpackJsons.CompleteModpackContentFields fields = editableFields(packBytes, editable);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		storage.selections().put(document.manifest().modpackId(), target.selection().intent());
		storage.writeActiveState(new ActivePointer(document, null));
		return target;
	}

	private static ModpackJsons.CompleteModpackContentFields editableFields(byte[] content, boolean editable) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK_ID;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(
				EDITABLE_PATH, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(content.length), editable, HashUtils.sha1(content), "0"));
		group.files = files;
		fields.groups = Map.of("main", group);
		return fields;
	}
}
