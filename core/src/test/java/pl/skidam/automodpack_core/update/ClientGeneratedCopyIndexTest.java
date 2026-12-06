package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.FIRST_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.SECOND_PACK;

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

/**
 * The generated-copy index: the one-time legacy tree import, boot rebuilds, and records keyed by selection digest.
 */
class ClientGeneratedCopyIndexTest {
	private static final String CONTENT_TOKEN = HashUtils.sha1("generation");
	private static final String SELECTION_DIGEST = HashUtils.sha1("selection");

	@TempDir
	Path temporaryDirectory;

	@Test
	void stateWrittenInAForgottenFormatReadsEmpty() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("forgotten-game"), temporaryDirectory.resolve("forgotten-data"));
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\":2,\"generatedCopies\":[]}", StandardCharsets.UTF_8);
		assertFalse(GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST).hasBundle());
	}

	@Test
	void legacyPerIdentityTreeIsImportedOnceAtInitialization() throws Exception {
		seedLegacyTree();
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("legacy-game"), temporaryDirectory.resolve("legacy-data"));
		GeneratedCopyState state = GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST);
		assertEquals(HashUtils.sha1("nested"), state.bundleSha1());
		assertEquals(1, state.bundleSize());
		assertFalse(Files.exists(storage.generatedCopiesDirectory()));
		assertTrue(Files.exists(storage.runtimeFile()));
	}

	@Test
	void aLegacyTreeWithTwoSelectionsKeepsTheOneTheActivePointerCommittedUnder() throws Exception {
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main"));
		String appliedDigest = UpdateTransaction.digest(applied);
		Path game = temporaryDirectory.resolve("two-selections-game");
		Path legacy = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(legacy);
		Files.writeString(legacy.resolve(SELECTION_DIGEST + ".json"), legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
		Files.writeString(legacy.resolve(appliedDigest + ".json"), legacyDocument(FIRST_PACK, appliedDigest, HashUtils.sha1("applied"), "mods/applied.jar", 3), StandardCharsets.UTF_8);
		Path activeState = game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE);
		Files.createDirectories(activeState.getParent());
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = FIRST_PACK;
		state.contentToken = CONTENT_TOKEN;
		state.ownershipLedger = OwnershipLedger.empty(FIRST_PACK).toFields();
		state.selection = SelectionJsons.SelectionFields.from(applied);
		ConfigTools.writeAtomic(activeState, state);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("two-selections-data"));
		assertEquals(HashUtils.sha1("applied"), GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, appliedDigest).bundleSha1());
		assertEquals(3, GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, appliedDigest).bundleSize());
		assertFalse(GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST).hasBundle());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
	}

	@Test
	void theLegacyTreeImportDoesNotDropAnotherPacksEntry() throws Exception {
		Path game = temporaryDirectory.resolve("other-pack-game");
		Path legacy = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(legacy);
		Files.writeString(legacy.resolve(SELECTION_DIGEST + ".json"), legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
		String otherSelection = HashUtils.sha1("other-selection");
		Path other = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(SECOND_PACK).resolve(CONTENT_TOKEN).resolve(otherSelection + ".json");
		Files.createDirectories(other.getParent());
		Files.writeString(other, legacyDocument(SECOND_PACK, otherSelection, HashUtils.sha1("other-nested"), "mods/other.jar", 2), StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("other-pack-data"));
		assertEquals(2, GeneratedCopyState.loadAll(storage).size());
		assertEquals(HashUtils.sha1("other-nested"), GeneratedCopyState.read(storage, SECOND_PACK, CONTENT_TOKEN, otherSelection).bundleSha1());
		assertEquals(2, GeneratedCopyState.read(storage, SECOND_PACK, CONTENT_TOKEN, otherSelection).bundleSize());
	}

	@Test
	void asideLeftoversNeverBlockTheOwnershipSweep() throws Exception {
		Path game = temporaryDirectory.resolve("aside-game");
		Path generation = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(generation);
		Files.writeString(generation.resolve(HashUtils.sha1("gone") + ".json.corrupt-1757000000000"), "{}", StandardCharsets.UTF_8);
		Files.writeString(generation.resolve(".state.json.leftover.tmp"), "{}", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("aside-data"));
		ClientObjectStore.publishOwnership(storage);
		assertTrue(Files.exists(generation));
	}

	@Test
	void aLostIndexIsRebuiltForTheActiveGenerationAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("rebuild-game"), temporaryDirectory.resolve("rebuild-data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		String appliedDigest = UpdateTransaction.digest(target.selection().intent());
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\":1,\"generatedCopies\":[{\"schemaVersion\":1,\"modpackId\":\"" + target.manifest().modpackId() + "\",\"contentToken\":\""
				+ target.packTarget().contentToken() + "\",\"selectionDigest\":\"" + appliedDigest + "\",\"entries\":[{\"logicalPath\":\"mods/automodpack-generated.jar\",\"sha1\":\""
				+ HashUtils.sha1("stale-bundle") + "\",\"size\":7}]}]}", StandardCharsets.UTF_8);
		GeneratedCopyState.rebuildActive(storage);
		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), appliedDigest);
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
		SelectionIntent applied = new SelectionIntent(Set.of("main"), Set.of(), ClientPlatform.LINUX);
		assertEquals(rebuilt, GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(applied)));
	}

	@Test
	void aRecordUnderASupersededSelectionDigestIsRebuiltAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("superseded-game"), temporaryDirectory.resolve("superseded-data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		GeneratedCopyState.fromCopies(target.manifest().modpackId(), target.packTarget().contentToken(), HashUtils.sha1("rc7-selection"), List.of()).write(storage);
		GeneratedCopyState.rebuildActive(storage);
		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(target.selection().intent()));
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
	}

	private void seedLegacyTree() throws IOException {
		Path legacy = temporaryDirectory.resolve("legacy-game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN).resolve(SELECTION_DIGEST + ".json");
		Files.createDirectories(legacy.getParent());
		Files.writeString(legacy, legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
	}

	private static String legacyDocument(String modpackId, String selectionDigest, String nestedHash, String logicalPath, long size) {
		return "{\"schemaVersion\":1,\"modpackId\":\"" + modpackId + "\",\"contentToken\":\"" + CONTENT_TOKEN + "\",\"selectionDigest\":\"" + selectionDigest
				+ "\",\"entries\":[{\"logicalPath\":\"" + logicalPath + "\",\"sha1\":\"" + nestedHash + "\",\"size\":" + size + "}]}";
	}
}
