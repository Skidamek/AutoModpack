package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Path confinement, overlay tombstones, and the recorded ownership ledger.
 */
class CommitCrashConfinementTest extends CommitCrashFixtures {
	// ---- confinement, overlay tombstones, recorded ledger ----

	@Test
	void aDirectorySwappedAfterARemovalIsRefusedByTheNextOperation() throws Exception {
		ClientStorage storage = storage();
		byte[] shipped = bytes("shipped");
		String shippedHash = store(storage, shipped);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/new.jar", "mods", false, shippedHash, shipped.length);
		byte[] first = bytes("first");
		byte[] second = bytes("second");
		Path config = Files.createDirectories(storage.gameDirectory().resolve("config"));
		Files.write(config.resolve("a.toml"), first);
		Files.write(config.resolve("b.toml"), second);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, shippedHash,
								shipped.length, null),
						PlanRows.operation(
								Root.GAME_DIR, "config/a.toml", OperationType.DELETE, null, -1, HashUtils.sha1(first)),
						PlanRows.operation(
								Root.GAME_DIR, "config/b.toml", OperationType.DELETE, null, -1, HashUtils.sha1(second)))
						.stream()
						.sorted(FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, shippedHash, shipped.length),
						PlanRows.projected(Root.GAME_DIR, "config/a.toml", false, null, -1),
						PlanRows.projected(Root.GAME_DIR, "config/b.toml", false, null, -1)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		UpdateCommit.Probe swapAfterFirstRemoval = new UpdateCommit.Probe() {
			@Override
			public void afterRemoval(Path removed) throws IOException {
				if (!removed.getFileName().toString().equals("a.toml")) return;
				Files.move(config, temporaryDirectory.resolve("moved-config"));
				Files.createSymbolicLink(config, outside);
			}
		};
		IOException refused = assertThrows(
				IOException.class, () -> new UpdateCommit(storage, swapAfterFirstRemoval)
						.run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null)));
		assertTrue(refused.getMessage().contains("contains a symbolic link: " + config), refused.getMessage());
		assertTrue(Files.isSymbolicLink(config));
		assertFalse(Files.exists(outside.resolve("b.toml")));
	}

	@Test
	void aGameDirDeleteThroughARelocatedModsDirectoryCompletes() throws Exception {
		ClientStorage storage = storage();
		Path mods = storage.modsDirectory();
		Path relocatedMods = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		Files.delete(mods);
		try {
			Files.createSymbolicLink(mods, relocatedMods);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		byte[] kept = bytes("kept");
		String keptHash = store(storage, kept);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/kept.jar", "mods", false, keptHash, kept.length);
		byte[] dropped = bytes("dropped");
		Path droppedFile = Files.write(relocatedMods.resolve("dropped.jar"), dropped);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, List
						.of(
								PlanRows.operation(
										Root.PROJECTION, "mods/kept.jar", OperationType.INSTALL_OBJECT, keptHash,
										kept.length, null),
								PlanRows.operation(
										Root.GAME_DIR, "mods/dropped.jar", OperationType.DELETE, null, -1,
										HashUtils.sha1(dropped)))
						.stream()
						.sorted(FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/kept.jar", true, keptHash, kept.length),
						PlanRows.projected(Root.GAME_DIR, "mods/dropped.jar", false, null, -1)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));

		assertFalse(Files.exists(droppedFile));
		assertTrue(Files.isSymbolicLink(mods), "the commit must keep the player's mods redirect");
		assertTrue(Files.isDirectory(relocatedMods), "the commit must keep the redirect target");
		assertTrue(FileIntegrity.matches(storage.activePath("mods/kept.jar"), kept.length, keptHash));
	}

	@Test
	void aFreshPlanCannotDeleteWhatItNeverObserved() throws Exception {
		ClientStorage storage = storage();
		String kept = store(storage, bytes("kept\n"));
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/kept.txt", "config", false, kept, bytes("kept\n").length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				sorted(
						PlanRows.operation(
								Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept,
								bytes("kept\n").length, null),
						PlanRows.operation(
								Root.GAME_DIR, "config/example-client.toml", OperationType.DELETE, null, -1, null)),
				finalState(kept, PlanRows.projected(Root.GAME_DIR, "config/example-client.toml", false, null, -1)));
		IOException refused = assertThrows(IOException.class, () -> commit(storage, plan, target));
		assertTrue(refused.getMessage().contains("no baseline"), refused.getMessage());
		assertFalse(Files.exists(storage.activeDirectory()));
	}

	@Test
	void theCommitKeepsRowsOfPathsTheTargetStoppedShipping() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/kept.txt", "config", true, kept, keptBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				sorted(
						PlanRows.operation(
								Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept,
								keptBytes.length, null)),
				finalState(kept, PlanRows.projected(Root.GAME_DIR, "config/kept.txt", false, null, -1)));
		OverlayRows.removeLegacy(storage, PACK, "config/stale.toml");
		OverlayRows.removeLegacy(storage, PACK, "config/kept.txt");
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		// Rows are the player's and no commit writes them: a version the pack dropped may come back.
		assertEquals(Set.of("config/kept.txt", "config/stale.toml"), OverlayRows.removals(storage, PACK));
		assertFalse(Files.exists(storage.gamePath("config/kept.txt")));
	}

	@Test
	void aPublishedReplayLeavesOverlayRowsAlone() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/kept.txt", "config", false, kept, keptBytes.length);
		OverlayRows.removeLegacy(storage, PACK, "config/example-client.toml");
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				sorted(
						PlanRows.operation(
								Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept,
								keptBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/kept.txt", true, kept, keptBytes.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		new UpdateJournal(storage).write(transaction);
		new UpdateJournal(storage).advance(transaction, UpdateTransaction.Phase.LIVE_APPLIED);
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a published replay must not rebuild: " + cause.message());
		})));
		assertEquals(Set.of("config/example-client.toml"), OverlayRows.removals(storage, PACK));
	}

	@Test
	void aJournalSentBackForAReplanBeforeItsFirstWriteSeesALaterOverlayEdit() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/kept.txt", "config", true, kept, keptBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				sorted(
						PlanRows.operation(
								Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept,
								keptBytes.length, null)),
				finalState(kept));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		transaction.resultStatus = UpdateTransaction.Status.REPLAN_REQUIRED;
		new UpdateJournal(storage).write(transaction);
		byte[] edit = bytes("player edit\n");
		String editHash = store(storage, edit);
		OverlayRows.putLegacy(storage, PACK, "config/kept.txt", editHash, edit.length);
		assertInstanceOf(UpdateCommit.ReplanRequired.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertEquals(editHash, OverlayRows.edits(storage, PACK).get("config/kept.txt").sha1());
	}

	@Test
	void aPublicationStartedPendingGenerationProvesTheReplacementPlansLedgerCleanup() throws Exception {
		ClientStorage storage = storage();
		StagedReplacement replacement = stagedReplacement(storage);
		String supersedes = UpdateTestFixtures.pendingId(storage);
		assertInstanceOf(
				UpdateCommit.Applied.class, commit(storage, replacement.plan(), replacement.target(), supersedes));
		assertLedgerCleanupApplied(storage, replacement);
	}

	@Test
	void recoveryOfALedgerCleanupPreservationUsesTheRecordedInstalledLedger() throws Exception {
		ClientStorage storage = storage();
		StagedReplacement replacement = stagedReplacement(storage);
		new UpdateJournal(storage).write(replacement.transaction());
		assertNull(storage.readActiveState());
		UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.Applied.class, execution);
		assertLedgerCleanupApplied(storage, replacement);
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aCommitAppliesAfterThePlannedProjectionLeavesTheJournal() throws Exception {
		ClientStorage storage = storage();
		StagedReplacement replacement = stagedReplacement(storage);
		Files.delete(storage.transactionFile());
		assertNull(new UpdateJournal(storage).read());
		UpdateCommit.Outcome execution = commits(storage).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(replacement.transaction(), replacement.target()), null));
		assertInstanceOf(UpdateCommit.Applied.class, execution);
		assertLedgerCleanupApplied(storage, replacement);
		assertEquals(replacement.target().packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	private static final byte[] KEPT_BYTES = "kept\n".getBytes(StandardCharsets.UTF_8);

	private record StagedReplacement(
			UpdatePlan plan,
			UpdateTransaction transaction,
			SelectedModpackTarget target,
			String preservedPath,
			String preservedHash,
			long preservedSize) {}

	private static StagedReplacement stagedReplacement(ClientStorage storage) throws Exception {
		byte[] stagedBytes = bytes("staged-generation");
		String stagedHash = store(storage, stagedBytes);
		String preservedPath = "config/old.json";
		SelectedModpackTarget stagedTarget = UpdateTestFixtures
				.target(storage, preservedPath, "config", false, stagedHash, stagedBytes.length);
		UpdateTransaction staged = UpdateTestFixtures.createTransaction(
				storage,
				UpdateTestFixtures.plan(
						stagedTarget,
						List.of(
								PlanRows.operation(
										Root.PROJECTION, preservedPath, OperationType.INSTALL_OBJECT, stagedHash,
										stagedBytes.length, null),
								PlanRows.operation(
										Root.GAME_DIR, preservedPath, OperationType.INSTALL_OBJECT, stagedHash,
										stagedBytes.length, null)),
						List.of(
								PlanRows.projected(
										Root.PROJECTION, preservedPath, true, stagedHash, stagedBytes.length),
								PlanRows.projected(
										Root.GAME_DIR, preservedPath, true, stagedHash, stagedBytes.length))),
				stagedTarget);
		UpdateJournal journal = new UpdateJournal(storage);
		journal.write(staged);
		journal.advance(staged, UpdateTransaction.Phase.LIVE_APPLIED);
		Files.createDirectories(storage.gameDirectory().resolve("config"));
		Files.write(storage.gameDirectory().resolve(preservedPath), stagedBytes);

		byte[] targetBytes = bytes("target-generation");
		String targetHash = store(storage, targetBytes);
		ModpackJsons.CompleteModpackContentFields targetFields = UpdateTestFixtures
				.fields("config/new.json", "config", false, targetHash, targetBytes.length);
		targetFields.modpackId = "def5678";
		PackDocument targetDocument = TestPacks.document(GroupManifestValidator.validate(targetFields));
		TestPacks.stageGeneration(storage, targetDocument);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(targetDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		ModpackJsons.ModpackContentFields installed = UpdateTestFixtures.installed(storage);
		UpdatePlan replacement = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								installed, target.flatTarget(),
								Map.of(
										new UpdatePlan.FileKey(Root.GAME_DIR, preservedPath),
										new UpdatePlan.FileState(stagedHash, stagedBytes.length, true)))
						.selection(new UpdatePlanner.SelectionContext(installed.modpackId, installed))
						.planInputs(planInputs())
						.build());
		assertEquals(
				List.of(
						PlanRows.preservation(
								Root.GAME_DIR, preservedPath, stagedHash, stagedBytes.length,
								UpdatePlan.PreservationProof.ACTIVE_LEDGER)),
				PlanRows.preservations(replacement));
		return new StagedReplacement(
				replacement,
				UpdateTestFixtures.createTransaction(storage, replacement, target, installed.ownershipLedger), target,
				preservedPath, stagedHash, stagedBytes.length);
	}

	private static void assertLedgerCleanupApplied(ClientStorage storage, StagedReplacement replacement)
			throws Exception {
		assertFalse(Files.exists(storage.gameDirectory().resolve(replacement.preservedPath())));
		assertTrue(
				FileIntegrity.matches(
						storage.objectFile(replacement.preservedHash()), replacement.preservedSize(),
						replacement.preservedHash()));
	}

	private static List<FileEdit> sorted(FileEdit... operations) {
		return Arrays.stream(operations).sorted(FileEdit.ORDER).toList();
	}

	private static List<FileEdit> finalState(String kept, FileEdit... others) {
		List<FileEdit> rows = new ArrayList<>(
				List.of(PlanRows.projected(Root.PROJECTION, "config/kept.txt", true, kept, KEPT_BYTES.length)));
		rows.addAll(List.of(others));
		rows.sort(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return rows;
	}
}
