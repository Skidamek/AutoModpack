package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Cross-file storage invariants: CAS healing and pointer copy isolation. */
class StorageSafetyTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void storeObjectOverwritesASameSizeBitFlipAtTheContentAddress() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		byte[] bytes = "policy-document".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, sha1, bytes);
		Path object = storage.objectFile(sha1);
		assertArrayEquals(bytes, Files.readAllBytes(object));

		byte[] flipped = bytes.clone();
		flipped[0] ^= 1;
		assertNotEquals(sha1, HashUtils.sha1(flipped));
		ImmutableFiles.unprotect(object);
		Files.write(object, flipped);
		// A distinct mtime makes the named tripwire's disturbance unambiguous on coarse-timestamp filesystems.
		Files.setLastModifiedTime(object, FileTime.fromMillis(System.currentTimeMillis() + 5_000L));
		assertEquals(bytes.length, Files.size(object));
		assertFalse(FileIntegrity.matchesNamed(object, bytes.length, sha1, storage.identity().files));

		ClientObjectStore.storeObject(storage, sha1, bytes);

		assertArrayEquals(bytes, Files.readAllBytes(object));
	}

	@Test
	void mutatingOneReadActiveStateCannotCorruptTheCachedPointer() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("copy-game"), temporaryDirectory.resolve("copy-data"));
		String modpackId = "abc1234";
		byte[] content = "core-file".getBytes(StandardCharsets.UTF_8);
		GroupFileFields file = new GroupFileFields(
				String.valueOf(content.length), false, HashUtils.sha1(content), null);
		ModpackGroupFields group = new ModpackGroupFields();
		group.name = "Core";
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = new TreeMap<>(Map.of("config/core.txt", file));
		ModpackJsons.CompleteModpackContentFields manifest = new ModpackJsons.CompleteModpackContentFields();
		manifest.modpackId = modpackId;
		manifest.modpackName = "copy isolation";
		manifest.automodpackVersion = "test";
		manifest.loader = "fabric";
		manifest.loaderVersion = "0.16.0";
		manifest.mcVersion = "1.20.1";
		manifest.groups = new TreeMap<>(Map.of("core", group));

		OwnershipLedger ledger = OwnershipLedger.empty(modpackId);
		ClientStorageJsons.ClientGenerationStateFields active = new ClientStorageJsons.ClientGenerationStateFields();
		active.modpackId = modpackId;
		active.contentToken = ContentTree.fromManifest(GroupManifestValidator.validate(manifest)).token();
		active.ownershipLedger = ledger.toFields();
		active.manifest = manifest;
		active.bundleSha1 = "";
		active.bundleSize = -1;
		ClientStorageJsons.ClientStateFields state = new ClientStorageJsons.ClientStateFields();
		state.active = active;

		Path stateFile = storage.stateFile();
		Files.createDirectories(stateFile.getParent());
		DurableFiles.writeAtomic(stateFile, ConfigTools.GSON.toJson(state).getBytes(StandardCharsets.UTF_8));

		ClientStorageJsons.ClientGenerationStateFields first = storage.readActiveState();
		ClientStorageJsons.ClientGenerationStateFields second = storage.readActiveState();
		assertNotNull(first);
		assertNotNull(second);
		assertNotSame(first.manifest, second.manifest);
		assertNotSame(first.ownershipLedger, second.ownershipLedger);

		first.manifest.modpackId = "tampered";
		first.manifest.groups.clear();
		first.ownershipLedger.digest = "tampered";

		ClientStorageJsons.ClientGenerationStateFields third = storage.readActiveState();
		assertNotNull(third);
		assertEquals(modpackId, third.manifest.modpackId);
		assertEquals(1, third.manifest.groups.size());
		assertEquals(modpackId, third.ownershipLedger.modpackId);
		assertEquals(ledger.digest(), third.ownershipLedger.digest);
	}
}
