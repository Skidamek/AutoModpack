package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

class GeneratedCopyStateCorruptionTest {
	private static final String MODPACK_ID = "abc1234";
	private static final String CONTENT_TOKEN = HashUtils.sha1("generation");
	private static final String SELECTION_DIGEST = HashUtils.sha1("selection");

	@TempDir
	Path tempDir;

	@Test
	void stateWrittenInAForgottenFormatReadsEmpty() throws Exception {
		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));
		Path path = storage.runtimeFile();
		Files.writeString(path, "{\"schemaVersion\":2,\"generatedCopies\":[]}", StandardCharsets.UTF_8);

		GeneratedCopyState state = GeneratedCopyState.read(storage, MODPACK_ID, CONTENT_TOKEN, SELECTION_DIGEST);

		assertFalse(state.hasBundle());
	}

	/**
	 * The migration is an initialization step, so the legacy tree has to exist before the storage does: a reader that
	 * imported it would make every unlocked caller a writer, and two of those racing would drop each other's entries.
	 */
	@Test
	void legacyPerIdentityTreeIsImportedOnceAtInitialization() throws Exception {
		seedLegacyTree();
		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));

		GeneratedCopyState state = GeneratedCopyState.read(storage, MODPACK_ID, CONTENT_TOKEN, SELECTION_DIGEST);

		assertEquals(HashUtils.sha1("nested"), state.bundleSha1());
		assertEquals(1, state.bundleSize());
		assertFalse(Files.exists(storage.generatedCopiesDirectory()), "The imported legacy tree is gone, evidence aside");
		assertTrue(Files.exists(storage.runtimeFile()));
	}

	@Test
	void aLegacyTreeWithTwoSelectionsKeepsTheOneTheActivePointerCommittedUnder() throws Exception {
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main"));
		String appliedDigest = UpdateTransaction.digest(applied);
		seedLegacyTree();
		Path appliedFile = tempDir.resolve("game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(MODPACK_ID).resolve(CONTENT_TOKEN).resolve(appliedDigest + ".json");
		Files.writeString(appliedFile, legacyDocument(MODPACK_ID, appliedDigest, HashUtils.sha1("applied"), "mods/applied.jar", 3), StandardCharsets.UTF_8);
		Path activeState = tempDir.resolve("game").resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE);
		Files.createDirectories(activeState.getParent());
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = MODPACK_ID;
		state.contentToken = CONTENT_TOKEN;
		state.ownershipLedger = OwnershipLedger.empty(MODPACK_ID).toFields();
		state.selection = SelectionJsons.SelectionFields.from(applied);
		ConfigTools.writeAtomic(activeState, state);

		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));

		assertEquals(HashUtils.sha1("applied"), GeneratedCopyState.read(storage, MODPACK_ID, CONTENT_TOKEN, appliedDigest).bundleSha1());
		assertEquals(3, GeneratedCopyState.read(storage, MODPACK_ID, CONTENT_TOKEN, appliedDigest).bundleSize());
		assertFalse(GeneratedCopyState.read(storage, MODPACK_ID, CONTENT_TOKEN, SELECTION_DIGEST).hasBundle());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
	}

	@Test
	void theLegacyTreeImportDoesNotDropAnotherPacksEntry() throws Exception {
		seedLegacyTree();
		String otherSelection = HashUtils.sha1("other-selection");
		Path other = tempDir.resolve("game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve("def5678").resolve(CONTENT_TOKEN).resolve(otherSelection + ".json");
		Files.createDirectories(other.getParent());
		Files.writeString(other, legacyDocument("def5678", otherSelection, HashUtils.sha1("other-nested"), "mods/other.jar", 2), StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));

		assertEquals(2, GeneratedCopyState.loadAll(storage).size());
		assertEquals(HashUtils.sha1("other-nested"), GeneratedCopyState.read(storage, "def5678", CONTENT_TOKEN, otherSelection).bundleSha1());
		assertEquals(2, GeneratedCopyState.read(storage, "def5678", CONTENT_TOKEN, otherSelection).bundleSize());
	}

	@Test
	void asideLeftoversNeverBlockTheOwnershipSweep() throws Exception {
		seedLegacyTree();
		Path generationDirectory = tempDir.resolve("game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(MODPACK_ID).resolve(CONTENT_TOKEN);
		Files.createDirectories(generationDirectory);
		Files.writeString(generationDirectory.resolve(HashUtils.sha1("gone") + ".json.corrupt-1757000000000"), "{}", StandardCharsets.UTF_8);
		Files.writeString(generationDirectory.resolve(".state.json.leftover.tmp"), "{}", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));

		ClientObjectStore.publishOwnership(storage);

		assertTrue(Files.exists(generationDirectory), "Set-aside evidence stays where it lived");
	}

	@Test
	void aLostIndexIsRebuiltForTheActiveGenerationAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		// A record written before the record named the bundle cannot answer the applied selection, so it reads as absent
		// even though its identity matches; a whole unreadable runtime.json would also carry the projection marker, so
		// this test keeps the document readable and only the record stale.
		String appliedDigest = UpdateTransaction.digest(target.selection().intent());
		Files.writeString(storage.runtimeFile(),
				"{\"schemaVersion\":1,\"generatedCopies\":[{\"schemaVersion\":1,\"modpackId\":\"" + target.manifest().modpackId() + "\",\"contentToken\":\""
						+ target.packTarget().contentToken() + "\",\"selectionDigest\":\"" + appliedDigest
						+ "\",\"entries\":[{\"logicalPath\":\"mods/automodpack-generated.jar\",\"sha1\":\"" + HashUtils.sha1("stale-bundle") + "\",\"size\":7}]}]}",
				StandardCharsets.UTF_8);

		GeneratedCopyState.rebuildActive(storage);

		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), appliedDigest);
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size(), "Only the active generation is rebuilt");
		SelectionIntent applied = new SelectionIntent(Set.of("main"), Set.of(), ClientPlatform.LINUX);
		GeneratedCopyState read = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(applied));
		assertEquals(rebuilt, read, "The rebuilt record answers to the selection the pointer committed under");
	}

	/**
	 * rc.7 hashed the selection differently, so its record answers no reader of this build: the generation is rebuilt from
	 * the installed bundle instead of being skipped as already recorded.
	 */
	@Test
	void aRecordUnderASupersededSelectionDigestIsRebuiltAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		GeneratedCopyState.fromCopies(target.manifest().modpackId(), target.packTarget().contentToken(), HashUtils.sha1("rc7-selection"), List.of()).write(storage);

		GeneratedCopyState.rebuildActive(storage);

		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(target.selection().intent()));
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size(), "The superseded record is replaced, never kept beside the rebuilt one");
	}

	private void seedLegacyTree() throws IOException {
		Path legacy = tempDir.resolve("game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(MODPACK_ID).resolve(CONTENT_TOKEN).resolve(SELECTION_DIGEST + ".json");
		Files.createDirectories(legacy.getParent());
		Files.writeString(legacy, legacyDocument(MODPACK_ID, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
	}

	private static String legacyDocument(String modpackId, String selectionDigest, String nestedHash, String logicalPath, long size) {
		return "{\"schemaVersion\":1,\"modpackId\":\"" + modpackId + "\",\"contentToken\":\"" + CONTENT_TOKEN + "\",\"selectionDigest\":\"" + selectionDigest
				+ "\",\"entries\":[{\"logicalPath\":\"" + logicalPath + "\",\"sha1\":\"" + nestedHash + "\",\"size\":" + size + "}]}";
	}
}
