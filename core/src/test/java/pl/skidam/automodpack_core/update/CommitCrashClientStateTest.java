package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Pending-update views, planner outcome compatibility, and the durable client state around a commit.
 */
class CommitCrashClientStateTest extends CommitCrashFixtures {
	@Test
	void clientConfigurationDriftRequestsAReplanWithoutOverwritingTheNewSettings() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("config-drift");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/config-drift.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = projectionPlan(target, "mods/config-drift.jar", bytes);
		ClientConfigJsons.ClientConfigFieldsV3 expected = new ClientConfigJsons.ClientConfigFieldsV3();
		TomlConfigs.save(storage.clientConfigFile(), expected, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		UpdateTransaction transaction = UpdateTransaction.create(plan, target, storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(expected, null));
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(expected);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);

		assertInstanceOf(UpdateCommit.ReplanRequired.class, commit(storage, transaction, target));
		assertFalse(TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class).orElseThrow().playMusic);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
	}

	@Test
	void replacesDeferredProjectionRequestInTheFixedMailboxWithTheLatestTarget() throws Exception {
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("mailbox-old");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/mailbox-old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(installed, "mods/mailbox-old.jar", oldBytes), installed));

		byte[] deferredBytes = bytes("mailbox-deferred");
		String deferredHash = store(storage, deferredBytes);
		SelectedModpackTarget deferredTarget = nextTarget(storage, installed, "mods/mailbox-deferred.jar", deferredHash, deferredBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdatePlan deferredPlan = projectionPlan(deferredTarget, "mods/mailbox-deferred.jar", deferredBytes);
		UpdateTransaction deferred = UpdateTestFixtures.createTransaction(storage, deferredPlan, deferredTarget);
		deferred.resultStatus = UpdateTransaction.Status.DEFERRED_LOCKED;
		new UpdateJournal(storage).write(deferred);
		Files.createDirectories(storage.activePath("shaderpacks"));
		Files.writeString(storage.activePath("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt"), "#Mon leftover\n", StandardCharsets.UTF_8);

		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			PendingUpdateView pending = PendingUpdateView.observe(storage);
			assertFalse(pending.published());
			assertEquals(installed.flatTarget().contentToken, pending.installed(installed.flatTarget()).contentToken);
			ClientGenerationDiff.Result view = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(installed, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.JOIN), cache, null, request -> {});
			assertEquals(new UpdatePlan.FileState(oldHash, oldBytes.length, true), view.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/mailbox-old.jar")));
			assertNull(view.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/mailbox-deferred.jar")));
			assertNotNull(view.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt")));
			assertTrue(ClientGenerationDiff.candidatePaths(storage, deferredTarget.flatTarget().list.stream().filter(item -> item.file.equals("mods/mailbox-deferred.jar")).findFirst().orElseThrow(),
					pending).contains(storage.objectFile(deferredHash)));
		}
		assertTrue(FileIntegrity.matches(storage.activePath("mods/mailbox-old.jar"), oldBytes.length, oldHash));
		Files.createDirectories(storage.legacyIncomingDirectory());
		Files.writeString(storage.legacyIncomingDirectory().resolve("stale.txt"), "stale", StandardCharsets.UTF_8);

		byte[] latestBytes = bytes("mailbox-latest");
		String latestHash = store(storage, latestBytes);
		SelectedModpackTarget latestTarget = nextTarget(storage, deferredTarget, "mods/mailbox-latest.jar", latestHash, latestBytes.length, Instant.parse("2026-01-03T00:00:00Z"));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(latestTarget, "mods/mailbox-latest.jar", latestBytes), latestTarget));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/mailbox-latest.jar"), latestBytes.length, latestHash));
		assertFalse(Files.exists(storage.activePath("mods/mailbox-deferred.jar")));
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void usesPendingPlannedSelectionAsTheLogicalConfigurationBase() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("pending-selection");
		String hash = store(storage, bytes);
		ModpackJsons.CompleteModpackContentFields fields = UpdateTestFixtures.fields("mods/pending-selection.jar", "mod", false, hash, bytes.length);
		fields.modpackId = "def5678";
		PackDocument record = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, record);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(record, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = projectionPlan(target, "mods/pending-selection.jar", bytes);
		plan.plannedClientConfig().syncVersions = false;
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		ClientConfigJsons.ClientConfigFieldsV3 current = new ClientConfigJsons.ClientConfigFieldsV3();
		transaction.expectedClientConfig = new ClientConfigJsons.ClientConfigFieldsV3(current);
		current.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), current, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(transaction);

		assertFalse(PendingUpdateView.observe(storage).logicalConfig(current, current).syncVersions);
		assertFalse(PendingUpdateView.observe(storage).logicalConfig(current, current).playMusic);
	}

	@Test
	void oneProjectionObservationAnswersEveryQuestionAboutTheSameJournal() throws Exception {
		ClientStorage storage = storage();
		byte[] liveBytes = bytes("observed-projection");
		String liveHash = store(storage, liveBytes);
		SelectedModpackTarget liveTarget = UpdateTestFixtures.target(storage, "mods/observed.jar", "mod", false, liveHash, liveBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(liveTarget, "mods/observed.jar", liveBytes), liveTarget));

		byte[] stagedBytes = bytes("staged-after-observation");
		String stagedHash = store(storage, stagedBytes);
		SelectedModpackTarget stagedTarget = nextTarget(storage, liveTarget, "mods/staged.jar", stagedHash, stagedBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdateTransaction staged = UpdateTestFixtures.createTransaction(storage, projectionPlan(stagedTarget, "mods/staged.jar", stagedBytes), stagedTarget);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(liveTarget, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.JOIN), cache, null, request -> {});
			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken);
			UpdateJournal journal = new UpdateJournal(storage);
			journal.write(staged);
			journal.advance(staged, UpdateTransaction.Phase.PROJECTED);
			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken);
			assertEquals(new UpdatePlan.FileState(liveHash, liveBytes.length, true), observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/observed.jar")));
			assertNull(observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/staged.jar")));
			assertEquals(stagedTarget.packTarget().contentToken(), PendingUpdateView.observe(storage).installed(liveTarget.flatTarget()).contentToken);
		}
	}

	@Test
	void firstInstallPreservesLocalSameIdModBeforeProjectionApply() throws Exception {
		ClientStorage storage = storage();
		byte[] serverBytes = bytes("server-sodium");
		String serverHash = store(storage, serverBytes);
		Path local = storage.modsDirectory().resolve("local-sodium.jar");
		byte[] localBytes = bytes("local-sodium");
		Files.write(local, localBytes);
		String localHash = HashUtils.getHash(local);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/server-sodium.jar", "mod", false, serverHash, serverBytes.length);
		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(null, target.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.GAME_DIR, "mods/local-sodium.jar"), new UpdatePlan.FileState(localHash, localBytes.length, true)), Set.of(),
				List.of(new UpdatePlan.ModInfo("mods/server-sodium.jar", serverHash, serverBytes.length, "1.0.0", Set.of("sodium"), Set.of())),
				List.of(new UpdatePlan.ModInfo("mods/local-sodium.jar", localHash, localBytes.length, "1.0.0", Set.of("sodium"), Set.of())), List.of(), List.of(), null, clientConfig()));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertFalse(Files.exists(local));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/server-sodium.jar"), serverBytes.length, serverHash));
		assertTrue(FileIntegrity.matches(storage.objectFile(localHash), localBytes.length, localHash));
	}

	@Test
	void firstInstallConsentPreservesLocalBytesBeforeSamePathReplacement() throws Exception {
		ClientStorage storage = storage();
		byte[] serverBytes = bytes("server-replacement");
		String serverHash = store(storage, serverBytes);
		Path local = storage.modsDirectory().resolve("shared.jar");
		byte[] localBytes = bytes("locally-modified");
		Files.write(local, localBytes);
		String localHash = HashUtils.getHash(local);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/shared.jar", "mod", false, serverHash, serverBytes.length);
		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(null, target.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.GAME_DIR, "mods/shared.jar"), new UpdatePlan.FileState(localHash, localBytes.length, true)), Set.of(), List.of(), List.of(), List.of(), List.of(), null,
				clientConfig(), ExistingMods.archive(Set.of("mods/shared.jar"))));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertFalse(Files.exists(local));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/shared.jar"), serverBytes.length, serverHash));
		assertTrue(FileIntegrity.matches(storage.objectFile(localHash), localBytes.length, localHash));
	}

	@Test
	void aPlannerRebuiltPlanAfterADeletePrefixStaysOutcomeCompatible() throws Exception {
		ClientStorage storage = storage();
		byte[] keepBytes = bytes("kept-pack-file");
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = bytes("removed-pack-file");
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = twoFileTarget(storage, "mods/keep.jar", "mods/gone.jar", keepHash, keepBytes.length, goneHash, goneBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(installed, clientConfig(), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/gone.jar", OperationType.INSTALL_OBJECT, goneHash, goneBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash, keepBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/gone.jar", true, goneHash, goneBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, installedPlan, installed));

		SelectedModpackTarget next = nextTarget(storage, installed, "mods/keep.jar", keepHash, keepBytes.length, Instant.now());
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), next.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState, new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(), null));
		assertTrue(first.files().stream().anyMatch(op -> op.operation() == OperationType.DELETE && op.relativePath().equals("mods/gone.jar")));
		ImmutableFiles.deleteIfExists(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), next.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState), Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(), null));
		assertTrue(first.sameOutcome(rebuilt));
	}

	@Test
	void aPlannerRebuiltPlanAfterDeletingAnUnlistedProjectionStaysOutcomeCompatible() throws Exception {
		ClientStorage storage = storage();
		byte[] keepBytes = bytes("kept-pack-file");
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = bytes("unlisted-projection");
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/keep.jar", "mod", false, keepHash, keepBytes.length);
		UpdatePlan installedPlan = projectionPlan(installed, "mods/keep.jar", keepBytes);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, installedPlan, installed));

		Files.write(storage.activePath("mods/gone.jar"), goneBytes);
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), installed.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState, new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(), null));
		assertTrue(first.files().stream().anyMatch(op -> op.operation() == OperationType.DELETE && op.relativePath().equals("mods/gone.jar")));
		Files.delete(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), installed.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState), Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(), null));
		assertNotEquals(first.files(), rebuilt.files());
		assertTrue(first.sameOutcome(rebuilt));
	}

	@Test
	void corruptPendingTransactionIsSetAsideAndDoesNotBlockANewPlan() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("blocked-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/blocked.jar", "mod", false, hash, bytes.length);
		Files.writeString(storage.transactionFile(), "active", StandardCharsets.UTF_8);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(target, "mods/blocked.jar", bytes), target));
		try (var leftovers = Files.list(storage.transactionFile().getParent())) {
			assertTrue(leftovers.anyMatch(path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-")));
		}
	}

	@Test
	void failedPreflightLeavesNoDurableTransaction() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("missing-object");
		String hash = HashUtils.sha1(bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/missing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = projectionPlan(target, "mods/missing.jar", bytes);
		assertThrows(IOException.class, () -> commit(storage, plan, target));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void installsEditableOverlayAsMutableCopyAndCopiesItToTheLiveGamePath() throws Exception {
		ClientStorage storage = storage();
		byte[] baseBytes = bytes("server-base");
		String baseHash = store(storage, baseBytes);
		byte[] editedBytes = bytes("player-edit");
		String editedHash = store(storage, editedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/settings.json", "config", true, baseHash, baseBytes.length);
		List<FileEdit> operations = List.of(
				PlanRows.operation(Root.PROJECTION, "config/settings.json", OperationType.INSTALL_OBJECT, baseHash, baseBytes.length, null),
				PlanRows.operation(Root.OVERLAY, "config/settings.json", OperationType.INSTALL_OBJECT, editedHash, editedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/settings.json", OperationType.INSTALL_OBJECT, editedHash, editedBytes.length, null));
		List<FileEdit> finalState = List.of(
				PlanRows.projected(Root.PROJECTION, "config/settings.json", true, baseHash, baseBytes.length),
				PlanRows.projected(Root.OVERLAY, "config/settings.json", true, editedHash, editedBytes.length),
				PlanRows.projected(Root.GAME_DIR, "config/settings.json", true, editedHash, editedBytes.length));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, UpdateTestFixtures.plan(target, clientConfig(), operations, finalState), target));
		Path overlay = storage.overlayFile(target.manifest().modpackId(), "config/settings.json");
		Path live = storage.gameDirectory().resolve("config/settings.json");
		assertTrue(FileIntegrity.matches(overlay, editedBytes.length, editedHash));
		assertFalse(Files.isSameFile(storage.objectFile(editedHash), live));
		assertArrayEquals(editedBytes, Files.readAllBytes(live));
		assertTrue(FileIntegrity.matches(storage.activePath("config/settings.json"), baseBytes.length, baseHash));
	}

	@Test
	void preservesOwnedBytesWhileRestoringThePrePackBaseline() throws Exception {
		ClientStorage storage = storage();
		byte[] serverBytes = bytes("pack-a-value");
		byte[] baselineBytes = bytes("player-value");
		byte[] targetBytes = bytes("pack-b-value");
		String serverHash = store(storage, serverBytes);
		String baselineHash = store(storage, baselineBytes);
		String targetHash = store(storage, targetBytes);
		String restoredPath = "config/pack-a.json";
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, restoredPath, "config", false, serverHash, serverBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, gamePlan(installed, restoredPath, serverBytes, null), installed));
		ImmutableFiles.deleteIfExists(storage.objectFile(serverHash));

		Map<String, InstanceTree.TrackedFile> baseline = Map.of(restoredPath, new InstanceTree.TrackedFile(Root.GAME_DIR, "", restoredPath, baselineHash, baselineBytes.length));
		ModpackJsons.CompleteModpackContentFields targetFields = UpdateTestFixtures.fields("config/pack-b.json", "config", false, targetHash, targetBytes.length);
		targetFields.modpackId = "def5678";
		PackDocument switchedDocument = TestPacks.document(GroupManifestValidator.validate(targetFields));
		TestPacks.stageGeneration(storage, switchedDocument);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(switchedDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, restoredPath), new UpdatePlan.FileState(serverHash, serverBytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, restoredPath), new UpdatePlan.FileState(serverHash, serverBytes.length, true));
		UpdatePlanner.SelectionContext selection = new UpdatePlanner.SelectionContext(installed.manifest().modpackId(), installed.flatTarget(), Map.of(), baseline, Set.of(baselineHash), Set.of());
		UpdatePlan switchPlan = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), target.flatTarget(), files, Set.of(), List.of(), List.of(),
				List.of(), List.of(), selection, clientConfig()));

		FileEdit preserved = PlanRows.preservations(switchPlan).get(0);
		assertEquals(restoredPath, preserved.relativePath());
		assertEquals(serverHash, preserved.expectedExistingHash());
		assertEquals(UpdatePlan.PreservationProof.ACTIVE_LEDGER, preserved.preservation());
		assertTrue(switchPlan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals(restoredPath)
				&& file.after() != null && baselineHash.equals(file.expectedHash())));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, switchPlan, target));
		assertArrayEquals(baselineBytes, Files.readAllBytes(storage.gameDirectory().resolve(restoredPath)));
		assertTrue(FileIntegrity.matches(storage.objectFile(serverHash), serverBytes.length, serverHash));
	}

	@Test
	void removalSwapsToAnEmptyProjectionAndKeepsTheMirrorHistory() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("removable-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/remove.jar", "mod", false, hash, bytes.length);
		UpdatePlan install = projectionPlan(target, "mods/remove.jar", bytes);
		UpdateCommit commits = commits(storage);
		commit(storage, install, target);
		Path live = storage.gameDirectory().resolve("mods/remove.jar");
		Files.write(live, bytes);
		Path generatedLive = storage.gameDirectory().resolve(ModpackPathPolicy.generatedBundlePath());
		byte[] generatedBytes = bytes("generated-removable-object");
		Files.createDirectories(generatedLive.getParent());
		Files.write(generatedLive, generatedBytes);
		String generatedHash = HashUtils.getHash(generatedLive);
		SelectionIntent expected = target.selection().intent();
		new GeneratedCopyState(target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(expected), generatedHash, generatedBytes.length).write(storage);

		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, "mods/remove.jar"), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, "mods/remove.jar"), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()), new UpdatePlan.FileState(generatedHash, generatedBytes.length, true));
		UpdatePlan removal = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(target.flatTarget(), Map.of(), files, Set.of(), clientConfig()));
		assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, "mods/remove.jar", hash, bytes.length, UpdatePlan.PreservationProof.ACTIVE_LEDGER)), PlanRows.preservations(removal));
		UpdateTransaction transaction = UpdateTransaction.createRemoval(removal, ClientPlatform.LINUX, expected,
				storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(clientConfig(), target.flatTarget().ownershipLedger));
		storage.selections().remove(target.manifest().modpackId());
		ImmutableFiles.deleteIfExists(storage.objectFile(hash));

		assertInstanceOf(UpdateCommit.Applied.class, commits.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null)));
		assertFalse(Files.exists(live));
		assertFalse(Files.exists(generatedLive));
		assertTrue(GeneratedCopyState.loadAll(storage).stream().noneMatch(state -> state.modpackId().equals(target.manifest().modpackId()) && state.contentToken().equals(target.packTarget().contentToken())));
		assertTrue(FileIntegrity.matches(storage.objectFile(hash), bytes.length, hash));
		assertFalse(Files.exists(storage.activeDirectory()));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())));
		assertTrue(storage.selections().get(target.manifest().modpackId()).isEmpty());
	}

	@Test
	void deactivationRestoresTheClientAndKeepsPackState() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("deactivated-object");
		String hash = store(storage, bytes);
		String managedPath = "config/empty/deactivate.txt";
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, managedPath, "config", false, hash, bytes.length);
		UpdateCommit commits = commits(storage);
		commit(storage, projectionPlan(target, managedPath, bytes), target);
		Path live = storage.gameDirectory().resolve(managedPath);
		Files.createDirectories(live.getParent());
		Files.write(live, bytes);
		Path userFile = Files.writeString(storage.gameDirectory().resolve("config/user.txt"), "user-owned", StandardCharsets.UTF_8);
		Path overlay = storage.overlayFile(target.manifest().modpackId(), "config/options.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "player-edit", StandardCharsets.UTF_8);
		SelectionIntent expected = target.selection().intent();
		new GeneratedCopyState(target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(expected), HashUtils.sha1("generated-bundle"), 1).write(storage);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, managedPath), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, managedPath), new UpdatePlan.FileState(hash, bytes.length, true));
		UpdatePlan deactivation = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(target.flatTarget(), Map.of(), files, Set.of(), clientConfig()));

		assertInstanceOf(UpdateCommit.Applied.class, commits.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(UpdateTransaction.createDeactivation(deactivation, ClientPlatform.LINUX,
				expected, storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(clientConfig(), target.flatTarget().ownershipLedger))), null)));
		assertFalse(Files.exists(live));
		assertFalse(Files.exists(live.getParent()));
		assertTrue(Files.isDirectory(userFile.getParent()));
		assertEquals("user-owned", Files.readString(userFile, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())));
		assertEquals(expected, storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertTrue(GeneratedCopyState.loadAll(storage).stream().anyMatch(state -> state.modpackId().equals(target.manifest().modpackId())
				&& state.contentToken().equals(target.packTarget().contentToken()) && state.selectionDigest().equals(UpdateTransaction.digest(expected))));
		assertEquals("player-edit", Files.readString(overlay, StandardCharsets.UTF_8));
	}

	@Test
	void treatsAccessDeniedAsARecoverableStorageLockOnlyWhereItMeansOne() {
		assertTrue(StorageConditions.isLockFailure(new AccessDeniedException("active", "backup", null), true));
		assertFalse(StorageConditions.isLockFailure(new AccessDeniedException("active", "backup", null), false));
		FileSystemException german = new FileSystemException("active", null, "Der Prozess kann nicht auf die Datei zugreifen, da sie von einem anderen Prozess verwendet wird");
		assertTrue(StorageConditions.isLockFailure(german, true));
		assertTrue(StorageConditions.isLockFailure(german, false));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException("active", null, "プロセスはファイルにアクセスできません"), false));
		assertFalse(StorageConditions.isLockFailure(new DirectoryNotEmptyException("dir"), true));
		assertFalse(StorageConditions.isLockFailure(new NoSuchFileException("missing"), true));
		assertFalse(StorageConditions.isLockFailure(new FileAlreadyExistsException("exists"), true));
		assertFalse(StorageConditions.isLockFailure(new NotDirectoryException("file"), true));
		assertFalse(StorageConditions.isLockFailure(new AtomicMoveNotSupportedException("from", "to", null), true));
		assertFalse(StorageConditions.isLockFailure(new FileSystemLoopException("loop"), true));
		assertFalse(StorageConditions.isLockFailure(new NotLinkException("link"), true));
	}

	@Test
	void measuringTheStoreTouchesNoDurableState() throws Exception {
		ClientStorage storage = storage();
		String contentToken = HashUtils.sha1("generation");
		String selectionDigest = HashUtils.sha1("selection");
		Path legacy = storage.legacyGeneratedCopiesFile("abc1234", contentToken, selectionDigest);
		Files.createDirectories(legacy.getParent());
		Files.writeString(legacy, legacyDocument(contentToken, selectionDigest, HashUtils.sha1("nested")), StandardCharsets.UTF_8);
		ClientObjectStore.measure(storage);
		assertTrue(Files.exists(legacy));
		assertTrue(GeneratedCopyState.loadAll(storage).isEmpty());
	}

	@Test
	void twoPacksWrittenInSequenceBothSurviveTheIndex() throws Exception {
		ClientStorage storage = storage();
		String first = HashUtils.sha1("first-generation");
		String second = HashUtils.sha1("second-generation");
		String nested = HashUtils.sha1("nested");
		new GeneratedCopyState("abc1234", first, HashUtils.sha1("selection"), nested, 1).write(storage);
		new GeneratedCopyState("def5678", second, HashUtils.sha1("selection"), nested, 2).write(storage);
		assertEquals(2, GeneratedCopyState.loadAll(storage).size());
		GeneratedCopyState secondState = GeneratedCopyState.read(storage, "def5678", second, HashUtils.sha1("selection"));
		assertEquals(nested, secondState.bundleSha1());
		assertEquals(2, secondState.bundleSize());
	}

	private static String legacyDocument(String contentToken, String selectionDigest, String nestedHash) {
		return "{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\"" + contentToken + "\",\"selectionDigest\":\"" + selectionDigest + "\",\"entries\":[{\"logicalPath\":\"mods/nested.jar\",\"sha1\":\""
				+ nestedHash + "\",\"size\":1}]}";
	}
}
