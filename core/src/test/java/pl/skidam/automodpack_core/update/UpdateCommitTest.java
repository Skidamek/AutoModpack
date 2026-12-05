package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystemLoopException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.NotLinkException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.ModpackPathPolicy;
import pl.skidam.automodpack_core.modpack.group.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

class UpdateCommitTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void commitsAnImmutableProjectionFromCas() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "projection-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		Path projectionFile = storage.activePath("mods/new.jar");
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()),
				List.of(PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertTrue(FileIntegrity.matches(projectionFile, bytes.length, hash));
		assertVerifiedObjectProjection(storage.objectFile(hash), projectionFile, bytes.length, hash);
		ClientStorageJsons.ClientGenerationStateFields activeState = storage.readActiveState();
		assertEquals(target.packTarget().contentToken(), activeState.contentToken);
		assertEquals(target.document().ownershipLedger(), OwnershipLedger.fromFields(activeState.ownershipLedger));
		assertEquals(target.selection().intent(), storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertEquals(target.manifest().modpackId(), storage.activeModpackId());
		assertFalse(Files.exists(storage.automodpackDirectory().resolve("modpacks")));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aMetadataOnlyPolicyAdvanceCommitsAgainstTheInstalledGeneration() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "projection-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		UpdatePlan install = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()),
				List.of(PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, install, installed) instanceof UpdateCommit.Applied);

		// The server reorganized the policy without touching the served bytes: same content token, new policy document.
		GroupManifest reorganized = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advanced = PackDocument.create(reorganized, TestPacks.policySha1(reorganized), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(advanced, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		assertEquals(installed.packTarget().contentToken(), target.packTarget().contentToken());
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertNotEquals(installed.document().policySha1(), target.document().policySha1());
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void aPolicyOnlyAdvanceRecoversFromALaggingMirror() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "projection-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		UpdatePlan install = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()),
				List.of(PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, install, installed) instanceof UpdateCommit.Applied);

		// The mirror only witnessed the generation the old policy came with; the head advanced the policy without a journal sync.
		GroupManifest advanced = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advancedDocument = PackDocument.create(advanced, TestPacks.policySha1(advanced), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(advancedDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		assertEquals(installed.packTarget().contentToken(), target.packTarget().contentToken());
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void commitsGeneratedCopyOwnershipWithTheGenerationTransaction() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] rootBytes = "root-object".getBytes(StandardCharsets.UTF_8);
		byte[] nestedBytes = "nested-object".getBytes(StandardCharsets.UTF_8);
		String rootHash = store(storage, rootBytes);
		String nestedHash = store(storage, nestedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash, rootBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash, nestedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(target.manifest().modpackId()), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(), List.of(generated), ChangeSet.empty());

		assertTrue(UpdateTestFixtures.commit(storage, plan, target) instanceof UpdateCommit.Applied);

		GeneratedCopyState state = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(target.selection().intent()));
		assertEquals(nestedHash, state.bundleSha1());
		assertEquals(nestedBytes.length, state.bundleSize());
		assertTrue(FileIntegrity.matches(storage.modsDirectory().resolve("nested.jar"), nestedBytes.length, nestedHash));
	}

	@Test
	void persistsGeneratedCopyOwnershipBeforeTheFirstLiveMutation() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] rootBytes = "root-object".getBytes(StandardCharsets.UTF_8);
		byte[] nestedBytes = "nested-object".getBytes(StandardCharsets.UTF_8);
		String rootHash = store(storage, rootBytes);
		String nestedHash = store(storage, nestedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash, rootBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash, nestedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(target.manifest().modpackId()), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(), List.of(generated), ChangeSet.empty());
		Files.createDirectories(storage.modsDirectory().resolve("nested.jar"));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.ReplanRequired);
		GeneratedCopyState state = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(target.selection().intent()));
		assertEquals(nestedHash, state.bundleSha1());
		assertEquals(nestedBytes.length, state.bundleSize());
		assertTrue(Files.isDirectory(storage.modsDirectory().resolve("nested.jar")), "The live mutation must not have run");
	}

	@Test
	void transactionEntriesRoundTripThroughRuntimeGson() {
		String sourceHash = "a".repeat(HashUtils.SHA1_HEX_LENGTH);
		String targetHash = "b".repeat(HashUtils.SHA1_HEX_LENGTH);
		List<Object> values = List.of(
				PlanRows.operation(Root.PROJECTION, "mods/example.jar", OperationType.INSTALL_OBJECT, sourceHash, 12, null),
				PlanRows.projected(Root.PROJECTION, "mods/example.jar", true, sourceHash, 12),
				PlanRows.preservation(Root.GAME_DIR, "mods/local.jar", sourceHash, 12, UpdatePlan.PreservationProof.PLAYER_CONSENT),
				PlanRows.baseline(Root.PROJECTION, "config/example.json", targetHash, 9, false),
				new UpdatePlan.Conflict("pack123", sourceHash, Set.of("example"), "mods/local.jar", "mods/server.jar"));

		for (Object value : values.subList(0, values.size() - 1)) assertEquals(value, ConfigTools.parse(ConfigTools.GSON.toJson(value), value.getClass()));
		UpdatePlan.Conflict conflict = (UpdatePlan.Conflict) values.get(values.size() - 1);
		UpdatePlan.Conflict parsed = ConfigTools.parse(ConfigTools.GSON.toJson(conflict), UpdatePlan.Conflict.class);
		assertEquals(ConfigTools.GSON.toJson(conflict), ConfigTools.GSON.toJson(parsed));
	}

	@Test
	void metadataOnlyUpdateKeepsProjectionAndDoesNotRequireCasObject() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "metadata-only-projection".getBytes(StandardCharsets.UTF_8);
		Files.createDirectories(storage.activePath("mods"));
		String hash = HashUtils.getHash(Files.write(storage.activePath("mods/existing.jar"), bytes));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/existing.jar", true, hash, bytes.length)), clientConfig(target.manifest().modpackId()), Set.of(), List.of(), List.of(), List.of(), List.of(),
				ChangeSet.empty());

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertTrue(FileIntegrity.matches(storage.activePath("mods/existing.jar"), bytes.length, hash));
		assertTrue(Files.exists(storage.objectFile(hash)), "the instance snapshot pins projection bytes in CAS");
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void emptyOperationsRebuildsProjectionWhenAnUnlistedFileIsPresent() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "metadata-only-projection".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		Files.createDirectories(storage.activePath("mods"));
		Files.write(storage.activePath("mods/existing.jar"), bytes);
		Files.createDirectories(storage.activePath("shaderpacks"));
		Path stray = storage.activePath("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt");
		Files.writeString(stray, "#Mon Aug 24 12:06:20 PDT 2026\nFXAA_STRENGTH=100\n", StandardCharsets.UTF_8);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/existing.jar", true, hash, bytes.length)), clientConfig(target.manifest().modpackId()), Set.of(), List.of(), List.of(), List.of(), List.of(),
				ChangeSet.empty());

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertTrue(FileIntegrity.matches(storage.activePath("mods/existing.jar"), bytes.length, hash));
		assertFalse(Files.exists(stray));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void everyProjectionChangeMovesTheTreeDigestAndIsAScannedChangeOnceADirectoryScanTookIt() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] keepBytes = "kept-pack-file".getBytes(StandardCharsets.UTF_8);
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = "removed-pack-file".getBytes(StandardCharsets.UTF_8);
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = twoFileTarget(storage, "mods/keep.jar", "mods/gone.jar", keepHash, keepBytes.length, goneHash, goneBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/gone.jar", OperationType.INSTALL_OBJECT, goneHash, goneBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash, keepBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/gone.jar", true, goneHash, goneBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied applied && !applied.scannedFilesChanged());
		String installedDigest = ProjectionMarker.read(storage).treeDigest();
		assertNotNull(installedDigest);

		try {
			ProjectionAvailability.loadableModsDirectory(storage.gameDirectory());
			SelectedModpackTarget next = nextTarget(storage, installed, "mods/keep.jar", keepHash, keepBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
			UpdatePlan update = UpdateTestFixtures.plan(next, clientConfig(next.manifest().modpackId()), List.of(
					PlanRows.operation(Root.PROJECTION, "mods/gone.jar", OperationType.DELETE, null, -1, goneHash)),
					List.of(PlanRows.projected(Root.PROJECTION, "mods/gone.jar", false, null, -1),
							PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
			UpdateCommit.Outcome outcome = UpdateTestFixtures.commit(storage, update, next);

			UpdateCommit.Applied applied = assertInstanceOf(UpdateCommit.Applied.class, outcome);
			assertTrue(applied.scannedChanges().contains(UpdateCommit.PROJECTION_SCANNED_CHANGE));
			assertNotEquals(installedDigest, ProjectionMarker.read(storage).treeDigest());
			assertFalse(ProjectionMarker.read(storage).dirty());
		} finally {
			ProjectionAvailability.forget(storage.gameDirectory());
		}
	}

	@Test
	void recoveryRebuildsAPartialProjectionSwapFromCas() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] oldBytes = "old-projection".getBytes(StandardCharsets.UTF_8);
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		UpdateCommit commits = UpdateTestFixtures.commits(storage);
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(oldTarget, clientConfig(oldTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/old.jar", OperationType.INSTALL_OBJECT, oldHash, oldBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/old.jar", true, oldHash, oldBytes.length))), oldTarget) instanceof UpdateCommit.Applied);

		byte[] newBytes = "new-projection".getBytes(StandardCharsets.UTF_8);
		String newHash = store(storage, newBytes);
		GroupManifest newManifest = GroupManifestValidator.validate(UpdateTestFixtures.fields("mods/new.jar", "mod", false, newHash, newBytes.length));
		PackDocument newRecord = PackDocument.create(newManifest, TestPacks.policySha1(newManifest), Instant.parse("2026-01-02T00:00:00Z"), oldTarget.document().ownershipLedger());
		SelectionIntent intent = oldTarget.selection().intent();
		TestPacks.stageGeneration(storage, newRecord);
		SelectedModpackTarget newTarget = SelectedModpackTarget.prepare(newRecord, intent, intent, ClientPlatform.LINUX);
		UpdatePlan newPlan = UpdateTestFixtures.plan(newTarget, clientConfig(newTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, newHash, newBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, newHash, newBytes.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, newPlan, newTarget);
		new UpdateJournal(storage).write(transaction);
		Files.move(storage.activeDirectory(), storage.legacyBackupDirectory());
		Files.createDirectories(storage.activeDirectory().resolve("mods"));
		Files.writeString(storage.activePath("mods/partial.jar"), "partial", StandardCharsets.UTF_8);

		assertTrue(commits.run(new UpdateCommit.Recover(null)) instanceof UpdateCommit.Applied);

		assertTrue(FileIntegrity.matches(storage.activePath("mods/new.jar"), newBytes.length, newHash));
		assertFalse(Files.exists(storage.activePath("mods/partial.jar")));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void retiringAJournalMidSwapPutsTheOnlyProjectionBack() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] oldBytes = "old-projection".getBytes(StandardCharsets.UTF_8);
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(oldTarget, clientConfig(oldTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/old.jar", OperationType.INSTALL_OBJECT, oldHash, oldBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/old.jar", true, oldHash, oldBytes.length))), oldTarget) instanceof UpdateCommit.Applied);

		byte[] newBytes = "new-projection".getBytes(StandardCharsets.UTF_8);
		String newHash = store(storage, newBytes);
		SelectedModpackTarget newTarget = nextTarget(storage, oldTarget, "mods/new.jar", newHash, newBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdatePlan newPlan = UpdateTestFixtures.plan(newTarget, clientConfig(newTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, newHash, newBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, newHash, newBytes.length)));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, newPlan, newTarget));
		// The swap moved active aside and stopped before incoming moved in.
		Files.move(storage.activeDirectory(), storage.legacyBackupDirectory());
		Files.createDirectories(storage.legacyIncomingDirectory().resolve("mods"));
		Files.write(storage.legacyIncomingDirectory().resolve("mods/new.jar"), newBytes);

		Path stuckJournal = PublicationSweep.retireJournal(storage);

		assertTrue(FileIntegrity.matches(storage.activePath("mods/old.jar"), oldBytes.length, oldHash));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
		assertTrue(Files.isRegularFile(stuckJournal));
		assertEquals(oldTarget.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void retiringAJournalAfterItsSwapKeepsTheSwappedProjection() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] oldBytes = "old-projection".getBytes(StandardCharsets.UTF_8);
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(oldTarget, clientConfig(oldTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/old.jar", OperationType.INSTALL_OBJECT, oldHash, oldBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/old.jar", true, oldHash, oldBytes.length))), oldTarget) instanceof UpdateCommit.Applied);

		byte[] newBytes = "new-projection".getBytes(StandardCharsets.UTF_8);
		String newHash = store(storage, newBytes);
		SelectedModpackTarget newTarget = nextTarget(storage, oldTarget, "mods/new.jar", newHash, newBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdatePlan newPlan = UpdateTestFixtures.plan(newTarget, clientConfig(newTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, newHash, newBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, newHash, newBytes.length)));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, newPlan, newTarget));
		Files.move(storage.activeDirectory(), storage.legacyBackupDirectory());
		Files.createDirectories(storage.activePath("mods"));
		Files.write(storage.activePath("mods/new.jar"), newBytes);

		PublicationSweep.retireJournal(storage);

		assertTrue(FileIntegrity.matches(storage.activePath("mods/new.jar"), newBytes.length, newHash));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void orphanedPublicationDirectoriesAreSweptSoTheNextUpdateAppliesItsLiveOperations() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Files.createDirectories(storage.legacyIncomingDirectory().resolve("mods"));
		Files.writeString(storage.legacyIncomingDirectory().resolve("mods/stale.jar"), "stale", StandardCharsets.UTF_8);
		Files.createDirectories(storage.legacyBackupDirectory());
		Files.writeString(storage.legacyBackupDirectory().resolve("old.jar"), "old", StandardCharsets.UTF_8);

		// Boot recovery with no usable journal sweeps them: left in place, the directories read as a publication
		// already started and the next update's live operations are silently skipped over a successful verdict.
		PublicationSweep.sweepUnpinnedDirectories(storage);
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));

		byte[] bytes = "live-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/applied.json", "config", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "config/applied.json", OperationType.INSTALL_OBJECT, hash, bytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/applied.json", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/applied.json", true, hash, bytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/applied.json", true, hash, bytes.length)));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertArrayEquals(bytes, Files.readAllBytes(storage.gameDirectory().resolve("config/applied.json")));
	}

	@Test
	void gameDirectoryDriftRequestsAReplanWithoutOverwritingTheNewBytes() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/replanned.json", "config", false, expectedHash, expectedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		Path live = storage.gameDirectory().resolve("config/replanned.json");
		byte[] newerBytes = "newer-player-file".getBytes(StandardCharsets.UTF_8);
		Files.createDirectories(live.getParent());
		Files.write(live, newerBytes);
		new UpdateJournal(storage).write(transaction);

		UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));

		assertTrue(execution instanceof UpdateCommit.ReplanRequired);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, execution.status());
		assertArrayEquals(newerBytes, Files.readAllBytes(live));
		assertEquals(UpdateTransaction.Phase.PLANNED, new UpdateJournal(storage).read().phase(), "a replan before the first write keeps the journal unstarted");
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
	}

	@Test
	void aChangedBaselineCaptureRequestsAReplanInsteadOfFailingTheRecovery() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] expectedBytes = "expected-cache-content".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/durw/cache.db", "config", false, expectedHash, expectedBytes.length);
		Path live = storage.gameDirectory().resolve("config/durw/cache.db");
		byte[] plannedBytes = "planned-cache-content".getBytes(StandardCharsets.UTF_8);
		Files.createDirectories(live.getParent());
		Files.write(live, plannedBytes);
		String plannedHash = HashUtils.sha1(plannedBytes);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/durw/cache.db", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/durw/cache.db", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, plannedHash)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/durw/cache.db", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/durw/cache.db", true, expectedHash, expectedBytes.length)),
				clientConfig(target.manifest().modpackId()), Set.of(), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/durw/cache.db", plannedHash, plannedBytes.length, false)),
				List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		// A running mod rewrites its cache file between planning and the next boot's recovery, so the pinned baseline no longer names the live bytes.
		byte[] rewrittenBytes = "rewritten-by-the-running-mod".getBytes(StandardCharsets.UTF_8);
		Files.write(live, rewrittenBytes);

		UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));

		assertTrue(execution instanceof UpdateCommit.ReplanRequired);
		assertArrayEquals(rewrittenBytes, Files.readAllBytes(live));
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		assertTrue(Files.exists(storage.transactionFile()), "the journal stays pending for the replan instead of being retired");
	}

	@Test
	void helperRecoveryFinishesAPartialApplyThatAlreadyWroteCapturedAbsentFiles() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] configBytes = "configured=true\n".getBytes(StandardCharsets.UTF_8);
		String configHash = store(storage, configBytes);
		byte[] oldPack = "old-resource-pack".getBytes(StandardCharsets.UTF_8);
		byte[] newPack = "new-resource-pack".getBytes(StandardCharsets.UTF_8);
		String oldPackHash = store(storage, oldPack);
		String newPackHash = store(storage, newPack);
		SelectedModpackTarget target = twoFileTarget(storage, "config/first.properties", "config/later.properties", configHash, configBytes.length, newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(liveConfig.getParent());
		Files.write(liveConfig, configBytes);
		Files.write(livePack, oldPack);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/later.properties", OperationType.INSTALL_OBJECT, newPackHash, newPack.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/later.properties", OperationType.INSTALL_OBJECT, newPackHash, newPack.length, oldPackHash)).stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/later.properties", true, newPackHash, newPack.length),
						PlanRows.projected(Root.GAME_DIR, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/later.properties", true, newPackHash, newPack.length)),
				clientConfig(target.manifest().modpackId()), Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/first.properties", "", -1, true),
						PlanRows.baseline(Root.GAME_DIR, "config/later.properties", oldPackHash, oldPack.length, false)),
				List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));

		UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));

		assertTrue(execution instanceof UpdateCommit.Applied, () -> "expected applied recovery, got " + execution);
		assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
		assertArrayEquals(newPack, Files.readAllBytes(livePack));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void recoverySkipsAlreadyWrittenFilesAfterAShareLockedLaterFile() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS);
		OpenOption noShareDelete = noShareDelete();
		Assumptions.assumeTrue(noShareDelete != null);
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] configBytes = "configured=true\n".getBytes(StandardCharsets.UTF_8);
		String configHash = store(storage, configBytes);
		byte[] oldPack = "old-resource-pack".getBytes(StandardCharsets.UTF_8);
		byte[] newPack = "new-resource-pack".getBytes(StandardCharsets.UTF_8);
		String oldPackHash = store(storage, oldPack);
		String newPackHash = store(storage, newPack);
		SelectedModpackTarget target = twoFileTarget(storage, "config/first.properties", "config/later.properties", configHash, configBytes.length, newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(livePack.getParent());
		Files.write(livePack, oldPack);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/later.properties", OperationType.INSTALL_OBJECT, newPackHash, newPack.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/later.properties", OperationType.INSTALL_OBJECT, newPackHash, newPack.length, oldPackHash)).stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/later.properties", true, newPackHash, newPack.length),
						PlanRows.projected(Root.GAME_DIR, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/later.properties", true, newPackHash, newPack.length)),
				clientConfig(target.manifest().modpackId()), Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/first.properties", "", -1, true),
						PlanRows.baseline(Root.GAME_DIR, "config/later.properties", oldPackHash, oldPack.length, false)),
				List.of(), List.of(), ChangeSet.empty());

		try (FileChannel ignored = FileChannel.open(livePack, StandardOpenOption.READ, StandardOpenOption.WRITE, noShareDelete)) {
			UpdateCommit.Outcome deferred = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, plan, target)), null));
			assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, deferred.status(), () -> "share-locked later file was " + deferred);
			assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
			assertArrayEquals(oldPack, Files.readAllBytes(livePack));
		}

		UpdateCommit.Outcome recovered = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));
		assertTrue(recovered instanceof UpdateCommit.Applied, () -> "expected applied recovery, got " + recovered);
		assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
		assertArrayEquals(newPack, Files.readAllBytes(livePack));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void anUnreadableLiveFileIsALockOrFailureInsteadOfDrift() throws Exception {
		Assumptions.assumeTrue(temporaryDirectory.getFileSystem().supportedFileAttributeViews().contains("posix"));
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		byte[] plannedBytes = "planned-game-file".getBytes(StandardCharsets.UTF_8);
		String plannedHash = HashUtils.sha1(plannedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/locked.bin", "config", false, expectedHash, expectedBytes.length);
		Path live = storage.gameDirectory().resolve("config/locked.bin");
		Files.createDirectories(live.getParent());
		Files.write(live, plannedBytes);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, plannedHash)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/locked.bin", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/locked.bin", true, expectedHash, expectedBytes.length)),
				clientConfig(target.manifest().modpackId()), Set.of(), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/locked.bin", plannedHash, plannedBytes.length, false)),
				List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		Set<PosixFilePermission> previous = Files.getPosixFilePermissions(live);
		Files.setPosixFilePermissions(live, Set.of());
		try {
			try (var ignored = Files.newByteChannel(live, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
				Assumptions.assumeTrue(false, "this uid can still read a mode-000 file");
			} catch (AccessDeniedException expected) {
			}
			try {
				UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Recover(null));
				assertFalse(execution instanceof UpdateCommit.ReplanRequired, () -> "unreadable live file looked like drift: " + execution);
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
	void aRebuiltTransactionRetiresAnInterruptedApply() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] earlyBytes = "early-game-file".getBytes(StandardCharsets.UTF_8);
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = "newer-player-file".getBytes(StandardCharsets.UTF_8);
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);

		// Attempt one plans against a world without the player's file and dies on it before any live write.
		UpdatePlan interruptedPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdateCommit.Outcome first = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)), null));

		assertTrue(first instanceof UpdateCommit.ReplanRequired);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		assertFalse(Files.exists(storage.gameDirectory().resolve("config/early.txt")));
		assertArrayEquals(playerBytes, Files.readAllBytes(drifted));

		// The rebuild names the live tree attempt one refused to touch: early still absent, the player's file still present.
		UpdatePlan rebuiltPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, playerHash),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdateCommit.Outcome second = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, rebuiltPlan, target)), null));

		assertTrue(second instanceof UpdateCommit.Applied);
		assertArrayEquals(earlyBytes, Files.readAllBytes(storage.gameDirectory().resolve("config/early.txt")));
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void theReviewedCommitDoorRebuildsOnceAndReturnsThePlanThatApplied() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] earlyBytes = "early-game-file".getBytes(StandardCharsets.UTF_8);
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = "newer-player-file".getBytes(StandardCharsets.UTF_8);
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);
		UpdatePlan interruptedPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdatePlan rebuiltPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, playerHash),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdateCommit commits = UpdateTestFixtures.commits(storage);

		UpdatePlan applied = commits.commit(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
				cause -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, rebuiltPlan, target)));

		assertEquals(rebuiltPlan, applied);
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aSecondReplanRequiredPastTheRebuildIsTerminalOnTheReviewedDoor() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] earlyBytes = "early-game-file".getBytes(StandardCharsets.UTF_8);
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		Files.write(drifted, "newer-player-file".getBytes(StandardCharsets.UTF_8));
		UpdatePlan interruptedPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdateCommit commits = UpdateTestFixtures.commits(storage);

		// The rebuild still names a world the live tree disagrees with, so the budget is spent and the second verdict is terminal.
		assertThrows(UpdateReplanRequiredException.class, () -> commits.commit(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
				cause -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target))));

		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		assertTrue(Files.exists(storage.transactionFile()), "The terminal replan leaves the journal pending for the next review");
	}

	@Test
	void aRefusingRecoveryRebuildIsTerminalWithoutASecondRebuild() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "refused-rebuild-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/refused.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/refused.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/refused.jar", true, hash, bytes.length)));
		UpdateTransaction pending = UpdateTestFixtures.createTransaction(storage, plan, target);
		// The configuration moved after planning, so recovery must rebuild before it can replay.
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(pending.expectedClientConfig);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(pending);
		UpdateCommit commits = UpdateTestFixtures.commits(storage);
		AtomicInteger rebuilds = new AtomicInteger();

		UpdateCommit.Outcome outcome = commits.run(new UpdateCommit.Recover(cause -> {
			rebuilds.incrementAndGet();
			throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable inputs changed the pending update outcome; a new review is required");
		}));

		assertTrue(outcome instanceof UpdateCommit.ReplanRequired);
		assertEquals(1, rebuilds.get(), "The rebuild's own refusal is terminal; no second rebuild may follow it");
		assertTrue(Files.exists(storage.transactionFile()), "The journal stays pending for the next fresh review");
	}

	@Test
	void theRecoveryDoorRebuildsAtTheDriftTriggerAndOncePastTheRebuild() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] earlyBytes = "early-game-file".getBytes(StandardCharsets.UTF_8);
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = "expected-game-file".getBytes(StandardCharsets.UTF_8);
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = "newer-player-file".getBytes(StandardCharsets.UTF_8);
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);
		UpdatePlan pendingPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdatePlan stillDriftedPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		UpdatePlan settledPlan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, playerHash),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
		// The pending journal drifted its configuration after planning, so the recovery rebuilds before it replays.
		UpdateTransaction pending = UpdateTestFixtures.createTransaction(storage, pendingPlan, target);
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(pending.expectedClientConfig);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(pending);
		UpdateCommit commits = UpdateTestFixtures.commits(storage);
		AtomicInteger rebuilds = new AtomicInteger();

		UpdateCommit.Outcome outcome = commits.run(new UpdateCommit.Recover(cause -> {
			UpdatePlan plan = rebuilds.incrementAndGet() == 1 ? stillDriftedPlan : settledPlan;
			return UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, plan, target));
		}));

		assertTrue(outcome instanceof UpdateCommit.Applied);
		assertEquals(2, rebuilds.get(), "The drift trigger rebuilds once, and the replan-required apply gets exactly one more");
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void clientConfigurationDriftRequestsAReplanWithoutOverwritingTheNewSettings() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "config-drift".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/config-drift.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/config-drift.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/config-drift.jar", true, hash, bytes.length)));
		ClientConfigJsons.ClientConfigFieldsV3 expected = new ClientConfigJsons.ClientConfigFieldsV3();
		TomlConfigs.save(storage.clientConfigFile(), expected, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		UpdateTransaction transaction = UpdateTransaction.create(plan, target, storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(expected, null));
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(expected);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);

		UpdateCommit.Outcome execution = UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));

		assertTrue(execution instanceof UpdateCommit.ReplanRequired);
		assertFalse(TomlConfigs.read(storage.clientConfigFile(), ClientConfigJsons.ClientConfigFieldsV3.class).orElseThrow().playMusic);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
	}

	@Test
	void replacesDeferredProjectionRequestInTheFixedMailboxWithTheLatestTarget() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] oldBytes = "mailbox-old".getBytes(StandardCharsets.UTF_8);
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/mailbox-old.jar", "mod", false, oldHash, oldBytes.length);
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/mailbox-old.jar", OperationType.INSTALL_OBJECT, oldHash, oldBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/mailbox-old.jar", true, oldHash, oldBytes.length))), installed) instanceof UpdateCommit.Applied);

		byte[] deferredBytes = "mailbox-deferred".getBytes(StandardCharsets.UTF_8);
		String deferredHash = store(storage, deferredBytes);
		SelectedModpackTarget deferredTarget = nextTarget(storage, installed, "mods/mailbox-deferred.jar", deferredHash, deferredBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdatePlan deferredPlan = UpdateTestFixtures.plan(deferredTarget, clientConfig(deferredTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/mailbox-deferred.jar", OperationType.INSTALL_OBJECT, deferredHash, deferredBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/mailbox-deferred.jar", true, deferredHash, deferredBytes.length)));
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
			ModpackJsons.ModpackContentFields.ModpackContentItem deferredItem = deferredTarget.flatTarget().list.stream()
					.filter(item -> item.file.equals("mods/mailbox-deferred.jar")).findFirst().orElseThrow();
			assertTrue(ClientGenerationDiff.candidatePaths(storage, deferredItem, pending).contains(storage.objectFile(deferredHash)));
		}
		assertTrue(FileIntegrity.matches(storage.activePath("mods/mailbox-old.jar"), oldBytes.length, oldHash));
		Files.createDirectories(storage.legacyIncomingDirectory());
		Files.writeString(storage.legacyIncomingDirectory().resolve("stale.txt"), "stale", StandardCharsets.UTF_8);

		byte[] latestBytes = "mailbox-latest".getBytes(StandardCharsets.UTF_8);
		String latestHash = store(storage, latestBytes);
		SelectedModpackTarget latestTarget = nextTarget(storage, deferredTarget, "mods/mailbox-latest.jar", latestHash, latestBytes.length, Instant.parse("2026-01-03T00:00:00Z"));
		UpdatePlan latestPlan = UpdateTestFixtures.plan(latestTarget, clientConfig(latestTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/mailbox-latest.jar", OperationType.INSTALL_OBJECT, latestHash, latestBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/mailbox-latest.jar", true, latestHash, latestBytes.length)));

		assertTrue(UpdateTestFixtures.commit(storage, latestPlan, latestTarget) instanceof UpdateCommit.Applied);
		assertTrue(FileIntegrity.matches(storage.activePath("mods/mailbox-latest.jar"), latestBytes.length, latestHash));
		assertFalse(Files.exists(storage.activePath("mods/mailbox-deferred.jar")));
		assertFalse(Files.exists(storage.legacyIncomingDirectory().resolve("stale.txt")));
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void usesPendingPlannedSelectionAsTheLogicalConfigurationBase() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "pending-selection".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		ModpackJsons.CompleteModpackContentFields fields = UpdateTestFixtures.fields("mods/pending-selection.jar", "mod", false, hash, bytes.length);
		fields.modpackId = "def5678";
		PackDocument record = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, record);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(record, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/pending-selection.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/pending-selection.jar", true, hash, bytes.length)));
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
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] liveBytes = "observed-projection".getBytes(StandardCharsets.UTF_8);
		String liveHash = store(storage, liveBytes);
		SelectedModpackTarget liveTarget = UpdateTestFixtures.target(storage, "mods/observed.jar", "mod", false, liveHash, liveBytes.length);
		assertTrue(UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(liveTarget, clientConfig(liveTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/observed.jar", OperationType.INSTALL_OBJECT, liveHash, liveBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/observed.jar", true, liveHash, liveBytes.length))), liveTarget) instanceof UpdateCommit.Applied);

		byte[] stagedBytes = "staged-after-observation".getBytes(StandardCharsets.UTF_8);
		String stagedHash = store(storage, stagedBytes);
		SelectedModpackTarget stagedTarget = nextTarget(storage, liveTarget, "mods/staged.jar", stagedHash, stagedBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		UpdateTransaction staged = UpdateTestFixtures.createTransaction(storage, UpdateTestFixtures.plan(stagedTarget, clientConfig(stagedTarget.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/staged.jar", OperationType.INSTALL_OBJECT, stagedHash, stagedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/staged.jar", true, stagedHash, stagedBytes.length))), stagedTarget);

		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(liveTarget, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.JOIN), cache, null, request -> {});
			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken);

			UpdateJournal journal = new UpdateJournal(storage);
			journal.write(staged);
			journal.advance(staged, UpdateTransaction.Phase.PROJECTED);

			assertEquals(liveTarget.packTarget().contentToken(), observed.installed().contentToken, "One observation must not follow a journal it already read");
			assertEquals(new UpdatePlan.FileState(liveHash, liveBytes.length, true), observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/observed.jar")));
			assertNull(observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/staged.jar")), "The snapshot must not describe a publication that started after the observation");
			// A fresh observation does see that publication, so the assertions above are not vacuous.
			PendingUpdateView fresh = PendingUpdateView.observe(storage);
			assertEquals(stagedTarget.packTarget().contentToken(), fresh.installed(liveTarget.flatTarget()).contentToken);
		}
	}

	@Test
	void firstInstallPreservesLocalSameIdModBeforeProjectionApply() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] serverBytes = "server-sodium".getBytes(StandardCharsets.UTF_8);
		String serverHash = store(storage, serverBytes);
		Path local = storage.modsDirectory().resolve("local-sodium.jar");
		byte[] localBytes = "local-sodium".getBytes(StandardCharsets.UTF_8);
		Files.write(local, localBytes);
		String localHash = HashUtils.getHash(local);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/server-sodium.jar", "mod", false, serverHash, serverBytes.length);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(new UpdatePlan.FileKey(Root.GAME_DIR, "mods/local-sodium.jar"),
				new UpdatePlan.FileState(localHash, localBytes.length, true));
		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(null, target.flatTarget(), files, Set.of(),
				List.of(new UpdatePlan.ModInfo("mods/server-sodium.jar", serverHash, serverBytes.length, "1.0.0", Set.of("sodium"), Set.of())),
				List.of(new UpdatePlan.ModInfo("mods/local-sodium.jar", localHash, localBytes.length, "1.0.0", Set.of("sodium"), Set.of())), List.of(), List.of(), null,
				clientConfig(target.manifest().modpackId())));
		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, plan, target);

		assertTrue(execution instanceof UpdateCommit.Applied);
		assertFalse(Files.exists(local));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/server-sodium.jar"), serverBytes.length, serverHash));
		assertTrue(FileIntegrity.matches(storage.objectFile(localHash), localBytes.length, localHash));
	}

	@Test
	void firstInstallConsentPreservesLocalBytesBeforeSamePathReplacement() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] serverBytes = "server-replacement".getBytes(StandardCharsets.UTF_8);
		String serverHash = store(storage, serverBytes);
		Path local = storage.modsDirectory().resolve("shared.jar");
		byte[] localBytes = "locally-modified".getBytes(StandardCharsets.UTF_8);
		Files.write(local, localBytes);
		String localHash = HashUtils.getHash(local);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/shared.jar", "mod", false, serverHash, serverBytes.length);
		UpdatePlan.FileState localState = new UpdatePlan.FileState(localHash, localBytes.length, true);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(new UpdatePlan.FileKey(Root.GAME_DIR, "mods/shared.jar"), localState);
		UpdatePlan plan = UpdatePlanner.plan(new UpdatePlanner.Input(null, target.flatTarget(), files, Set.of(), List.of(), List.of(), List.of(), List.of(), null,
				clientConfig(target.manifest().modpackId()), ExistingMods.archive(Set.of("mods/shared.jar"))));

		assertTrue(UpdateTestFixtures.commit(storage, plan, target) instanceof UpdateCommit.Applied);

		assertFalse(Files.exists(local));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/shared.jar"), serverBytes.length, serverHash));
		assertTrue(FileIntegrity.matches(storage.objectFile(localHash), localBytes.length, localHash));
	}

	@Test
	void aPlannerRebuiltPlanAfterADeletePrefixStaysOutcomeCompatible() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] keepBytes = "kept-pack-file".getBytes(StandardCharsets.UTF_8);
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = "removed-pack-file".getBytes(StandardCharsets.UTF_8);
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = twoFileTarget(storage, "mods/keep.jar", "mods/gone.jar", keepHash, keepBytes.length, goneHash, goneBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/gone.jar", OperationType.INSTALL_OBJECT, goneHash, goneBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash, keepBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/gone.jar", true, goneHash, goneBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied);

		// The next generation no longer ships gone.jar; the planner plans its removal from the projection.
		SelectedModpackTarget next = nextTarget(storage, installed, "mods/keep.jar", keepHash, keepBytes.length, Instant.now());
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), next.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState, new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(next.manifest().modpackId()), null));
		assertTrue(first.files().stream().anyMatch(operation -> operation.operation() == OperationType.DELETE && operation.relativePath().equals("mods/gone.jar")),
				"The plan must remove the file the next generation dropped");

		// The delete prefix applies for real; the rebuilt plan then observes a world where it is already done.
		ImmutableFiles.deleteIfExists(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), next.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(next.manifest().modpackId()), null));

		assertTrue(first.sameOutcome(rebuilt), "An applied delete prefix must not read as a changed review");
	}

	@Test
	void aPlannerRebuiltPlanAfterDeletingAnUnlistedProjectionStaysOutcomeCompatible() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] keepBytes = "kept-pack-file".getBytes(StandardCharsets.UTF_8);
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = "unlisted-projection".getBytes(StandardCharsets.UTF_8);
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/keep.jar", "mod", false, keepHash, keepBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, keepHash, keepBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied);

		// gone.jar is extra projection: not on the installed or next manifest, so only the first plan carries its absent row.
		Files.write(storage.activePath("mods/gone.jar"), goneBytes);
		UpdatePlan.FileState keepState = new UpdatePlan.FileState(keepHash, keepBytes.length, true);
		UpdatePlan.FileState goneState = new UpdatePlan.FileState(goneHash, goneBytes.length, true);
		UpdatePlan first = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), installed.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState, new UpdatePlan.FileKey(Root.PROJECTION, "mods/gone.jar"), goneState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(installed.manifest().modpackId()), null));
		assertTrue(first.files().stream().anyMatch(operation -> operation.operation() == OperationType.DELETE && operation.relativePath().equals("mods/gone.jar")),
				"The plan must remove the extra projection the target never listed");

		Files.delete(storage.activePath("mods/gone.jar"));
		UpdatePlan rebuilt = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), installed.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.PROJECTION, "mods/keep.jar"), keepState),
				Set.of(), List.of(), List.of(), List.of(), List.of(), null, clientConfig(installed.manifest().modpackId()), null));

		assertNotEquals(first.files(), rebuilt.files(), "The extra delete leaves an absent row only on the first plan");
		assertTrue(first.sameOutcome(rebuilt), "destination() must ignore the already-applied extra delete");
	}

	@Test
	void corruptPendingTransactionIsSetAsideAndDoesNotBlockANewPlan() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "blocked-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/blocked.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/blocked.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/blocked.jar", true, hash, bytes.length)));
		Files.writeString(storage.transactionFile(), "active", StandardCharsets.UTF_8);

		// An unparseable pending transaction is evidence, not a blocker: it is set aside and the fresh plan proceeds.
		assertTrue(UpdateTestFixtures.commit(storage, plan, target) instanceof UpdateCommit.Applied);
		try (var leftovers = Files.list(storage.transactionFile().getParent())) {
			assertTrue(leftovers.anyMatch(path -> path.getFileName().toString().startsWith("update-transaction.json.corrupt-")));
		}
	}

	@Test
	void failedPreflightLeavesNoDurableTransaction() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "missing-object".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/missing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/missing.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/missing.jar", true, hash, bytes.length)));

		assertThrows(IOException.class, () -> UpdateTestFixtures.commit(storage, plan, target));

		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void installsEditableOverlayAsMutableCopyAndCopiesItToTheLiveGamePath() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] baseBytes = "server-base".getBytes(StandardCharsets.UTF_8);
		String baseHash = store(storage, baseBytes);
		byte[] editedBytes = "player-edit".getBytes(StandardCharsets.UTF_8);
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

		UpdateCommit.Outcome execution = UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()), operations, finalState), target);

		Path overlay = storage.overlayFile(target.manifest().modpackId(), "config/settings.json");
		Path live = storage.gameDirectory().resolve("config/settings.json");
		assertTrue(execution instanceof UpdateCommit.Applied);
		assertTrue(FileIntegrity.matches(overlay, editedBytes.length, editedHash));
		assertFalse(Files.isSameFile(storage.objectFile(editedHash), live));
		assertArrayEquals(editedBytes, Files.readAllBytes(live));
		assertTrue(FileIntegrity.matches(storage.activePath("config/settings.json"), baseBytes.length, baseHash));
	}

	@Test
	void preservesOwnedBytesWhileRestoringThePrePackBaseline() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] serverBytes = "pack-a-value".getBytes(StandardCharsets.UTF_8);
		byte[] baselineBytes = "player-value".getBytes(StandardCharsets.UTF_8);
		byte[] targetBytes = "pack-b-value".getBytes(StandardCharsets.UTF_8);
		String serverHash = store(storage, serverBytes);
		String baselineHash = store(storage, baselineBytes);
		String targetHash = store(storage, targetBytes);
		String restoredPath = "config/pack-a.json";
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, restoredPath, "config", false, serverHash, serverBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(installed, clientConfig(installed.manifest().modpackId()), List.of(
				PlanRows.operation(Root.PROJECTION, restoredPath, OperationType.INSTALL_OBJECT, serverHash, serverBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, restoredPath, OperationType.INSTALL_OBJECT, serverHash, serverBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, restoredPath, true, serverHash, serverBytes.length),
						PlanRows.projected(Root.GAME_DIR, restoredPath, true, serverHash, serverBytes.length)));
		assertTrue(UpdateTestFixtures.commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied);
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
		UpdatePlanner.SelectionContext selection = new UpdatePlanner.SelectionContext(installed.manifest().modpackId(), installed.flatTarget(), Map.of(), baseline,
				Set.of(baselineHash), Set.of());
		UpdatePlan switchPlan = UpdatePlanner.plan(new UpdatePlanner.Input(installed.flatTarget(), target.flatTarget(), files, Set.of(), List.of(), List.of(),
				List.of(), List.of(), selection, clientConfig(target.manifest().modpackId())));

		FileEdit preserved = PlanRows.preservations(switchPlan).get(0);
		assertEquals(restoredPath, preserved.relativePath());
		assertEquals(serverHash, preserved.expectedExistingHash());
		assertEquals(UpdatePlan.PreservationProof.ACTIVE_LEDGER, preserved.preservation());
		assertTrue(switchPlan.files().stream().anyMatch(file -> file.root() == Root.GAME_DIR && file.relativePath().equals(restoredPath)
				&& file.after() != null && baselineHash.equals(file.expectedHash())));
		assertTrue(UpdateTestFixtures.commit(storage, switchPlan, target) instanceof UpdateCommit.Applied);
		assertArrayEquals(baselineBytes, Files.readAllBytes(storage.gameDirectory().resolve(restoredPath)));
		assertTrue(FileIntegrity.matches(storage.objectFile(serverHash), serverBytes.length, serverHash));
	}

	@Test
	void removalSwapsToAnEmptyProjectionAndKeepsTheMirrorHistory() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "removable-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/remove.jar", "mod", false, hash, bytes.length);
		UpdatePlan install = UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()),
				List.of(PlanRows.operation(Root.PROJECTION, "mods/remove.jar", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/remove.jar", true, hash, bytes.length)));
		UpdateCommit commits = UpdateTestFixtures.commits(storage);
		UpdateTestFixtures.commit(storage, install, target);
		Path live = storage.gameDirectory().resolve("mods/remove.jar");
		Files.write(live, bytes);
		Path generatedLive = storage.gameDirectory().resolve(ModpackPathPolicy.generatedBundlePath());
		byte[] generatedBytes = "generated-removable-object".getBytes(StandardCharsets.UTF_8);
		Files.createDirectories(generatedLive.getParent());
		Files.write(generatedLive, generatedBytes);
		String generatedHash = HashUtils.getHash(generatedLive);
		SelectionIntent expected = target.selection().intent();
		GeneratedCopyState generatedCopies = new GeneratedCopyState(target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(expected), generatedHash, generatedBytes.length);
		generatedCopies.write(storage);

		Map<String, InstanceTree.TrackedFile> baseline = Map.of();
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, "mods/remove.jar"), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, "mods/remove.jar"), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, ModpackPathPolicy.generatedBundlePath()), new UpdatePlan.FileState(generatedHash, generatedBytes.length, true));
		ClientConfigJsons.ClientConfigFieldsV3 removalConfig = new ClientConfigJsons.ClientConfigFieldsV3();
		UpdatePlan removal = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(target.flatTarget(), baseline, files, Set.of(), removalConfig));
		assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, "mods/remove.jar", hash, bytes.length, UpdatePlan.PreservationProof.ACTIVE_LEDGER)), PlanRows.preservations(removal));
		assertTrue(removal.operations().stream().anyMatch(operation -> operation.root() == Root.GAME_DIR && operation.relativePath().equals(ModpackPathPolicy.generatedBundlePath())
				&& operation.operation() == OperationType.DELETE && generatedHash.equals(operation.expectedExistingHash())));
		UpdateTransaction transaction = UpdateTransaction.createRemoval(removal, ClientPlatform.LINUX, expected,
				storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(clientConfig(target.manifest().modpackId()), target.flatTarget().ownershipLedger));
		// The removal confirm is a consent moment: wanting the pack gone is recorded before anything moves.
		storage.selections().remove(target.manifest().modpackId());
		ImmutableFiles.deleteIfExists(storage.objectFile(hash));

		assertTrue(commits.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null)) instanceof UpdateCommit.Applied);
		assertFalse(Files.exists(live));
		assertFalse(Files.exists(generatedLive));
		assertTrue(GeneratedCopyState.loadAll(storage).stream().noneMatch(state -> state.modpackId().equals(target.manifest().modpackId()) && state.contentToken().equals(target.packTarget().contentToken())));
		assertTrue(FileIntegrity.matches(storage.objectFile(hash), bytes.length, hash));
		assertFalse(Files.exists(storage.activeDirectory()));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())), "Removal keeps the pack's mirror history; only the explicit forget flow deletes it");
		assertTrue(storage.selections().get(target.manifest().modpackId()).isEmpty());
	}

	@Test
	void deactivationRestoresTheClientAndKeepsPackState() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] bytes = "deactivated-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		String managedPath = "config/empty/deactivate.txt";
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, managedPath, "config", false, hash, bytes.length);
		UpdateCommit commits = UpdateTestFixtures.commits(storage);
		UpdateTestFixtures.commit(storage, UpdateTestFixtures.plan(target, clientConfig(target.manifest().modpackId()),
				List.of(PlanRows.operation(Root.PROJECTION, managedPath, OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, managedPath, true, hash, bytes.length))), target);
		Path live = storage.gameDirectory().resolve(managedPath);
		Files.createDirectories(live.getParent());
		Files.write(live, bytes);
		Path userFile = Files.writeString(storage.gameDirectory().resolve("config/user.txt"), "user-owned", StandardCharsets.UTF_8);
		Path overlay = storage.overlayFile(target.manifest().modpackId(), "config/options.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "player-edit", StandardCharsets.UTF_8);
		Map<String, InstanceTree.TrackedFile> baseline = Map.of();
		SelectionIntent expected = target.selection().intent();
		GeneratedCopyState generatedCopies = new GeneratedCopyState(target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(expected), HashUtils.sha1("generated-bundle"), 1);
		generatedCopies.write(storage);
		Map<UpdatePlan.FileKey, UpdatePlan.FileState> files = Map.of(
				new UpdatePlan.FileKey(Root.PROJECTION, managedPath), new UpdatePlan.FileState(hash, bytes.length, true),
				new UpdatePlan.FileKey(Root.GAME_DIR, managedPath), new UpdatePlan.FileState(hash, bytes.length, true));
		UpdatePlan deactivation = UpdatePlanner.planRemoval(new UpdatePlanner.RemovalInput(target.flatTarget(), baseline, files, Set.of(),
				new ClientConfigJsons.ClientConfigFieldsV3()));

		assertTrue(commits.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(UpdateTransaction.createDeactivation(deactivation, ClientPlatform.LINUX, expected,
				storage.overlayDigest(target.manifest().modpackId()), new PlannedAgainst(clientConfig(target.manifest().modpackId()), target.flatTarget().ownershipLedger))), null)) instanceof UpdateCommit.Applied);

		assertFalse(Files.exists(live));
		assertFalse(Files.exists(live.getParent()));
		assertTrue(Files.isDirectory(userFile.getParent()));
		assertEquals("user-owned", Files.readString(userFile, StandardCharsets.UTF_8));
		assertNull(storage.readActiveState());
		assertTrue(Files.exists(storage.historyJournalFile(target.manifest().modpackId())), "Deactivation keeps the pack's mirror history");
		assertEquals(expected, storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertTrue(GeneratedCopyState.loadAll(storage).stream()
				.anyMatch(state -> state.modpackId().equals(target.manifest().modpackId()) && state.contentToken().equals(target.packTarget().contentToken())
						&& state.selectionDigest().equals(UpdateTransaction.digest(expected))));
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
		assertFalse(StorageConditions.isLockFailure(new DirectoryNotEmptyException("dir"), false));
		assertFalse(StorageConditions.isLockFailure(new NoSuchFileException("missing"), true));
		assertFalse(StorageConditions.isLockFailure(new NoSuchFileException("missing"), false));
		assertFalse(StorageConditions.isLockFailure(new FileAlreadyExistsException("exists"), true));
		assertFalse(StorageConditions.isLockFailure(new NotDirectoryException("file"), true));
		assertFalse(StorageConditions.isLockFailure(new AtomicMoveNotSupportedException("from", "to", null), true));
		assertFalse(StorageConditions.isLockFailure(new FileSystemLoopException("loop"), true));
		assertFalse(StorageConditions.isLockFailure(new NotLinkException("link"), true));
	}

	@Test
	void measuringTheStoreTouchesNoDurableState() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String contentToken = HashUtils.sha1("generation");
		String selectionDigest = HashUtils.sha1("selection");
		Path legacy = storage.legacyGeneratedCopiesFile("abc1234", contentToken, selectionDigest);
		Files.createDirectories(legacy.getParent());
		Files.writeString(legacy, legacyDocument(contentToken, selectionDigest, HashUtils.sha1("nested")), StandardCharsets.UTF_8);

		ClientObjectStore.measure(storage);

		assertTrue(Files.exists(legacy), "A documented read must not migrate the legacy tree out from under its caller");
		assertTrue(GeneratedCopyState.loadAll(storage).isEmpty(), "The legacy tree is imported once, at storage initialization");
		assertTrue(GeneratedCopyState.loadAll(storage).isEmpty());
	}

	@Test
	void twoPacksWrittenInSequenceBothSurviveTheIndex() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		String first = HashUtils.sha1("first-generation");
		String second = HashUtils.sha1("second-generation");
		String nested = HashUtils.sha1("nested");
		// The migration race in miniature: two writers that both read the whole index and write back what they read.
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

	private static ModpackJsons.CompleteModpackContentFields reorganizedFields(String hash, long size) {
		ModpackJsons.CompleteModpackContentFields fields = UpdateTestFixtures.fields("mods/new.jar", "mod", false, hash, size);
		fields.groups.get("main").description = "reorganized";
		return fields;
	}

	private static UpdateTransaction persistedTransaction(ClientStorage storage) throws IOException {
		return new UpdateJournal(storage).read().transaction();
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

	private static void assertVerifiedObjectProjection(Path object, Path projection, long size, String hash) throws Exception {
		assertTrue(FileIntegrity.matches(projection, size, hash));
		if (Files.getFileStore(object).equals(Files.getFileStore(projection))) {
			assertTrue(Files.isSameFile(object, projection));
			assertTrue(ImmutableFiles.isProtected(object));
			assertTrue(ImmutableFiles.isProtected(projection));
		}
	}

	private static SelectedModpackTarget twoFileTarget(ClientStorage storage, String pathA, String pathB, String hashA, long sizeA, String hashB, long sizeB) throws IOException {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of(pathA, file(pathA, hashA, sizeA), pathB, file(pathB, hashB, sizeB));
		fields.groups = Map.of("main", group);
		PackDocument document = TestPacks.document(GroupManifestValidator.validate(fields));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String path, String hash, long size) {
		ModpackJsons.CompleteModpackContentFields.GroupFileFields file = new ModpackJsons.CompleteModpackContentFields.GroupFileFields();
		file.size = String.valueOf(size);
		file.editable = false;
		file.sha1 = hash;
		file.murmur = "0";
		return file;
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

	private static SelectedModpackTarget nextTarget(ClientStorage storage, SelectedModpackTarget parent, String path, String hash, long size, Instant createdAt) throws IOException {
		GroupManifest manifest = GroupManifestValidator.validate(UpdateTestFixtures.fields(path, "mod", false, hash, size));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), createdAt, parent.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent.selection().intent(), parent.selection().intent(), ClientPlatform.LINUX);
	}

	private static ClientConfigJsons.ClientConfigFieldsV3 clientConfig(String modpackId) {
		return new ClientConfigJsons.ClientConfigFieldsV3();
	}
}
