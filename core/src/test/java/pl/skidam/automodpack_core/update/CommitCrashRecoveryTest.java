package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * Recovery from torn publications and journal retirement, live drift, and plan rebuilding at the recovery door.
 */
class CommitCrashRecoveryTest extends CommitCrashFixtures {
	@Test
	void recoveryRebuildsAPartialProjectionSwapFromCas() throws Exception {
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("old-projection");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures
				.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(oldTarget, "mods/old.jar", oldBytes), oldTarget));

		byte[] newBytes = bytes("new-projection");
		String newHash = store(storage, newBytes);
		GroupManifest newManifest = GroupManifestValidator
				.validate(UpdateTestFixtures.fields("mods/new.jar", "mod", false, newHash, newBytes.length));
		PackDocument newRecord = PackDocument.create(
				newManifest, TestPacks.policySha1(newManifest), Instant.parse("2026-01-02T00:00:00Z"),
				oldTarget.document().ownershipLedger());
		SelectionIntent intent = oldTarget.selection().intent();
		TestPacks.stageGeneration(storage, newRecord);
		SelectedModpackTarget newTarget = SelectedModpackTarget
				.prepare(newRecord, intent, intent, ClientPlatform.LINUX);
		UpdatePlan newPlan = projectionPlan(newTarget, "mods/new.jar", newBytes);
		new UpdateJournal(storage).write(
				UpdateTestFixtures.createTransaction(storage, newPlan, newTarget), UpdateTransaction.Phase.PREPARING);
		Files.move(storage.activeDirectory(), storage.legacyBackupDirectory());
		Files.createDirectories(storage.activeDirectory().resolve("mods"));
		Files.writeString(storage.activePath("mods/partial.jar"), "partial", StandardCharsets.UTF_8);

		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover()));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/new.jar"), newBytes.length, newHash));
		assertFalse(Files.exists(storage.activePath("mods/partial.jar")));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void orphanedPublicationDirectoriesAreSweptSoTheNextUpdateAppliesItsLiveOperations() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.legacyIncomingDirectory().resolve("mods"));
		Files.writeString(storage.legacyIncomingDirectory().resolve("mods/stale.jar"), "stale", StandardCharsets.UTF_8);
		Files.createDirectories(storage.legacyBackupDirectory());
		Files.writeString(storage.legacyBackupDirectory().resolve("old.jar"), "old", StandardCharsets.UTF_8);
		PublicationSweep.sweepUnpinnedDirectories(storage);
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));

		byte[] bytes = bytes("live-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/applied.json", "config", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "config/applied.json", OperationType.INSTALL_OBJECT, hash,
								bytes.length, null),
						PlanRows.operation(
								Root.GAME_DIR, "config/applied.json", OperationType.INSTALL_OBJECT, hash, bytes.length,
								null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "config/applied.json", true, hash, bytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/applied.json", true, hash, bytes.length)));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertArrayEquals(bytes, Files.readAllBytes(storage.gameDirectory().resolve("config/applied.json")));
	}

	@Test
	void aFreshApplyWhoseFileChangedAfterPlanningWritesNothing() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/replanned.json", "config", false, expectedHash, expectedBytes.length);
		UpdatePlan plan = gamePlan(target, "config/replanned.json", expectedBytes, null);
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		Path live = storage.gameDirectory().resolve("config/replanned.json");
		byte[] newerBytes = bytes("newer-player-file");
		Files.createDirectories(live.getParent());
		Files.write(live, newerBytes);
		assertInstanceOf(UpdateCommit.ReplanRequired.class, commit(storage, transaction, target));
		assertArrayEquals(newerBytes, Files.readAllBytes(live));
		assertFalse(Files.exists(storage.transactionFile()));
		assertNull(storage.readActiveState());
	}

	@Test
	void helperRecoveryFinishesAPartialApplyThatAlreadyWroteCapturedAbsentFiles() throws Exception {
		ClientStorage storage = storage();
		byte[] configBytes = bytes("configured=true\n");
		String configHash = store(storage, configBytes);
		byte[] oldPack = bytes("old-resource-pack");
		byte[] newPack = bytes("new-resource-pack");
		String oldPackHash = store(storage, oldPack);
		String newPackHash = store(storage, newPack);
		SelectedModpackTarget target = twoFileTarget(
				storage, "config/first.properties", "config/later.properties", configHash, configBytes.length,
				newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(liveConfig.getParent());
		Files.write(liveConfig, configBytes);
		Files.write(livePack, oldPack);
		UpdatePlan plan = twoFilePlan(target, configHash, configBytes, newPackHash, newPack, oldPackHash, configBytes);
		new UpdateJournal(storage)
				.write(UpdateTestFixtures.createTransaction(storage, plan, target), UpdateTransaction.Phase.PREPARING);

		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover()));
		assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
		assertArrayEquals(newPack, Files.readAllBytes(livePack));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void recoverySkipsAlreadyWrittenFilesAfterAShareLockedLaterFile() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS);
		OpenOption noShareDelete = noShareDelete();
		Assumptions.assumeTrue(noShareDelete != null);
		ClientStorage storage = storage();
		byte[] configBytes = bytes("configured=true\n");
		String configHash = store(storage, configBytes);
		byte[] oldPack = bytes("old-resource-pack");
		byte[] newPack = bytes("new-resource-pack");
		String oldPackHash = store(storage, oldPack);
		String newPackHash = store(storage, newPack);
		SelectedModpackTarget target = twoFileTarget(
				storage, "config/first.properties", "config/later.properties", configHash, configBytes.length,
				newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(livePack.getParent());
		Files.write(livePack, oldPack);
		UpdatePlan plan = twoFilePlan(target, configHash, configBytes, newPackHash, newPack, oldPackHash, null);

		try (FileChannel ignored = FileChannel
				.open(livePack, StandardOpenOption.READ, StandardOpenOption.WRITE, noShareDelete)) {
			UpdateCommit.Outcome deferred = commit(storage, plan, target);
			assertEquals(
					UpdateTransaction.Status.DEFERRED_LOCKED, deferred.status(),
					() -> "share-locked later file was " + deferred);
			assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
			assertArrayEquals(oldPack, Files.readAllBytes(livePack));
		}
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover()));
		assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
		assertArrayEquals(newPack, Files.readAllBytes(livePack));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void anUnreadableLiveFileIsALockOrFailureInsteadOfDrift() throws Exception {
		Assumptions.assumeTrue(temporaryDirectory.getFileSystem().supportedFileAttributeViews().contains("posix"));
		ClientStorage storage = storage();
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		byte[] plannedBytes = bytes("planned-game-file");
		String plannedHash = HashUtils.sha1(plannedBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/locked.bin", "config", false, expectedHash, expectedBytes.length);
		Path live = storage.gameDirectory().resolve("config/locked.bin");
		Files.createDirectories(live.getParent());
		Files.write(live, plannedBytes);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash,
								expectedBytes.length, null),
						PlanRows.operation(
								Root.GAME_DIR, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash,
								expectedBytes.length, plannedHash)),
				List.of(
						PlanRows.projected(
								Root.PROJECTION, "config/locked.bin", true, expectedHash, expectedBytes.length),
						PlanRows.projected(
								Root.GAME_DIR, "config/locked.bin", true, expectedHash, expectedBytes.length)),
				Set.of(), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/locked.bin", plannedHash, plannedBytes.length, false)),
				List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage)
				.write(UpdateTestFixtures.createTransaction(storage, plan, target), UpdateTransaction.Phase.PREPARING);
		Set<PosixFilePermission> previous = Files.getPosixFilePermissions(live);
		Files.setPosixFilePermissions(live, Set.of());
		try {
			try (var ignored = Files.newByteChannel(live, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
				Assumptions.assumeTrue(false, "this uid can still read a mode-000 file");
			} catch (AccessDeniedException expected) {
				// Expected: this uid cannot read a mode-000 file.
			}
			try {
				UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Recover());
				assertFalse(
						execution instanceof UpdateCommit.ReplanRequired,
						() -> "unreadable live file looked like drift: " + execution);
				assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, execution.status());
			} catch (UpdateExecutionException failure) {
				assertEquals(UpdateTransaction.Status.FAILED, persistedTransaction(storage).resultStatus);
			}
		} finally {
			Files.setPosixFilePermissions(live, previous);
		}
		assertArrayEquals(plannedBytes, Files.readAllBytes(live));
		assertTrue(Files.exists(storage.transactionFile()));
	}

	@Test
	void aRefusedApplyWritesNothingAndItsRebuiltPlanApplies() throws Exception {
		ClientStorage storage = storage();
		byte[] earlyBytes = bytes("early-game-file");
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(
				storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash,
				expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = bytes("newer-player-file");
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);

		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdateCommit.Outcome first = commit(storage, interruptedPlan, target);
		assertInstanceOf(UpdateCommit.ReplanRequired.class, first);
		assertFalse(Files.exists(storage.transactionFile()));
		assertFalse(Files.exists(storage.gameDirectory().resolve("config/early.txt")));
		assertArrayEquals(playerBytes, Files.readAllBytes(drifted));

		UpdatePlan rebuiltPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, playerHash);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, rebuiltPlan, target));
		assertArrayEquals(earlyBytes, Files.readAllBytes(storage.gameDirectory().resolve("config/early.txt")));
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void theReviewedCommitDoorRebuildsOnceAndReturnsThePlanThatApplied() throws Exception {
		ClientStorage storage = storage();
		byte[] earlyBytes = bytes("early-game-file");
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(
				storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash,
				expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = bytes("newer-player-file");
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);
		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdatePlan rebuiltPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, playerHash);

		UpdatePlan applied = commits(storage)
				.run(
						new UpdateCommit.Fresh(
								() -> UpdateCommit.Built
										.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
								cause -> UpdateCommit.Built
										.of(UpdateTestFixtures.createTransaction(storage, rebuiltPlan, target))))
				.requireApplied()
				.transaction()
				.plan();
		assertEquals(
				playerHash,
				applied.files()
						.stream()
						.filter(row -> row.root() == Root.GAME_DIR && row.relativePath().endsWith("replanned.json"))
						.findFirst()
						.orElseThrow()
						.expectedExistingHash());
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aSecondReplanRequiredPastTheRebuildIsTerminalOnTheReviewedDoor() throws Exception {
		ClientStorage storage = storage();
		byte[] earlyBytes = bytes("early-game-file");
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(
				storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash,
				expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		Files.write(drifted, bytes("newer-player-file"));
		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);

		assertThrows(
				UpdateReplanRequiredException.class,
				() -> commits(storage).run(
						new UpdateCommit.Fresh(
								() -> UpdateCommit.Built
										.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
								cause -> UpdateCommit.Built
										.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target))))
						.requireApplied());
		assertFalse(Files.exists(storage.transactionFile()));
		assertNull(storage.readActiveState());
	}

	private static UpdatePlan twoFilePlan(
			SelectedModpackTarget target,
			String configHash,
			byte[] configBytes,
			String laterHash,
			byte[] laterBytes,
			String oldLaterHash,
			byte[] liveConfig) {
		return UpdateTestFixtures.plan(
				target.manifest().modpackId(), target.packTarget(), List
						.of(
								PlanRows.operation(
										Root.PROJECTION, "config/first.properties", OperationType.INSTALL_OBJECT,
										configHash, configBytes.length, null),
								PlanRows.operation(
										Root.PROJECTION, "config/later.properties", OperationType.INSTALL_OBJECT,
										laterHash, laterBytes.length, null),
								PlanRows.operation(
										Root.GAME_DIR, "config/first.properties", OperationType.INSTALL_OBJECT,
										configHash, configBytes.length, null),
								PlanRows.operation(
										Root.GAME_DIR, "config/later.properties", OperationType.INSTALL_OBJECT,
										laterHash, laterBytes.length, oldLaterHash))
						.stream()
						.sorted(FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(
								Root.PROJECTION, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(
								Root.PROJECTION, "config/later.properties", true, laterHash, laterBytes.length),
						PlanRows.projected(
								Root.GAME_DIR, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(
								Root.GAME_DIR, "config/later.properties", true, laterHash, laterBytes.length)),
				Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(),
				List.of(
						PlanRows.baseline(Root.GAME_DIR, "config/first.properties", "", -1, true),
						PlanRows.baseline(
								Root.GAME_DIR, "config/later.properties", oldLaterHash, laterBytes.length, false)),
				List.of(), List.of(), ChangeSet.empty());
	}

	private static UpdatePlan retryPlan(
			SelectedModpackTarget target,
			String earlyHash,
			byte[] earlyBytes,
			String expectedHash,
			byte[] expectedBytes,
			String playerHash) {
		return UpdateTestFixtures.plan(
				target, List
						.of(
								PlanRows.operation(
										Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash,
										earlyBytes.length, null),
								PlanRows.operation(
										Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT,
										expectedHash, expectedBytes.length, playerHash),
								PlanRows.operation(
										Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT,
										expectedHash, expectedBytes.length, null))
						.stream()
						.sorted(FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(
								Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(
								Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static OpenOption noShareDelete() {
		try {
			Class type = Class.forName("com.sun.nio.file.ExtendedOpenOption");
			return (OpenOption) Enum.valueOf(type, "NOSHARE_DELETE");
		} catch (ReflectiveOperationException | IllegalArgumentException e) {
			return null;
		}
	}
}
