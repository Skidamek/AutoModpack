package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Pending-update views, planner outcome compatibility, and the durable client state around a commit.
 */
class CommitCrashClientStateTest extends CommitCrashFixtures {
	/**
	 * Every client setting, flipped the way a settings screen saves it between planning and commit: a setting the plan
	 * reads asks for a replan, any other is a preference that neither blocks the commit nor gets reverted by it.
	 */
	@ParameterizedTest
	@MethodSource("clientSettings")
	void aSettingSavedAfterPlanningBlocksTheCommitOnlyWhenThePlanReadsIt(String setting) throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("config-drift");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/config-drift.jar", "mod", false, hash, bytes.length);
		UpdateTransaction transaction = UpdateTestFixtures
				.createTransaction(storage, projectionPlan(target, "mods/config-drift.jar", bytes), target);
		Field field = ClientConfigJsons.ClientConfigFieldsV3.class.getField(setting);
		ClientConfigJsons.ClientConfigFieldsV3 saved = storage.clientConfig().commit(current -> {
			ClientConfigJsons.ClientConfigFieldsV3 changed = new ClientConfigJsons.ClientConfigFieldsV3(current);
			flip(field, changed);
			return changed;
		});

		UpdateCommit.Outcome outcome = commit(storage, transaction, target);

		boolean planInput = !PlanInputs.of(saved).equals(transaction.planInputs);
		assertEquals(Set.of("pinnedModIds", "syncVersions").contains(setting), planInput, setting);
		if (planInput) {
			assertInstanceOf(UpdateCommit.ReplanRequired.class, outcome, setting);
			assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		} else {
			assertInstanceOf(UpdateCommit.Applied.class, outcome, setting);
			assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
		}
		assertSameClientConfig(saved, storage.clientConfig().current(), setting);
		assertSameClientConfig(
				saved, TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class)
						.orElseThrow(),
				setting);
	}

	private static void assertSameClientConfig(
			ClientConfigJsons.ClientConfigFieldsV3 expected,
			ClientConfigJsons.ClientConfigFieldsV3 actual,
			String setting) {
		for (Field field : ClientConfigJsons.ClientConfigFieldsV3.class.getFields()) {
			if (Modifier.isStatic(field.getModifiers())) continue;
			try {
				assertEquals(field.get(expected), field.get(actual), setting + "." + field.getName());
			} catch (IllegalAccessException e) {
				throw new AssertionError(e);
			}
		}
	}

	static Stream<String> clientSettings() {
		return Arrays.stream(ClientConfigJsons.ClientConfigFieldsV3.class.getFields())
				.filter(field -> !Modifier.isStatic(field.getModifiers()))
				.map(Field::getName);
	}

	private static void flip(Field field, ClientConfigJsons.ClientConfigFieldsV3 config) {
		Class<?> type = field.getType();
		try {
			if (type == boolean.class) {
				field.setBoolean(config, !field.getBoolean(config));
			} else if (type == int.class) {
				field.setInt(config, field.getInt(config) + 1);
			} else if (type == List.class) {
				field.set(config, new ArrayList<>(List.of("sodium")));
			} else {
				fail("No flip for client setting " + field.getName() + " of type " + type);
			}
		} catch (IllegalAccessException e) {
			throw new AssertionError(e);
		}
	}

	@Test
	void replacesDeferredProjectionRequestInTheFixedMailboxWithTheLatestTarget() throws Exception {
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("mailbox-old");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, "mods/mailbox-old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(installed, "mods/mailbox-old.jar", oldBytes), installed));

		byte[] deferredBytes = bytes("mailbox-deferred");
		String deferredHash = store(storage, deferredBytes);
		SelectedModpackTarget deferredTarget = nextTarget(
				storage, installed, "mods/mailbox-deferred.jar", deferredHash, deferredBytes.length,
				Instant.parse("2026-01-02T00:00:00Z"));
		UpdatePlan deferredPlan = projectionPlan(deferredTarget, "mods/mailbox-deferred.jar", deferredBytes);
		UpdateTransaction deferred = UpdateTestFixtures.createTransaction(storage, deferredPlan, deferredTarget);
		deferred.resultStatus = UpdateTransaction.Status.DEFERRED_LOCKED;
		new UpdateJournal(storage).write(deferred);
		Files.createDirectories(storage.activePath("shaderpacks"));
		Files.writeString(
				storage.activePath("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt"), "#Mon leftover\n",
				StandardCharsets.UTF_8);

		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			PendingUpdateView pending = PendingUpdateView.observe(storage);
			assertFalse(pending.published());
			assertEquals(installed.flatTarget().contentToken, pending.installed(installed.flatTarget()).contentToken);
			ClientGenerationDiff.Result view = ClientGenerationVerdict
					.read(storage, installed, new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(
					new UpdatePlan.FileState(oldHash, oldBytes.length, true),
					view.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/mailbox-old.jar")));
			assertNull(view.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/mailbox-deferred.jar")));
			assertNotNull(
					view.files()
							.get(
									new UpdatePlan.FileKey(
											Root.PROJECTION, "shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt")));
			assertTrue(
					ClientGenerationInventory
							.candidatePaths(
									storage,
									deferredTarget.flatTarget().list.stream()
											.filter(item -> item.file.equals("mods/mailbox-deferred.jar"))
											.findFirst()
											.orElseThrow(),
									pending)
							.contains(storage.objectFile(deferredHash)));
		}
		assertTrue(FileIntegrity.matches(storage.activePath("mods/mailbox-old.jar"), oldBytes.length, oldHash));
		Files.createDirectories(storage.legacyIncomingDirectory());
		Files.writeString(storage.legacyIncomingDirectory().resolve("stale.txt"), "stale", StandardCharsets.UTF_8);

		byte[] latestBytes = bytes("mailbox-latest");
		String latestHash = store(storage, latestBytes);
		SelectedModpackTarget latestTarget = nextTarget(
				storage, deferredTarget, "mods/mailbox-latest.jar", latestHash, latestBytes.length,
				Instant.parse("2026-01-03T00:00:00Z"));
		String supersedes = UpdateTestFixtures.pendingId(storage);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(
						storage, projectionPlan(latestTarget, "mods/mailbox-latest.jar", latestBytes), latestTarget,
						supersedes));
		assertTrue(
				FileIntegrity.matches(storage.activePath("mods/mailbox-latest.jar"), latestBytes.length, latestHash));
		assertFalse(Files.exists(storage.activePath("mods/mailbox-deferred.jar")));
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void oneProjectionObservationAnswersEveryQuestionAboutTheSameJournal() throws Exception {
		ClientStorage storage = storage();
		byte[] liveBytes = bytes("observed-projection");
		String liveHash = store(storage, liveBytes);
		SelectedModpackTarget liveTarget = UpdateTestFixtures
				.target(storage, "mods/observed.jar", "mod", false, liveHash, liveBytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(liveTarget, "mods/observed.jar", liveBytes), liveTarget));

		byte[] stagedBytes = bytes("staged-after-observation");
		String stagedHash = store(storage, stagedBytes);
		SelectedModpackTarget stagedTarget = nextTarget(
				storage, liveTarget, "mods/staged.jar", stagedHash, stagedBytes.length,
				Instant.parse("2026-01-02T00:00:00Z"));
		UpdateTransaction staged = UpdateTestFixtures
				.createTransaction(storage, projectionPlan(stagedTarget, "mods/staged.jar", stagedBytes), stagedTarget);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(storage, liveTarget, new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken);
			UpdateJournal journal = new UpdateJournal(storage);
			journal.write(staged);
			journal.advance(staged, UpdateTransaction.Phase.LIVE_APPLIED);
			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken);
			assertEquals(
					new UpdatePlan.FileState(liveHash, liveBytes.length, true),
					observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/observed.jar")));
			assertNull(observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/staged.jar")));
			assertEquals(
					stagedTarget.packTarget().contentToken(),
					PendingUpdateView.observe(storage).installed(liveTarget.flatTarget()).contentToken);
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
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/server-sodium.jar", "mod", false, serverHash, serverBytes.length);
		UpdatePlan plan = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								null, target.flatTarget(),
								Map.of(
										new UpdatePlan.FileKey(Root.GAME_DIR, "mods/local-sodium.jar"),
										new UpdatePlan.FileState(localHash, localBytes.length, true)))
						.targetMods(
								List.of(
										new UpdatePlan.ModInfo(
												"mods/server-sodium.jar", serverHash, serverBytes.length, "1.0.0",
												Set.of("sodium"), Set.of())))
						.standardMods(
								List.of(
										new UpdatePlan.ModInfo(
												"mods/local-sodium.jar", localHash, localBytes.length, "1.0.0",
												Set.of("sodium"), Set.of())))
						.planInputs(planInputs())
						.build());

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
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/shared.jar", "mod", false, serverHash, serverBytes.length);
		UpdatePlan plan = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								null, target.flatTarget(),
								Map.of(
										new UpdatePlan.FileKey(Root.GAME_DIR, "mods/shared.jar"),
										new UpdatePlan.FileState(localHash, localBytes.length, true)))
						.planInputs(planInputs())
						.existingMods(ExistingMods.archive(Set.of("mods/shared.jar")))
						.build());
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
		SelectedModpackTarget installed = twoFileTarget(
				storage, "mods/keep.jar", "mods/gone.jar", keepHash, keepBytes.length, goneHash, goneBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(
				installed,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "mods/gone.jar", OperationType.INSTALL_OBJECT, goneHash,
								goneBytes.length, null),
						PlanRows.operation(
								Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash,
								keepBytes.length, null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/gone.jar", true, goneHash, goneBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, installedPlan, installed));

		SelectedModpackTarget next = nextTarget(
				storage, installed, "mods/keep.jar", keepHash, keepBytes.length, Instant.now());
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								installed.flatTarget(), next.flatTarget(),
								Map.of(
										new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState,
										new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState))
						.planInputs(planInputs())
						.build());
		assertTrue(
				first.files()
						.stream()
						.anyMatch(
								op -> op.operation() == OperationType.DELETE
										&& op.relativePath().equals("mods/gone.jar")));
		ImmutableFiles.deleteIfExists(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								installed.flatTarget(), next.flatTarget(),
								Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState))
						.planInputs(planInputs())
						.build());
		assertTrue(first.sameOutcome(rebuilt));
	}

	@Test
	void aPlannerRebuiltPlanAfterDeletingAnUnlistedProjectionStaysOutcomeCompatible() throws Exception {
		ClientStorage storage = storage();
		byte[] keepBytes = bytes("kept-pack-file");
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = bytes("unlisted-projection");
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, "mods/keep.jar", "mod", false, keepHash, keepBytes.length);
		UpdatePlan installedPlan = projectionPlan(installed, "mods/keep.jar", keepBytes);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, installedPlan, installed));

		Files.write(storage.activePath("mods/gone.jar"), goneBytes);
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								installed.flatTarget(), installed.flatTarget(),
								Map.of(
										new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState,
										new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState))
						.planInputs(planInputs())
						.build());
		assertTrue(
				first.files()
						.stream()
						.anyMatch(
								op -> op.operation() == OperationType.DELETE
										&& op.relativePath().equals("mods/gone.jar")));
		Files.delete(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(
				UpdatePlanner.Input
						.builder(
								installed.flatTarget(), installed.flatTarget(),
								Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState))
						.planInputs(planInputs())
						.build());
		assertNotEquals(first.files(), rebuilt.files());
		assertTrue(first.sameOutcome(rebuilt));
	}

	@Test
	void corruptPendingTransactionIsSetAsideAndDoesNotBlockANewPlan() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("blocked-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/blocked.jar", "mod", false, hash, bytes.length);
		Files.writeString(storage.transactionFile(), "active", StandardCharsets.UTF_8);
		assertInstanceOf(
				UpdateCommit.Applied.class, commit(storage, projectionPlan(target, "mods/blocked.jar", bytes), target));
		try (var leftovers = Files.list(storage.transactionFile().getParent())) {
			assertTrue(
					leftovers.anyMatch(
							path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-")));
		}
	}

	@Test
	void failedPreflightLeavesNoDurableTransaction() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("missing-object");
		String hash = HashUtils.sha1(bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/missing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = projectionPlan(target, "mods/missing.jar", bytes);
		assertThrows(IOException.class, () -> commit(storage, plan, target));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void installsAKeptEditAsAMutableLiveCopyAndLeavesItsRowAlone() throws Exception {
		ClientStorage storage = storage();
		byte[] baseBytes = bytes("server-base");
		String baseHash = store(storage, baseBytes);
		byte[] editedBytes = bytes("player-edit");
		String editedHash = store(storage, editedBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "config/settings.json", "config", true, baseHash, baseBytes.length);
		List<FileEdit> operations = List.of(
				PlanRows.operation(
						Root.PROJECTION, "config/settings.json", OperationType.INSTALL_OBJECT, baseHash,
						baseBytes.length, null),
				PlanRows.operation(
						Root.GAME_DIR, "config/settings.json", OperationType.INSTALL_OBJECT, editedHash,
						editedBytes.length, null));
		List<FileEdit> finalState = List.of(
				PlanRows.projected(Root.PROJECTION, "config/settings.json", true, baseHash, baseBytes.length),
				PlanRows.projected(Root.GAME_DIR, "config/settings.json", true, editedHash, editedBytes.length));
		OverlayRows.put(
				storage, target.manifest().modpackId(), "config/settings.json", baseHash, baseBytes.length, editedHash,
				editedBytes.length);

		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, UpdateTestFixtures.plan(target, operations, finalState), target));
		Path live = storage.gameDirectory().resolve("config/settings.json");
		assertEquals(
				editedHash,
				OverlayRows.edits(storage, target.manifest().modpackId()).get("config/settings.json").sha1());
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
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, restoredPath, "config", false, serverHash, serverBytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, gamePlan(installed, restoredPath, serverBytes, null), installed));
		ImmutableFiles.deleteIfExists(storage.objectFile(serverHash));

		Map<String, InstanceTree.TrackedFile> baseline = Map.of(
				restoredPath,
				new InstanceTree.TrackedFile(Root.GAME_DIR, "", restoredPath, baselineHash, baselineBytes.length));
		ModpackJsons.CompleteModpackContentFields targetFields = UpdateTestFixtures
				.fields("config/pack-b.json", "config", false, targetHash, targetBytes.length);
		targetFields.modpackId = "def5678";
		PackDocument switchedDocument = TestPacks.document(GroupManifestValidator.validate(targetFields));
		TestPacks.stageGeneration(storage, switchedDocument);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(switchedDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, restoredPath),
				new UpdatePlan.FileState(serverHash, serverBytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, restoredPath),
				new UpdatePlan.FileState(serverHash, serverBytes.length, true));
		UpdatePlanner.SelectionContext selection = new UpdatePlanner.SelectionContext(
				installed.manifest().modpackId(), installed.flatTarget(), ClientOverlaySnapshot.EMPTY, baseline,
				Set.of(baselineHash), Set.of());
		UpdatePlan switchPlan = UpdatePlanner.plan(
				UpdatePlanner.Input.builder(installed.flatTarget(), target.flatTarget(), files)
						.selection(selection)
						.planInputs(planInputs())
						.build());

		FileEdit preserved = PlanRows.preservations(switchPlan).get(0);
		assertEquals(restoredPath, preserved.relativePath());
		assertEquals(serverHash, preserved.expectedExistingHash());
		assertEquals(UpdatePlan.PreservationProof.ACTIVE_LEDGER, preserved.preservation());
		assertTrue(
				switchPlan.files()
						.stream()
						.anyMatch(
								file -> file.root() == Root.GAME_DIR && file.relativePath().equals(restoredPath)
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
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/remove.jar", "mod", false, hash, bytes.length);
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

		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, "mods/remove.jar"),
				new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, "mods/remove.jar"),
				new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()),
				new UpdatePlan.FileState(generatedHash, generatedBytes.length, true));
		UpdatePlan removal = UpdatePlanner
				.planRemoval(UpdatePlanner.RemovalInput.builder(target.flatTarget(), files).build());
		assertEquals(
				List.of(
						PlanRows.preservation(
								Root.GAME_DIR, "mods/remove.jar", hash, bytes.length,
								UpdatePlan.PreservationProof.ACTIVE_LEDGER)),
				PlanRows.preservations(removal));
		UpdateTransaction transaction = UpdateTransaction.createRemoval(
				removal, ClientPlatform.LINUX, expected, storage.overlayDigest(target.manifest().modpackId()),
				new PlannedAgainst(planInputs(), target.flatTarget().ownershipLedger));
		storage.selections().remove(target.manifest().modpackId());
		ImmutableFiles.deleteIfExists(storage.objectFile(hash));

		assertInstanceOf(
				UpdateCommit.Applied.class,
				commits.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null)));
		assertFalse(Files.exists(live));
		assertFalse(Files.exists(generatedLive));
		assertTrue(FileIntegrity.matches(storage.objectFile(hash), bytes.length, hash));
		assertFalse(Files.exists(storage.activeDirectory()));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())));
		assertTrue(storage.selections().get(target.manifest().modpackId()).isEmpty());
	}

	@Test
	void aCommittedRemovalTailRunsBeforeTheNextFreshApply() throws Exception {
		ClientStorage storage = storage();
		byte[] removedBytes = bytes("committed-removal");
		String removedHash = store(storage, removedBytes);
		SelectedModpackTarget removed = UpdateTestFixtures
				.target(storage, "mods/committed-removal.jar", "mod", false, removedHash, removedBytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(removed, "mods/committed-removal.jar", removedBytes), removed));
		Path live = storage.gameDirectory().resolve("mods/committed-removal.jar");
		Files.createDirectories(live.getParent());
		Files.write(live, removedBytes);
		String removedId = removed.manifest().modpackId();
		SelectionIntent expected = removed.selection().intent();
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, "mods/committed-removal.jar"),
				new UpdatePlan.FileState(removedHash, removedBytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, "mods/committed-removal.jar"),
				new UpdatePlan.FileState(removedHash, removedBytes.length, true));
		UpdatePlan removal = UpdatePlanner
				.planRemoval(UpdatePlanner.RemovalInput.builder(removed.flatTarget(), files).build());
		storage.selections().put(removedId, expected);
		OverlayRows.putLegacy(storage, removedId, "config/removed-state.txt", removedHash, removedBytes.length);
		UpdateTransaction transaction = UpdateTransaction.createRemoval(
				removal, ClientPlatform.LINUX, expected, storage.overlayDigest(removedId),
				new PlannedAgainst(planInputs(), removed.flatTarget().ownershipLedger));
		Path connection = storage.connectionFile(removedId);
		Files.createDirectories(connection.getParent());
		Files.writeString(connection, "{}", StandardCharsets.UTF_8);

		try {
			new UpdateCommit(storage, new UpdateCommit.Probe() {
				@Override
				public void reached(UpdateCommit.Step step) {
					if (step == UpdateCommit.Step.COMMITTED) throw new Crash();
				}
			}).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
			fail("the removal must stop at COMMITTED");
		} catch (Crash expectedCrash) {
			// the committed tail has not run
		}
		assertEquals(UpdateTransaction.Phase.COMMITTED, new UpdateJournal(storage).read().phase());
		assertFalse(
				storage.readOverlayRows(removedId).isEmpty(), "the removed pack's state is still there for the tail");
		assertEquals(expected, storage.selections().get(removedId).orElseThrow());
		assertTrue(Files.exists(connection));

		byte[] nextBytes = bytes("after-committed-removal");
		String nextHash = store(storage, nextBytes);
		ModpackJsons.CompleteModpackContentFields fields = UpdateTestFixtures
				.fields("mods/after-committed-removal.jar", "mod", false, nextHash, nextBytes.length);
		fields.modpackId = "def5678";
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget next = SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(next, "mods/after-committed-removal.jar", nextBytes), next));

		// The timeline can still restore the removed pack, so the player's edits stay with its history.
		assertTrue(Files.isDirectory(storage.historyPackDirectory(removedId)));
		assertFalse(storage.readOverlayRows(removedId).isEmpty(), "the pack's edits live as long as its history");
		assertTrue(storage.selections().get(removedId).isEmpty(), "the committed removal forgot the pack's selection");
		assertFalse(Files.exists(connection.getParent()), "the committed removal forgot the pack's connection state");
	}

	private static final class Crash extends Error {}

	@Test
	void deactivationRestoresTheClientAndKeepsPackState() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("deactivated-object");
		String hash = store(storage, bytes);
		String managedPath = "config/empty/deactivate.txt";
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, managedPath, "config", false, hash, bytes.length);
		UpdateCommit commits = commits(storage);
		commit(storage, projectionPlan(target, managedPath, bytes), target);
		Path live = storage.gameDirectory().resolve(managedPath);
		Files.createDirectories(live.getParent());
		Files.write(live, bytes);
		Path userFile = Files
				.writeString(storage.gameDirectory().resolve("config/user.txt"), "user-owned", StandardCharsets.UTF_8);
		String overlayHash = store(storage, bytes("player-edit"));
		OverlayRows.putLegacy(
				storage, target.manifest().modpackId(), "config/options.txt", overlayHash, bytes("player-edit").length);
		SelectionIntent expected = target.selection().intent();
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, managedPath),
				new UpdatePlan.FileState(hash, bytes.length, true), new UpdatePlan.FileKey(Root.GAME_DIR, managedPath),
				new UpdatePlan.FileState(hash, bytes.length, true));
		UpdatePlan deactivation = UpdatePlanner
				.planRemoval(UpdatePlanner.RemovalInput.builder(target.flatTarget(), files).build());

		assertInstanceOf(
				UpdateCommit.Applied.class, commits
						.run(
								new UpdateCommit.Fresh(
										() -> UpdateCommit.Built.of(
												UpdateTransaction.createDeactivation(
														deactivation, ClientPlatform.LINUX, expected,
														storage.overlayDigest(target.manifest().modpackId()),
														new PlannedAgainst(
																planInputs(), target.flatTarget().ownershipLedger))),
										null)));
		assertFalse(Files.exists(live));
		assertFalse(Files.exists(live.getParent()));
		assertTrue(Files.isDirectory(userFile.getParent()));
		assertEquals("user-owned", Files.readString(userFile, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())));
		assertEquals(expected, storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertEquals(
				overlayHash,
				OverlayRows.edits(storage, target.manifest().modpackId()).get("config/options.txt").sha1());
	}

	@Test
	void treatsAccessDeniedAsARecoverableStorageLockOnlyWhereItMeansOne() {
		assertTrue(StorageConditions.isLockFailure(new AccessDeniedException("active", "backup", null), true));
		assertFalse(StorageConditions.isLockFailure(new AccessDeniedException("active", "backup", null), false));
		FileSystemException german = new FileSystemException(
				"active", null,
				"Der Prozess kann nicht auf die Datei zugreifen, da sie von einem anderen Prozess verwendet wird");
		assertTrue(StorageConditions.isLockFailure(german, true));
		assertTrue(StorageConditions.isLockFailure(german, false));
		assertTrue(
				StorageConditions.isLockFailure(new FileSystemException("active", null, "プロセスはファイルにアクセスできません"), false));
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
		Path legacy = storage.gameDirectory()
				.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR)
				.resolve("abc1234")
				.resolve(contentToken)
				.resolve(selectionDigest + ".json");
		Files.createDirectories(legacy.getParent());
		Files.writeString(
				legacy, legacyDocument(contentToken, selectionDigest, HashUtils.sha1("nested")),
				StandardCharsets.UTF_8);
		ClientObjectStore.measure(storage);
		assertTrue(Files.exists(legacy));
		assertNull(storage.activeBundle());
	}

	private static String legacyDocument(String contentToken, String selectionDigest, String nestedHash) {
		return "{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\"" + contentToken
				+ "\",\"selectionDigest\":\"" + selectionDigest
				+ "\",\"entries\":[{\"logicalPath\":\"mods/nested.jar\",\"sha1\":\"" + nestedHash + "\",\"size\":1}]}";
	}
}
