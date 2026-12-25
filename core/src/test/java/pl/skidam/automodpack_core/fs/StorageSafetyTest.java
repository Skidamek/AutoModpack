package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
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
}
