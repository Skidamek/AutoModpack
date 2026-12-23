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
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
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

	/** Two AutoModpack jars side by side end a Forge launch before any mod code runs, and none leaves the player without the mod. */
	@Test
	void modsHoldsExactlyOneJarWhereverTheSwapStops() throws Exception {
		for (String targetName : List.of("automodpack-new.jar", "automodpack-old.jar")) {
			int steps = targetName.equals("automodpack-old.jar") ? 1 : 2;
			for (int stop = 1; stop <= steps; stop++) {
				for (Stop how : Stop.values()) {
					Swap swap = swap(targetName);
					StoppingFiles files = new StoppingFiles(swap, stop, how);
					String at = targetName + " stopped at step " + stop + " " + how;

					if (how == Stop.HELD) {
						assertEquals(SelfUpdateSwap.CommitResult.DEFERRED, swap.commit(files), at);
					} else {
						assertThrows(Crash.class, () -> swap.commit(files), at);
					}
					Path onlyJar = swap.onlyJar();
					byte[] booted = Files.readAllBytes(onlyJar);
					assertTrue(swap.pinned(), at + ": the store must keep the new bytes until the swap is done");

					// The next boot runs that jar and still reads it by name, so it must stay what it was.
					SelfUpdateSwap.Recovery boot = swap.recover(onlyJar);
					assertArrayEquals(booted, Files.readAllBytes(onlyJar), at);
					assertEquals(boot == SelfUpdateSwap.Recovery.HELD, Files.exists(swap.record()), at);

					// The helper finishes after the game exits.
					assertEquals(SelfUpdateSwap.Recovery.COMPLETE, swap.recover(null), at);
					assertEquals(swap.target(), swap.onlyJar(), at);
					assertEquals("replacement", Files.readString(swap.target()), at);
					assertFalse(Files.exists(swap.record()), at);
					assertFalse(swap.pinned(), at);
				}
			}
		}
	}

	/** Releases up to rc.10 added the new jar before deleting the old one, so an update they started can leave both. */
	@Test
	void recoveryDeletesTheOldJarAnEarlierReleaseLeftBesideTheNewOne() throws Exception {
		Swap swap = swap("automodpack-new.jar");
		swap.writeRecord();
		Files.writeString(swap.target(), "replacement");

		assertEquals(SelfUpdateSwap.Recovery.COMPLETE, swap.recover(swap.target()));

		assertEquals(swap.target(), swap.onlyJar());
		assertFalse(Files.exists(swap.record()));
	}

	@Test
	void aJarThePlayerPutInPlaceOfTheOldOneIsLeftAlone() throws Exception {
		Swap swap = swap("automodpack-new.jar");
		swap.writeRecord();
		Files.delete(swap.current());
		Path chosen = Files.writeString(swap.current().resolveSibling("automodpack-chosen.jar"), "chosen by hand");

		assertEquals(SelfUpdateSwap.Recovery.COMPLETE, swap.recover(chosen));

		assertEquals(chosen, swap.onlyJar());
		assertFalse(Files.exists(swap.record()));
	}

	@Test
	void aNewerPlanReplacesAPendingOneThatNeverFinished() throws Exception {
		Swap first = swap("automodpack-new.jar");
		assertEquals(SelfUpdateSwap.CommitResult.DEFERRED, first.commit(new StoppingFiles(first, 1, Stop.HELD)));
		byte[] newer = "newer".getBytes(StandardCharsets.UTF_8);
		String newerHash = store(first.storage(), newer);

		assertEquals(
				SelfUpdateSwap.CommitResult.APPLIED,
				SelfUpdateSwap.commit(
						first.storage().gameDirectory(), first.storage().dataLocation(), "mods/automodpack-old.jar",
						"mods/automodpack-newer.jar", newerHash, newer.length, first.currentHash()));

		assertEquals("newer", Files.readString(first.onlyJar()));
		assertFalse(Files.exists(first.record()));
	}

	@Test
	void aCommitRefusesWhileAnEarlierOneStillOwesItsDelete() throws Exception {
		Swap swap = swap("automodpack-new.jar");
		swap.writeRecord();
		Files.writeString(swap.target(), "replacement");
		byte[] newer = "newer".getBytes(StandardCharsets.UTF_8);
		String newerHash = store(swap.storage(), newer);

		IOException failure = assertThrows(
				IOException.class,
				() -> SelfUpdateSwap.commit(
						swap.storage().gameDirectory(), swap.storage().dataLocation(), "mods/automodpack-new.jar",
						"mods/automodpack-newer.jar", newerHash, newer.length, swap.targetHash()));

		assertTrue(failure.getMessage().contains("already pending"));
		assertTrue(Files.readString(swap.record()).contains("mods/automodpack-old.jar"));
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

		SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null);

		assertFalse(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertFalse(Files.exists(recordFile(storage)));
		// A boot after a completed swap finds no record and changes nothing.
		SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null);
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
				SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null));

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
		assertDoesNotThrow(() -> SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null));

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
					SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null));
			assertTrue(Files.exists(recordFile(storage)));
			assertTrue(Files.exists(current));
			assertFalse(Files.exists(target));
		}

		assertEquals(
				SelfUpdateSwap.Recovery.COMPLETE,
				SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null));
		assertFalse(Files.exists(current));
		assertTrue(FileIntegrity.matches(target, replacement.length, replacementHash));
		assertFalse(Files.exists(recordFile(storage)));
	}

	@Test
	void aFailureThatIsNoHeldJarStillFailsTheRecovery() throws Exception {
		Swap swap = swap("automodpack-new.jar");
		swap.writeRecord();

		assertThrows(Crash.class, () -> swap.recover(null, new StoppingFiles(swap, 1, Stop.BEFORE)));

		assertTrue(Files.exists(swap.record()));
		assertEquals("old", Files.readString(swap.onlyJar()));
	}

	@Test
	void anUnreadableRecordIsSetAsideInsteadOfLoopingTheBoot() throws Exception {
		ClientStorage storage = storage();
		Path record = recordFile(storage);
		Files.createDirectories(record.getParent());
		Files.createSymbolicLink(record, record.getParent().resolve("elsewhere"));

		// A record that cannot even be read must not re-log and re-skip every boot either; it joins the evidence.
		assertDoesNotThrow(() -> SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), null));

		assertTrue(Files.notExists(record));
		try (var leftovers = Files.list(record.getParent())) {
			assertTrue(
					leftovers.anyMatch(
							path -> path.getFileName().toString().startsWith(record.getFileName() + ".corrupt-")));
		}
	}

	private enum Stop {
		BEFORE, AFTER, HELD
	}

	private static final class Crash extends IOException {
		Crash() {
			super("the process stopped here");
		}
	}

	/** Runs the real changes but stops at one of them, and checks after each that one whole jar is there. */
	private record StoppingFiles(Swap swap, int stop, Stop how, AtomicInteger step) implements SelfUpdateSwap.JarFiles {
		StoppingFiles(Swap swap, int stop, Stop how) {
			this(swap, stop, how, new AtomicInteger());
		}

		private interface Change {
			void run() throws IOException;
		}

		private void change(Path jar, Change change) throws IOException {
			boolean here = step.incrementAndGet() == stop;
			if (here && how == Stop.BEFORE) throw new Crash();
			if (here && how == Stop.HELD) {
				throw new FileSystemException(
						jar.toString(), null,
						"The process cannot access the file because it is being used by another process");
			}
			change.run();
			assertTrue(List.of("old", "replacement").contains(Files.readString(swap.onlyJar())));
			if (here) throw new Crash();
		}

		@Override
		public void overwrite(Path source, Path jar, long size, String sha1) throws IOException {
			change(jar, () -> DISK.overwrite(source, jar, size, sha1));
		}

		@Override
		public void rename(Path jar, Path target) throws IOException {
			change(jar, () -> DISK.rename(jar, target));
		}

		@Override
		public void delete(Path jar) throws IOException {
			change(jar, () -> DISK.delete(jar));
		}
	}

	private record Swap(
			ClientStorage storage,
			Path current,
			Path target,
			String currentHash,
			String targetHash,
			long targetSize) {
		SelfUpdateSwap.CommitResult commit(SelfUpdateSwap.JarFiles files) throws IOException {
			return SelfUpdateSwap.commit(
					storage.gameDirectory(), storage.dataLocation(), relative(storage, current),
					relative(storage, target), targetHash, targetSize, currentHash, files);
		}

		SelfUpdateSwap.Recovery recover(Path runningJar) throws IOException {
			return recover(runningJar, SelfUpdateSwap.JarFiles.DISK);
		}

		SelfUpdateSwap.Recovery recover(Path runningJar, SelfUpdateSwap.JarFiles files) throws IOException {
			return SelfUpdateSwap.recover(storage.gameDirectory(), storage.dataLocation(), runningJar, files);
		}

		void writeRecord() throws Exception {
			SelfUpdateSwapTest.writeRecord(
					storage, relative(storage, current), relative(storage, target), targetHash, targetSize,
					currentHash);
		}

		Path record() {
			return recordFile(storage);
		}

		Path onlyJar() throws IOException {
			try (Stream<Path> entries = Files.list(storage.modsDirectory())) {
				List<Path> jars = entries.filter(path -> path.toString().endsWith(".jar")).toList();
				assertEquals(1, jars.size(), jars.toString());
				return jars.get(0);
			}
		}

		boolean pinned() throws IOException {
			return SharedObjectOwnership.previewGlobalReferences(
					storage.dataLocation(), "test", Set.of(), Set.of(), referenced -> referenced.contains(targetHash));
		}
	}

	private Swap swap(String targetName) throws Exception {
		Path root = Files.createTempDirectory(temporaryDirectory, "swap");
		ClientStorage storage = TestDataRoot.openWithMods(root.resolve("game"), root.resolve("data"));
		Path current = Files.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		return new Swap(
				storage, current, storage.modsDirectory().resolve(targetName), HashUtils.getHash(current),
				store(storage, replacement), replacement.length);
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
