package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Immutable projections, generated-copy ownership, and metadata-only generation advances.
 */
class CommitCrashProjectionTest extends CommitCrashFixtures {
	// ---- immutable projection, ownership, metadata-only advances ----

	@Test
	void commitsAnImmutableProjectionFromCas() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = projectionPlan(target, "mods/new.jar", bytes);

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		Path projection = storage.activePath("mods/new.jar");
		assertTrue(FileIntegrity.matches(projection, bytes.length, hash));
		Path object = storage.objectFile(hash);
		if (Files.getFileStore(object).equals(Files.getFileStore(projection))) {
			assertTrue(Files.isSameFile(object, projection));
			assertTrue(ImmutableFiles.isProtected(object));
			assertTrue(ImmutableFiles.isProtected(projection));
		}
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		assertEquals(target.packTarget().contentToken(), active.contentToken);
		assertEquals(target.document().ownershipLedger(), OwnershipLedger.fromFields(active.ownershipLedger));
		assertEquals(
				target.selection().intent(), storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertEquals(target.manifest().modpackId(), storage.activeModpackId());
		assertFalse(Files.exists(storage.automodpackDirectory().resolve("modpacks")));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aMetadataOnlyPolicyAdvanceCommitsAgainstTheInstalledGeneration() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(installed, "mods/new.jar", bytes), installed));

		// The server reorganized the policy without touching the served bytes: same content token, new policy document.
		GroupManifest reorganized = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advanced = PackDocument
				.create(reorganized, TestPacks.policySha1(reorganized), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(advanced, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		assertEquals(installed.packTarget().contentToken(), target.packTarget().contentToken());
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, clientConfig(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertNotEquals(installed.document().policySha1(), target.document().policySha1());
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void aPolicyOnlyAdvanceRecoversFromALaggingMirror() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures
				.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		assertInstanceOf(
				UpdateCommit.Applied.class,
				commit(storage, projectionPlan(installed, "mods/new.jar", bytes), installed));

		GroupManifest advanced = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advancedDocument = PackDocument
				.create(advanced, TestPacks.policySha1(advanced), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(advancedDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, clientConfig(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));

		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void commitsGeneratedCopyOwnershipWithTheGenerationTransaction() throws Exception {
		ClientStorage storage = storage();
		byte[] rootBytes = bytes("root-object");
		byte[] nestedBytes = bytes("nested-object");
		String rootHash = store(storage, rootBytes);
		String nestedHash = store(storage, nestedBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target.manifest().modpackId(), target.packTarget(),
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash,
								rootBytes.length, null),
						PlanRows.operation(
								Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash,
								nestedBytes.length, null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(),
				List.of(generated), ChangeSet.empty());

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertEquals(nestedHash, storage.activeBundle().sha1());
		assertEquals(nestedBytes.length, storage.activeBundle().size());
		assertTrue(
				FileIntegrity.matches(storage.modsDirectory().resolve("nested.jar"), nestedBytes.length, nestedHash));
	}

	@Test
	void aReplannedApplyDoesNotPublishTheGenerationsBundle() throws Exception {
		ClientStorage storage = storage();
		byte[] rootBytes = bytes("root-object");
		byte[] nestedBytes = bytes("nested-object");
		String rootHash = store(storage, rootBytes);
		String nestedHash = store(storage, nestedBytes);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target.manifest().modpackId(), target.packTarget(),
				List.of(
						PlanRows.operation(
								Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash,
								rootBytes.length, null),
						PlanRows.operation(
								Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash,
								nestedBytes.length, null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(),
				List.of(generated), ChangeSet.empty());
		Files.createDirectories(storage.modsDirectory().resolve("nested.jar"));

		assertInstanceOf(UpdateCommit.ReplanRequired.class, commit(storage, plan, target));
		assertNull(storage.activeBundle());
		assertTrue(Files.isDirectory(storage.modsDirectory().resolve("nested.jar")));
	}

	@Test
	void transactionEntriesRoundTripThroughRuntimeGson() {
		String sourceHash = "a".repeat(HashUtils.SHA1_HEX_LENGTH);
		String targetHash = "b".repeat(HashUtils.SHA1_HEX_LENGTH);
		List<Object> values = List.of(
				PlanRows.operation(
						Root.PROJECTION, "mods/example.jar", OperationType.INSTALL_OBJECT, sourceHash, 12, null),
				PlanRows.projected(Root.PROJECTION, "mods/example.jar", true, sourceHash, 12),
				PlanRows.preservation(
						Root.GAME_DIR, "mods/local.jar", sourceHash, 12, UpdatePlan.PreservationProof.PLAYER_CONSENT),
				PlanRows.baseline(Root.PROJECTION, "config/example.json", targetHash, 9, false),
				new UpdatePlan.Conflict("pack123", sourceHash, Set.of("example"), "mods/local.jar", "mods/server.jar"));
		for (Object value : values.subList(0, values.size() - 1)) {
			assertEquals(value, ConfigTools.parse(ConfigTools.GSON.toJson(value), value.getClass()));
		}
		UpdatePlan.Conflict conflict = (UpdatePlan.Conflict) values.get(values.size() - 1);
		UpdatePlan.Conflict parsed = ConfigTools.parse(ConfigTools.GSON.toJson(conflict), UpdatePlan.Conflict.class);
		assertEquals(ConfigTools.GSON.toJson(conflict), ConfigTools.GSON.toJson(parsed));
	}

	@Test
	void metadataOnlyUpdateKeepsProjectionAndDoesNotRequireCasObject() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("metadata-only-projection");
		Files.createDirectories(storage.activePath("mods"));
		String hash = HashUtils.getHash(Files.write(storage.activePath("mods/existing.jar"), bytes));
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, clientConfig(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/existing.jar", true, hash, bytes.length)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/existing.jar"), bytes.length, hash));
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void emptyOperationsRebuildsProjectionWhenAnUnlistedFileIsPresent() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("metadata-only-projection");
		String hash = store(storage, bytes);
		Files.createDirectories(storage.activePath("mods"));
		Files.write(storage.activePath("mods/existing.jar"), bytes);
		Files.createDirectories(storage.activePath("shaderpacks"));
		Path stray = storage.activePath("shaderpacks/ComplementaryReimagined_r5.8.1.zip.txt");
		Files.writeString(stray, "#Mon Aug 24 12:06:20 PDT 2026\nFXAA_STRENGTH=100\n", StandardCharsets.UTF_8);
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, clientConfig(), List.of(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/existing.jar", true, hash, bytes.length)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/existing.jar"), bytes.length, hash));
		assertFalse(Files.exists(stray));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void aProjectionChangeIsAScannedChangeOnceADirectoryScanTookTheOldTree() throws Exception {
		ClientStorage storage = storage();
		byte[] keepBytes = bytes("kept-pack-file");
		String keepHash = store(storage, keepBytes);
		byte[] goneBytes = bytes("removed-pack-file");
		String goneHash = store(storage, goneBytes);
		SelectedModpackTarget installed = twoFileTarget(
				storage, "mods/keep.jar", "mods/gone.jar", keepHash, keepBytes.length, goneHash, goneBytes.length);
		UpdatePlan installedPlan = UpdateTestFixtures.plan(
				installed, clientConfig(),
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
		assertTrue(
				commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied applied
						&& !applied.scannedFilesChanged());

		try {
			ProjectionAvailability.loadableModsDirectory(storage.gameDirectory());
			SelectedModpackTarget next = nextTarget(
					storage, installed, "mods/keep.jar", keepHash, keepBytes.length,
					Instant.parse("2026-01-02T00:00:00Z"));
			UpdatePlan update = UpdateTestFixtures.plan(
					next, clientConfig(),
					List.of(
							PlanRows.operation(
									Root.PROJECTION, "mods/gone.jar", OperationType.DELETE, null, -1, goneHash)),
					List.of(
							PlanRows.projected(Root.PROJECTION, "mods/gone.jar", false, null, -1),
							PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
			UpdateCommit.Applied applied = assertInstanceOf(UpdateCommit.Applied.class, commit(storage, update, next));
			assertTrue(applied.scannedChanges().contains(UpdateCommit.PROJECTION_SCANNED_CHANGE));
			assertFalse(Files.exists(storage.activePath("mods/gone.jar")));
			assertTrue(FileIntegrity.matches(storage.activePath("mods/keep.jar"), keepBytes.length, keepHash));
			assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
		} finally {
			ProjectionAvailability.forget(storage.gameDirectory());
		}
	}

	@Test
	void liveOnlyDriftRepairsGameDirWithoutFlippingActiveDirectory() throws Exception {
		ClientStorage storage = storage();
		byte[] modBytes = bytes("projection-mod");
		String modHash = store(storage, modBytes);
		byte[] cfgBytes = bytes("config-v1");
		String cfgHash = store(storage, cfgBytes);
		SelectedModpackTarget target = twoFileTarget(
				storage, "mods/keep.jar", CONFIG, modHash, modBytes.length, cfgHash, cfgBytes.length);
		UpdatePlan initial = UpdateTestFixtures.plan(
				target, clientConfig(),
				List.of(
						PlanRows.operation(
								Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, cfgHash, cfgBytes.length, null),
						PlanRows.operation(
								Root.PROJECTION, "mods/keep.jar", OperationType.INSTALL_OBJECT, modHash,
								modBytes.length, null),
						PlanRows.operation(
								Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, cfgHash, cfgBytes.length, null)),
				List.of(
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, cfgHash, cfgBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, modHash, modBytes.length),
						PlanRows.projected(Root.PROJECTION, CONFIG, true, cfgHash, cfgBytes.length)));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, initial, target));

		byte[] drifted = bytes("player-broke-managed-config");
		Files.write(storage.gamePath(CONFIG), drifted);
		String driftedHash = HashUtils.sha1(drifted);
		UpdatePlan repairLive = UpdateTestFixtures.plan(
				target, clientConfig(),
				List.of(
						PlanRows.operation(
								Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, cfgHash, cfgBytes.length,
								driftedHash)),
				List.of(
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, cfgHash, cfgBytes.length),
						PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, modHash, modBytes.length),
						PlanRows.projected(Root.PROJECTION, CONFIG, true, cfgHash, cfgBytes.length)));
		UpdateCommit.Outcome outcome = new UpdateCommit(storage, new UpdateCommit.Probe() {
			@Override
			public void beforeFlip(Path activeDirectory) {
				fail("live-only drift must not stage or flip active/");
			}
		}).run(
				new UpdateCommit.Fresh(
						() -> new UpdateCommit.Built(
								UpdateTestFixtures.createTransaction(storage, repairLive, target), target),
						null));
		assertInstanceOf(UpdateCommit.Applied.class, outcome);
		assertTrue(FileIntegrity.matches(storage.gamePath(CONFIG), cfgBytes.length, cfgHash));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/keep.jar"), modBytes.length, modHash));
		assertFalse(StagedProjection.hasPending(storage.gameDirectory()));
	}

	private static ModpackJsons.CompleteModpackContentFields reorganizedFields(String hash, long size) {
		ModpackJsons.CompleteModpackContentFields fields = UpdateTestFixtures
				.fields("mods/new.jar", "mod", false, hash, size);
		fields.groups.get("main").description = "reorganized";
		return fields;
	}
}
