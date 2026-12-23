package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.UpdatePlan.FileKey;
import pl.skidam.automodpack_core.update.UpdatePlan.FileState;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One committed-generation observation: stat-first drift, unknown-name scope, object census, and the full-mode doubts. */
class ClientGenerationDiffTest {
	private static final String MOD = "mods/observed.jar";
	private static final String CONFIG = "config/observed.toml";
	private static final String EDITABLE = "config/editable.toml";

	@TempDir
	Path temporaryDirectory;

	@Test
	void aWarmNoOpJoinHashesZeroUnchangedFiles() throws Exception {
		Fixture fixture = install();
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			warm(fixture);
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertNull(ClientGenerationReconcile.putBackDrift(fixture.storage(), observed));
			assertEquals(ClientGenerationDiff.Verdict.CURRENT, observed.verdict());
			assertEquals(0, FileCache.computedHashCount(), "a warm no-op join reads no unchanged file bytes");
		}
	}

	@Test
	void aTamperedProjectionFileHashesExactlyThatFile() throws Exception {
		Fixture fixture = install();
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			warm(fixture);
			ImmutableFiles.deleteIfExists(fixture.storage().activePath(MOD));
			Files.write(fixture.storage().activePath(MOD), "tampered".getBytes(StandardCharsets.UTF_8));
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, observed.verdict());
			assertTrue(observed.projectionChanged());
			assertTrue(observed.drift().contains(new FileKey(Root.PROJECTION, MOD)));
			assertEquals(1, FileCache.computedHashCount(), "only the changed projection file is read");
		}
	}

	@Test
	void anExtraProjectionNameIsObservedAndAJunkNameIsNot() throws Exception {
		Fixture fixture = install();
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			Files.createDirectories(fixture.storage().activePath("config"));
			Files.writeString(
					fixture.storage().activePath("config/player-extra.toml"), "player", StandardCharsets.UTF_8);
			Files.writeString(fixture.storage().activePath("mods/.DS_Store"), "litter", StandardCharsets.UTF_8);
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, observed.verdict());
			assertNotNull(observed.files().get(new FileKey(Root.PROJECTION, "config/player-extra.toml")));
			assertNull(observed.files().get(new FileKey(Root.PROJECTION, "mods/.DS_Store")));
		}
	}

	@Test
	void unknownModsAndGameDirectoryNamesAreNeverPlannedForDeletion() throws Exception {
		Fixture fixture = install();
		Files.write(fixture.storage().gamePath("mods/player.jar"), "player mod".getBytes(StandardCharsets.UTF_8));
		Files.createDirectories(fixture.storage().gamePath("config"));
		Files.writeString(fixture.storage().gamePath("config/player.toml"), "player", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile());
				var modCache = new ModFileCache(fixture.storage().modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationInventory
					.plan(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			observed = ClientGenerationReconcile.reconcile(fixture.storage(), observed);
			observed = ClientGenerationMods.afterAcquisition(fixture.storage(), observed, request -> {});
			assertNotNull(observed.files().get(new FileKey(Root.GAME_DIR, "mods/player.jar")));
			UpdatePlan plan = UpdatePlanner.plan(observed.plannerInput(ExistingMods.NONE));
			assertFalse(
					plan.operations()
							.stream()
							.anyMatch(
									operation -> operation.root() == Root.GAME_DIR
											&& (operation.relativePath().equals("mods/player.jar")
													|| operation.relativePath().equals("config/player.toml"))));
		}
	}

	@Test
	void theObjectCensusNamesOnlyObjectsWithoutAVerifiedLocalSource() throws Exception {
		Fixture fixture = install();
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile());
				var modCache = new ModFileCache(fixture.storage().modCacheFile())) {
			ImmutableFiles.deleteIfExists(fixture.storage().objectFile(fixture.modHash()));
			ClientGenerationDiff.Result fromProjection = ClientGenerationInventory
					.plan(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertFalse(fromProjection.objects().present().contains(fixture.modHash()));
			assertTrue(fromProjection.objects().missing().isEmpty(), "the active copy is a verified source");
			assertTrue(fromProjection.objects().fetchItems().isEmpty());
			assertTrue(
					fromProjection.objects()
							.sources()
							.get(fixture.modHash())
							.contains(fixture.storage().activePath(MOD)));

			ImmutableFiles.deleteIfExists(fixture.storage().activePath(MOD));
			ClientGenerationDiff.Result withoutSources = ClientGenerationInventory
					.plan(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertTrue(withoutSources.objects().missing().contains(fixture.modHash()));
			assertTrue(withoutSources.objects().fetchItems().stream().anyMatch(item -> item.file.equals(MOD)));
		}
	}

	@Test
	void aSilentResetRecordsItsResultInTheTimeline() throws Exception {
		Fixture fixture = install();
		Files.writeString(fixture.storage().gamePath(CONFIG), "changed outside automodpack", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertInstanceOf(
					UpdateCommit.Applied.class, ClientGenerationReconcile.putBackDrift(fixture.storage(), observed));
		}
		assertEquals("observed config", Files.readString(fixture.storage().gamePath(CONFIG), StandardCharsets.UTF_8));
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(fixture.storage()).entries();
		assertFalse(entries.isEmpty());
		ClientStateJournal.Snapshot last = entries.get(entries.size() - 1);
		assertEquals(ClientStateJournal.Kind.SYNC_BACK, last.kind());
	}

	@Test
	void removalReadsPlayerModsWithoutAModCache() throws Exception {
		Fixture fixture = install();
		Files.write(fixture.storage().gamePath("mods/player.jar"), "player mod".getBytes(StandardCharsets.UTF_8));
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationInventory
					.removal(fixture.storage(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertNotNull(observed.files().get(new FileKey(Root.GAME_DIR, "mods/player.jar")));
			assertEquals(fixture.target().manifest().modpackId(), observed.installed().modpackId);
		}
	}

	@Test
	void editableFilesAreNeverDriftAndTheirEditIsCapturedAsOverlay() throws Exception {
		Fixture fixture = installEditable();
		Files.writeString(fixture.storage().gamePath(EDITABLE), "player edit", StandardCharsets.UTF_8);
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile());
				var modCache = new ModFileCache(fixture.storage().modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationInventory
					.plan(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(ClientGenerationDiff.Verdict.CURRENT, observed.verdict());
			assertFalse(observed.drift().contains(new FileKey(Root.GAME_DIR, EDITABLE)));
			observed = ClientGenerationReconcile.reconcile(fixture.storage(), observed);
			String overlayHash = OverlayRows.edits(fixture.storage(), fixture.target().manifest().modpackId())
					.get(EDITABLE)
					.sha1();
			assertEquals(
					"player edit", Files.readString(fixture.storage().objectFile(overlayHash), StandardCharsets.UTF_8));
		}
	}

	@Test
	void aMissingRuntimeFileDoesNotChangeTheCommittedVerdict() throws Exception {
		Fixture fixture = install();
		Files.deleteIfExists(fixture.storage().runtimeFile());
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(ClientGenerationDiff.Verdict.CURRENT, observed.verdict());
		}
	}

	@Test
	void aNewGenerationTokenOverIdenticalFilesIsStillAnUpdate() {
		byte[] mod = "same mod".getBytes(StandardCharsets.UTF_8);
		String modHash = HashUtils.sha1(mod);
		ModpackJsons.ModpackContentFields target = new ModpackJsons.ModpackContentFields(
				Set.of(new ModpackJsons.ModpackContentFields.ModpackContentItem(MOD, mod.length, false, modHash, "0")));
		target.contentToken = "2".repeat(40);
		FileState observed = new FileState(modHash, mod.length, true);
		Map<FileKey, FileState> files = Map.of(new FileKey(Root.PROJECTION, MOD), observed);
		Map<String, FileState> projection = Map.of(MOD, observed);
		ClientStorageJsons.ClientGenerationStateFields active = new ClientStorageJsons.ClientGenerationStateFields();

		active.contentToken = target.contentToken;
		assertEquals(
				ClientGenerationDiff.Verdict.CURRENT, ClientGenerationDiff.evaluate(active, target, files, projection));
		active.contentToken = "1".repeat(40);
		assertEquals(
				ClientGenerationDiff.Verdict.UPDATE, ClientGenerationDiff.evaluate(active, target, files, projection),
				"the pointer must move to the new generation even when every file already matches");
	}

	@Test
	void noActiveStateIsAnUpdateForTheVerdict() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] mod = "no active mod".getBytes(StandardCharsets.UTF_8);
		String modHash = UpdateTestFixtures.store(storage, mod);
		ModpackJsons.ModpackContentFields flat = new ModpackJsons.ModpackContentFields(
				Set.of(new ModpackJsons.ModpackContentFields.ModpackContentItem(MOD, mod.length, false, modHash, "0")));
		flat.modpackId = "noactiv";
		flat.contentToken = "3".repeat(40);
		SelectedModpackTarget target = target(storage, flat);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ClientGenerationDiff.Result withoutProjection = ClientGenerationVerdict
					.read(storage, target, new ClientConfigJsons.ClientConfigFieldsV3());
			assertNull(withoutProjection.active());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, withoutProjection.verdict());

			Files.createDirectories(storage.activeDirectory());
			ClientGenerationDiff.Result withProjectionDirectory = ClientGenerationVerdict
					.read(storage, target, new ClientConfigJsons.ClientConfigFieldsV3());
			assertNull(withProjectionDirectory.active());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, withProjectionDirectory.verdict());
		}
	}

	@Test
	void aRelocatedSymlinkedModsDirectoryIsScannedDuringPlanning() throws Exception {
		Fixture fixture = install();
		Path relocated = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		Files.writeString(relocated.resolve("player.jar"), "player mod", StandardCharsets.UTF_8);
		Path mods = fixture.storage().modsDirectory();
		Files.delete(mods);
		Files.createSymbolicLink(mods, relocated);
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile());
				var modCache = new ModFileCache(fixture.storage().modCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationInventory
					.plan(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertNotNull(
					observed.files().get(new FileKey(Root.GAME_DIR, "mods/player.jar")),
					"a mods/ directory relocated through a symbolic link is still the loader-visible mod directory");
		}
	}

	@Test
	void aDeletedAdvertisedProjectionFileIsStillAnUpdate() throws Exception {
		Fixture fixture = install();
		assertTrue(ImmutableFiles.deleteIfExists(fixture.storage().activePath(MOD)));
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(ClientGenerationDiff.Verdict.UPDATE, observed.verdict());
			assertTrue(observed.projectionChanged());
		}
	}

	@Test
	void theVerdictInspectsNoModJar() throws Exception {
		Fixture fixture = install();
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			warm(fixture);
			FileCache.resetComputedHashCount();
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertEquals(
					ClientGenerationDiff.ModCensus.EMPTY, observed.mods(),
					"the quick sync verdict builds no mod census");
			assertEquals(0, FileCache.computedHashCount(), "the quick sync verdict inspects no mod jar");
		}
	}

	@Test
	void aPendingJournalIsObservedWithoutChangingTheVerdict() throws Exception {
		Fixture fixture = install();
		UpdatePlan plan = UpdateTestFixtures.plan(
				fixture.target(),
				List.of(
						PlanRows.operation(
								Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, fixture.modHash(),
								fixture.modBytes().length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, MOD, true, fixture.modHash(), fixture.modBytes().length)));
		new UpdateJournal(fixture.storage()).write(
				UpdateTestFixtures.createTransaction(fixture.storage(), plan, fixture.target()),
				UpdateTransaction.Phase.PREPARING);
		try (FileCache cache = new FileCache(fixture.storage().fileCacheFile())) {
			ClientGenerationDiff.Result observed = ClientGenerationVerdict
					.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
			assertNotNull(observed.owed().transactionId());
			assertEquals(ClientGenerationDiff.Verdict.CURRENT, observed.verdict());
		}
	}

	private record Fixture(
			ClientStorage storage,
			SelectedModpackTarget target,
			String modHash,
			byte[] modBytes,
			String configHash) {}

	private Fixture install() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] mod = "observed mod".getBytes(StandardCharsets.UTF_8);
		byte[] config = "observed config".getBytes(StandardCharsets.UTF_8);
		String modHash = UpdateTestFixtures.store(storage, mod);
		String configHash = UpdateTestFixtures.store(storage, config);
		ModpackJsons.ModpackContentFields flat = new ModpackJsons.ModpackContentFields(
				Set.of(
						new ModpackJsons.ModpackContentFields.ModpackContentItem(MOD, mod.length, false, modHash, "0"),
						new ModpackJsons.ModpackContentFields.ModpackContentItem(
								CONFIG, config.length, false, configHash, "0")));
		flat.modpackId = "diffabc";
		flat.contentToken = "1".repeat(40);
		SelectedModpackTarget target = target(storage, flat);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, configHash, config.length, null),
						PlanRows.operation(
								Root.PROJECTION, MOD, OperationType.INSTALL_OBJECT, modHash, mod.length, null),
						PlanRows.operation(
								Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, configHash, config.length, null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, CONFIG, true, configHash, config.length),
						PlanRows.projected(Root.PROJECTION, MOD, true, modHash, mod.length),
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, configHash, config.length)));
		assertTrue(UpdateTestFixtures.commit(storage, plan, target) instanceof UpdateCommit.Applied);
		return new Fixture(storage, target, modHash, mod, configHash);
	}

	private Fixture installEditable() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		byte[] config = "editable config".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, config);
		ModpackJsons.ModpackContentFields flat = new ModpackJsons.ModpackContentFields(
				Set.of(
						new ModpackJsons.ModpackContentFields.ModpackContentItem(
								EDITABLE, config.length, true, hash, "0")));
		flat.modpackId = "editabc";
		flat.contentToken = "2".repeat(40);
		SelectedModpackTarget target = target(storage, flat);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target,
				List.of(
						PlanRows.operation(
								Root.PROJECTION, EDITABLE, OperationType.INSTALL_OBJECT, hash, config.length, null),
						PlanRows.operation(
								Root.GAME_DIR, EDITABLE, OperationType.INSTALL_OBJECT, hash, config.length, null)),
				List.of(
						PlanRows.projected(Root.PROJECTION, EDITABLE, true, hash, config.length),
						PlanRows.projected(Root.GAME_DIR, EDITABLE, true, hash, config.length)));
		assertTrue(UpdateTestFixtures.commit(storage, plan, target) instanceof UpdateCommit.Applied);
		return new Fixture(storage, target, hash, config, hash);
	}

	private static void warm(Fixture fixture) throws Exception {
		ClientGenerationDiff.Result observed = ClientGenerationVerdict
				.read(fixture.storage(), fixture.target(), new ClientConfigJsons.ClientConfigFieldsV3());
		ClientGenerationReconcile.putBackDrift(fixture.storage(), observed);
	}

	private static SelectedModpackTarget target(ClientStorage storage, ModpackJsons.ModpackContentFields flat)
			throws Exception {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = flat.modpackId;
		fields.modpackName = flat.modpackId;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		for (var item : flat.list) {
			files.put(
					item.file, new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(item.size), item.editable, item.sha1, "0"));
		}
		group.files = files;
		fields.groups = Map.of("main", group);
		var manifest = GroupManifestValidator.validate(fields);
		PackDocument document = TestPacks.document(manifest);
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepareDefault(document, ClientPlatform.LINUX);
	}
}
