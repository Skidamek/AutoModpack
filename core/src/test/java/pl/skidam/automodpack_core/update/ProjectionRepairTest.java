package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;

/** Detached ownership, attach re-sealing, and the storage conditions a projection write can report. */
class ProjectionRepairTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage storage() throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory);
	}

	@Test
	void attachingRestoresTheSharedInodeDetachBroke() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "committed".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/committed.jar", "mod", false, hash, bytes.length);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(
					new ActiveProjection(storage, cache, null)
							.converge(
									ProjectionTestFixtures.rows(storage, Map.of("mods/committed.jar", "committed")),
									ActiveProjection.Hooks.NONE)
							.converged());
		}
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		Path file = storage.activePath("mods/committed.jar");
		Path object = storage.objectFile(hash);
		assertTrue(FileIntegrity.sameInode(file, object));
		String modpackId = storage.readActiveState().modpackId;
		new ProjectionOwnership(storage).declareDetached(modpackId);
		assertFalse(FileIntegrity.sameInode(file, object));
		storage.setDetached(modpackId, false);
		new ProjectionOwnership(storage).reconcile();
		assertTrue(FileIntegrity.sameInode(file, object));
		assertEquals("committed", Files.readString(file, StandardCharsets.UTF_8));
	}

	@Test
	void storageConditionsAreFailuresNotHeldFiles() {
		String file = temporaryDirectory.resolve("a.jar").toString();
		for (String reason : List.of(
				"No space left on device", "Disk quota exceeded", "Read-only file system", "Operation not supported",
				"Function not implemented", "Input/output error")) {
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), false), reason);
		}
		for (String reason : List.of(
				"There is not enough space on the disk", "The media is write protected",
				"The request is not supported")) {
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), true), reason);
		}
		assertEquals(
				"the disk is full", StorageConditions
						.condition(new IOException(new FileSystemException(file, null, "No space left on device")), 0));
		assertEquals(
				"the filesystem is read-only",
				StorageConditions.condition(new FileSystemException(file, null, "Read-only file system"), 0));
		assertTrue(
				StorageConditions.isLockFailure(
						new FileSystemException(
								file, null,
								"The process cannot access the file because it is being used by another process"),
						true));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "Text file busy"), false));
	}

	@Test
	void aFullDiskIsDecidedByTheStoreInAnyLanguage() throws Exception {
		Path file = Files.createFile(temporaryDirectory.resolve("a.jar"));
		List<String> localized = List
				.of("Brak miejsca na urządzeniu", "Za mało miejsca na dysku.", "Kein Speicherplatz mehr verfügbar");
		StorageConditions.Stores real = StorageConditions.stores;
		try {
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 512 * 1024);
			for (String reason : localized) {
				FileSystemException failure = new FileSystemException(file.toString(), null, reason);
				assertFalse(StorageConditions.isLockFailure(failure, false, 64 * 1024), reason);
				assertFalse(StorageConditions.isLockFailure(failure, true, 64 * 1024), reason);
				assertTrue(StorageConditions.condition(failure, 64 * 1024).startsWith("the disk is full"));
			}
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 10L << 30);
			assertTrue(
					StorageConditions.condition(
							new FileSystemException(file.toString(), null, "Brak miejsca na urządzeniu"),
							64 * 1024) == null);
			assertTrue(
					StorageConditions.isLockFailure(
							new FileSystemException(
									file.toString(), null,
									"Proces nie może uzyskać dostępu do pliku, ponieważ jest on używany przez inny proces."),
							true));
			assertNotNull(
					StorageConditions
							.condition(new FileSystemException(file.toString(), null, "Brak miejsca"), (10L << 30)));
			assertTrue(
					StorageConditions.isLockFailure(
							new FileSystemException(file.toString(), null, "Locking not supported by this driver"),
							true));
			StorageConditions.stores = existing -> new StorageConditions.Store(true, 10L << 30);
			assertEquals(
					"the filesystem is read-only", StorageConditions.condition(
							new FileSystemException(file.toString(), null, "System plików tylko do odczytu"), 0));
		} finally {
			StorageConditions.stores = real;
		}
	}
}
