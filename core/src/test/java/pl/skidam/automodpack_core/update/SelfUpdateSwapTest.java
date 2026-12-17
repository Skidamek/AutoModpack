package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

class SelfUpdateSwapTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void commitInstallsTheTargetJarAndRetiresTheCurrentOne() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		String currentHash = HashUtils.getHash(current);

		assertEquals(
				SelfUpdateSwap.CommitResult.APPLIED,
				SelfUpdateSwap.commit(
						storage.gameDirectory(), storage.dataLocation(), relative(storage, current),
						relative(storage, target), replacementHash, replacement.length, currentHash));

		assertFalse(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void aCommitWhoseTargetHasOtherBytesFailsBeforeWritingARecord() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = Files
				.writeString(storage.modsDirectory().resolve("automodpack-new.jar"), "other", StandardCharsets.UTF_8);
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);

		IOException failure = assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.commit(
						storage.gameDirectory(), storage.dataLocation(), relative(storage, current),
						relative(storage, target), replacementHash, replacement.length, HashUtils.getHash(current)));

		assertTrue(failure.getMessage().contains("Self-update target changed after planning"));
		assertEquals("other", Files.readString(target, StandardCharsets.UTF_8));
		assertTrue(Files.exists(current));
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void aCommitWhoseSupersededJarIsLockedIsDeferredWithTheRecordKept() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);

		SelfUpdateSwap.CommitResult result = SelfUpdateSwap.commit(
				storage.gameDirectory(), storage.dataLocation(), relative(storage, current), relative(storage, target),
				replacementHash, replacement.length, HashUtils.getHash(current), (gameDirectory, swap) -> {
					throw new FileSystemException(
							current.toString(), null,
							"The process cannot access the file because it is being used by another process");
				});

		assertEquals(SelfUpdateSwap.CommitResult.DEFERRED, result);
		assertTrue(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertTrue(Files.exists(recordFile(storage)));
	}

	@Test
	void aCommitRefusesWhileAnotherSwapIsPending() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		String currentHash = HashUtils.getHash(current);
		Path targetA = storage.modsDirectory().resolve("automodpack-a.jar");
		byte[] replacementA = "replacement-a".getBytes(StandardCharsets.UTF_8);
		String replacementAHash = store(storage, replacementA);
		writeRecord(
				storage, relative(storage, current), relative(storage, targetA), replacementAHash, replacementA.length,
				currentHash);
		Path targetB = storage.modsDirectory().resolve("automodpack-b.jar");
		byte[] replacementB = "replacement-b".getBytes(StandardCharsets.UTF_8);
		String replacementBHash = store(storage, replacementB);

		IOException failure = assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.commit(
						storage.gameDirectory(), storage.dataLocation(), relative(storage, current),
						relative(storage, targetB), replacementBHash, replacementB.length, currentHash));

		assertTrue(failure.getMessage().contains("already pending"));
		assertTrue(Files.exists(recordFile(storage)));
		assertTrue(Files.readString(recordFile(storage), StandardCharsets.UTF_8).contains("automodpack-a.jar"));
		assertTrue(Files.notExists(targetA));
		assertTrue(Files.notExists(targetB));
		assertTrue(Files.exists(current));
	}

	@Test
	void recoveryAppliesASwapInterruptedAfterStaging() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		String currentHash = HashUtils.getHash(current);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				currentHash);

		SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation());

		assertFalse(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertFalse(Files.exists(recordFile(storage)));
		// A boot after a completed swap finds no record and changes nothing.
		SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation());
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
	}

	@Test
	void recoveryRetiresTheCurrentJarThroughARelocatedModsDirectory() throws Exception {
		ClientStorage storage = storage();
		Path mods = storage.modsDirectory();
		Path relocatedMods = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		Files.delete(mods);
		try {
			Files.createSymbolicLink(mods, relocatedMods);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		Path current = Files.writeString(mods.resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = mods.resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		String currentHash = HashUtils.getHash(current);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				currentHash);

		assertEquals(
				SelfUpdateSwap.Recovery.COMPLETE,
				SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation()));

		assertFalse(Files.exists(relocatedMods.resolve("automodpack-old.jar")));
		assertTrue(
				FileIntegrity
						.matches(relocatedMods.resolve("automodpack-new.jar"), replacement.length, replacementHash));
		assertTrue(Files.isSymbolicLink(mods), "self-update recovery must keep the player's mods redirect");
		assertTrue(Files.isDirectory(relocatedMods), "self-update recovery must keep the redirect target");
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void rejectsTargetsOutsideTheModsDirectory() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);

		assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.commit(
						storage.gameDirectory(), storage.dataLocation(), relative(storage, current), "../outside.jar",
						replacementHash, replacement.length, HashUtils.getHash(current)));
		assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.commit(
						storage.gameDirectory(), storage.dataLocation(), relative(storage, current),
						"config/automodpack-new.jar", replacementHash, replacement.length, HashUtils.getHash(current)));
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void aSwapWhoseTargetBytesAreGoneIsSetAsideInsteadOfLoopingTheBoot() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		String currentHash = HashUtils.getHash(current);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				currentHash);
		Files.delete(storage.objectFile(replacementHash));

		// The record survives a crash-loop scenario in the wild; recovery must skip it, not kill every boot.
		assertDoesNotThrow(() -> SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation()));

		assertEquals("old", Files.readString(current));
		assertFalse(Files.exists(target));
		assertTrue(Files.notExists(recordFile(storage)));
		try (var leftovers = Files.list(recordFile(storage).getParent())) {
			assertTrue(
					leftovers.anyMatch(
							path -> path.getFileName()
									.toString()
									.startsWith(recordFile(storage).getFileName() + ".corrupt-")));
		}
	}

	@Test
	void aSecondRecoverySkipsWhileAnotherProcessHoldsTheLock() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				HashUtils.getHash(current));
		Path lockFile = storage.gameDirectory()
				.resolve(StoragePaths.SELF_UPDATE_LOCK_FILE)
				.toAbsolutePath()
				.normalize();
		Files.createDirectories(lockFile.getParent());

		try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
				FileLock held = channel.lock()) {
			assertEquals(
					SelfUpdateSwap.Recovery.BUSY,
					SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation()));
			assertTrue(Files.exists(recordFile(storage)));
			assertTrue(Files.exists(current));
			assertFalse(Files.exists(target));
		}

		assertEquals(
				SelfUpdateSwap.Recovery.COMPLETE,
				SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation()));
		assertFalse(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void aHeldSupersededJarIsDeferredWithTheRecordKept() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				HashUtils.getHash(current));

		SelfUpdateSwap.Recovery recovery = SelfUpdateSwap
				.recover(storage.gameDirectory(), storage.dataLocation(), (gameDirectory, swap) -> {
					throw new FileSystemException(
							current.toString(), null,
							"The process cannot access the file because it is being used by another process");
				});

		assertEquals(SelfUpdateSwap.Recovery.RETIRE_LOCKED, recovery);
		assertTrue(Files.exists(recordFile(storage)));
		assertTrue(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
	}

	@Test
	void anyOtherRetireFailureStillFailsTheRecovery() throws Exception {
		ClientStorage storage = storage();
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String replacementHash = store(storage, replacement);
		writeRecord(
				storage, relative(storage, current), relative(storage, target), replacementHash, replacement.length,
				HashUtils.getHash(current));
		IOException failure = new IOException("the storage device reported an I/O error");

		IOException thrown = assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), (gameDirectory, swap) -> {
					throw failure;
				}));

		assertSame(failure, thrown);
		assertTrue(Files.exists(recordFile(storage)));
	}

	@Test
	void anUnreadableRecordIsSetAsideInsteadOfLoopingTheBoot() throws Exception {
		ClientStorage storage = storage();
		Path record = recordFile(storage);
		Files.createDirectories(record.getParent());
		Files.createSymbolicLink(record, record.getParent().resolve("elsewhere"));

		// A record that cannot even be read must not re-log and re-skip every boot either; it joins the evidence.
		assertDoesNotThrow(() -> SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation()));

		assertTrue(Files.notExists(record));
		try (var leftovers = Files.list(record.getParent())) {
			assertTrue(
					leftovers.anyMatch(
							path -> path.getFileName().toString().startsWith(record.getFileName() + ".corrupt-")));
		}
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static Path recordFile(ClientStorage storage) {
		return storage.gameDirectory().resolve(StoragePaths.SELF_UPDATE_FILE);
	}

	private static String relative(ClientStorage storage, Path path) {
		return LogicalPath.normalize(storage.gameDirectory().relativize(path).toString());
	}

	private static void writeRecord(
			ClientStorage storage,
			String currentPath,
			String targetPath,
			String targetSha1,
			long targetSize,
			String currentSha1) throws Exception {
		StorageJsons.SelfUpdateFields record = new StorageJsons.SelfUpdateFields();
		record.currentPath = currentPath;
		record.targetPath = targetPath;
		record.targetSha1 = targetSha1;
		record.targetSize = targetSize;
		record.currentSha1 = currentSha1;
		Durable.rebuildable(recordFile(storage), StorageJsons.SelfUpdateFields.class, "Pending self-update record")
				.write(record);
	}

	private static String store(ClientStorage storage, byte[] bytes) throws Exception {
		Path temporary = Files.createTempFile(storage.objectsDirectory(), ".object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		if (Files.exists(destination)) {
			assertTrue(FileIntegrity.matches(destination, bytes.length, hash));
			Files.delete(temporary);
		} else Files.move(temporary, destination);
		return hash;
	}
}
