package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.SECOND_PACK;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The generated bundle lives on the active pointer; rc.7 records only seed the pointer's own generation. */
class ClientGeneratedBundlePointerTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aPointerWithoutABundleReadsAsBundleless() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		assertEquals("", active.bundleSha1);
		assertEquals(-1, active.bundleSize);
		assertNull(storage.activeBundle());
	}

	@Test
	void theRc7SidecarSeedsTheActiveGenerationAndCleansUp() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path data = temporaryDirectory.resolve("data");
		ClientStorage storage = TestDataRoot.open(game, data);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		String activeBundle = HashUtils.sha1("active-bundle");
		String otherBundle = HashUtils.sha1("other-bundle");
		Path sidecar = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE);
		Files.writeString(
				sidecar,
				"{\"schemaVersion\":1,\"states\":["
						+ entry(target.manifest().modpackId(), target.packTarget().contentToken(), activeBundle, 1)
						+ "," + entry(SECOND_PACK, HashUtils.sha1("other-generation"), otherBundle, 2) + "]}",
				StandardCharsets.UTF_8);

		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, data);

		ClientStorageJsons.ClientGenerationStateFields active = reopened.readActiveState();
		assertEquals(activeBundle, active.bundleSha1);
		assertEquals(1, active.bundleSize);
		assertFalse(Files.exists(sidecar), "the rebuildable legacy sidecar is removed after one import");
	}

	@Test
	void anRc7SidecarWithCopylessGenerationsImportsWithoutSettingItAside() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path data = temporaryDirectory.resolve("data");
		ClientStorage storage = TestDataRoot.open(game, data);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		String bundle = HashUtils.sha1("active-bundle");
		Path sidecar = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE);
		// rc.7 writes a state with no entries for every generation that generated no copy.
		String copyless = "{\"schemaVersion\":1,\"modpackId\":\"" + target.manifest().modpackId()
				+ "\",\"contentToken\":\"" + HashUtils.sha1("older-generation") + "\",\"selectionDigest\":\""
				+ HashUtils.sha1("selection") + "\",\"entries\":[]}";
		Files.writeString(
				sidecar,
				"{\"schemaVersion\":1,\"states\":[" + copyless + ","
						+ entry(target.manifest().modpackId(), target.packTarget().contentToken(), bundle, 1) + "]}",
				StandardCharsets.UTF_8);

		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, data);

		assertEquals(bundle, reopened.readActiveState().bundleSha1);
		assertFalse(Files.exists(sidecar));
		try (Stream<Path> files = Files.list(sidecar.getParent())) {
			assertEquals(List.of(), files.filter(file -> file.getFileName().toString().contains(".corrupt-")).toList());
		}
	}

	@Test
	void theRc1TreeSeedsTheActiveGenerationAndCleansUp() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path data = temporaryDirectory.resolve("data");
		ClientStorage storage = TestDataRoot.open(game, data);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		String bundle = HashUtils.sha1("tree-bundle");
		Path activeTree = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR)
				.resolve(target.manifest().modpackId())
				.resolve(target.packTarget().contentToken());
		Path otherTree = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR)
				.resolve(SECOND_PACK)
				.resolve(HashUtils.sha1("other-generation"));
		Files.createDirectories(activeTree);
		Files.createDirectories(otherTree);
		Files.writeString(
				activeTree.resolve(HashUtils.sha1("selection") + ".json"),
				entry(target.manifest().modpackId(), target.packTarget().contentToken(), bundle, 3),
				StandardCharsets.UTF_8);
		Files.writeString(
				otherTree.resolve(HashUtils.sha1("other-selection") + ".json"),
				entry(SECOND_PACK, HashUtils.sha1("other-generation"), HashUtils.sha1("other-bundle"), 4),
				StandardCharsets.UTF_8);

		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, data);

		assertEquals(bundle, reopened.readActiveState().bundleSha1);
		assertEquals(3, reopened.readActiveState().bundleSize);
		assertFalse(Files.exists(activeTree));
		assertFalse(Files.exists(otherTree), "the rebuildable legacy tree is removed after one import");
	}

	@Test
	void collectionPinsTheActivePointersBundle() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		byte[] bytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		String bundle = UpdateTestFixtures.store(storage, bytes);
		storage.writeActiveState(
				ActivePointer.committed(
						target.document(), target.selection().intent(),
						List.of(new UpdatePlan.NestedCopy("mods/automodpack-generated.jar", bundle, bytes.length))));
		String orphan = UpdateTestFixtures.store(storage, "orphan".getBytes(StandardCharsets.UTF_8));

		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));

		assertTrue(Files.exists(storage.objectFile(bundle)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
		assertEquals(1, result.deletedObjectCount());
	}

	private static String entry(String modpackId, String contentToken, String bundleSha1, long size) {
		return "{\"schemaVersion\":1,\"modpackId\":\"" + modpackId + "\",\"contentToken\":\"" + contentToken
				+ "\",\"selectionDigest\":\"" + HashUtils.sha1("selection")
				+ "\",\"entries\":[{\"logicalPath\":\"mods/automodpack-generated.jar\",\"sha1\":\"" + bundleSha1
				+ "\",\"size\":" + size + "}]}";
	}
}
