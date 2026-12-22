package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.SelfUpdateSwap;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The self-update installation outcomes: failures stay failures and held files defer. */
class SelfUpdaterOutcomeTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aNonLockCommitFailureReturnsFailedWithoutHandingOffOrRestarting() throws Exception {
		Fixture fixture = fixture();
		AtomicInteger handoffs = new AtomicInteger();
		IOException failure = new IOException("Self-update target changed after planning");

		SelfUpdater.InstallOutcome outcome = SelfUpdater.commitDownloaded(
				fixture.storage.gameDirectory(), fixture.storage.dataLocation(), fixture.current, fixture.target,
				fixture.targetHash, fixture.targetSize, fixture.currentHash,
				(gameDirectory, dataLocation, currentPath, targetPath, targetSha1, targetSize, currentSha1) -> {
					throw failure;
				}, () -> {
					handoffs.incrementAndGet();
					return null;
				});

		SelfUpdater.InstallOutcome.Failed failed = assertInstanceOf(SelfUpdater.InstallOutcome.Failed.class, outcome);
		assertTrue(failure == failed.cause());
		assertEquals(0, handoffs.get());
	}

	@Test
	void aTargetWithOtherBytesReturnsFailedAndLeavesNoPendingRecord() throws Exception {
		Fixture fixture = fixture();
		Files.writeString(fixture.target, "someone else's jar", StandardCharsets.UTF_8);

		SelfUpdater.InstallOutcome outcome = SelfUpdater.commitDownloaded(
				fixture.storage.gameDirectory(), fixture.storage.dataLocation(), fixture.current, fixture.target,
				fixture.targetHash, fixture.targetSize, fixture.currentHash);

		SelfUpdater.InstallOutcome.Failed failed = assertInstanceOf(SelfUpdater.InstallOutcome.Failed.class, outcome);
		assertTrue(failed.cause() instanceof IOException);
		assertTrue(failed.cause().getMessage().contains("Self-update target changed after planning"));
		assertTrue(Files.exists(fixture.current));
		assertFalse(Files.exists(fixture.recordFile));
	}

	@Test
	void aLockFailureDefersOnlyWhenTheHelperActuallyStarts() throws Exception {
		Fixture fixture = fixture();
		AtomicInteger handoffs = new AtomicInteger();

		SelfUpdater.InstallOutcome outcome = SelfUpdater.commitDownloaded(
				fixture.storage.gameDirectory(), fixture.storage.dataLocation(), fixture.current, fixture.target,
				fixture.targetHash, fixture.targetSize, fixture.currentHash,
				(gameDirectory, dataLocation, currentPath, targetPath, targetSha1, targetSize, currentSha1) -> {
					return SelfUpdateSwap.CommitResult.DEFERRED;
				}, () -> {
					handoffs.incrementAndGet();
					return null;
				});

		assertInstanceOf(SelfUpdater.InstallOutcome.Restarting.class, outcome);
		assertEquals(1, handoffs.get());
	}

	@Test
	void aFailedHelperHandoffReturnsFailedInsteadOfRestarting() throws Exception {
		Fixture fixture = fixture();
		IOException launchFailure = new IOException("helper process could not start");
		AtomicReference<IOException> launched = new AtomicReference<>();

		SelfUpdater.InstallOutcome outcome = SelfUpdater.commitDownloaded(
				fixture.storage.gameDirectory(), fixture.storage.dataLocation(), fixture.current, fixture.target,
				fixture.targetHash, fixture.targetSize, fixture.currentHash,
				(gameDirectory, dataLocation, currentPath, targetPath, targetSha1, targetSize, currentSha1) -> {
					return SelfUpdateSwap.CommitResult.DEFERRED;
				}, () -> {
					launched.set(launchFailure);
					return launchFailure;
				});

		SelfUpdater.InstallOutcome.Failed failed = assertInstanceOf(SelfUpdater.InstallOutcome.Failed.class, outcome);
		assertTrue(launched.get() == launchFailure);
		assertTrue(failed.cause() instanceof IOException);
		assertTrue(failed.cause().getMessage().contains("detached update helper"));
		assertTrue(failed.cause().getCause() == launchFailure);
	}

	@Test
	void onlyAJarInTheInstancesModsDirectoryIsReplaceable() {
		Path game = temporaryDirectory.resolve("game");
		assertTrue(SelfUpdater.isReplaceable(game, game.resolve("mods/automodpack.jar")));
		assertFalse(SelfUpdater.isReplaceable(game, game.resolve("mods/nested/automodpack.jar")));
		assertFalse(SelfUpdater.isReplaceable(game, temporaryDirectory.resolve("elsewhere/mods/automodpack.jar")));
	}

	private Fixture fixture() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Path current = Files
				.writeString(storage.modsDirectory().resolve("automodpack-old.jar"), "old", StandardCharsets.UTF_8);
		Path target = storage.modsDirectory().resolve("automodpack-new.jar");
		byte[] replacement = "replacement".getBytes(StandardCharsets.UTF_8);
		String targetHash = store(storage, replacement);
		return new Fixture(
				storage, current, target, targetHash, replacement.length, HashUtils.getHash(current),
				storage.gameDirectory().resolve(StoragePaths.SELF_UPDATE_FILE));
	}

	private record Fixture(
			ClientStorage storage,
			Path current,
			Path target,
			String targetHash,
			long targetSize,
			String currentHash,
			Path recordFile) {}

	private static String store(ClientStorage storage, byte[] bytes) throws Exception {
		Path temporary = Files.createTempFile(storage.objectsDirectory(), ".object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		if (Files.exists(destination)) {
			Files.delete(temporary);
		} else Files.move(temporary, destination);
		return hash;
	}
}
