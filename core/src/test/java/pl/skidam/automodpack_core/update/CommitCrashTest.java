package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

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
import pl.skidam.automodpack_core.utils.ForceProfilePin;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Every door into {@link UpdateCommit}: the happy path, generated-copy ownership, recovery from a torn publication, the
 * crash sweep over every durable step and every write on both lanes, and the held/full-disk outcomes that still owe work.
 */
class CommitCrashTest {
	private static final String PACK = "abc1234";
	private static final String MOD = "mods/m.jar";
	private static final String MANAGED = "config/managed.toml";
	private static final String EDITABLE = "config/editable.toml";
	private static final String CONFIG = "config/jeed-client.toml";
	private static final byte[] OLD_JAR = "old jar".getBytes(StandardCharsets.UTF_8);
	private static final byte[] LF = "a = 1\nb = 2\n".getBytes(StandardCharsets.UTF_8);
	private static final byte[] CRLF = "a = 1\r\nb = 2\r\n".getBytes(StandardCharsets.UTF_8);

	@TempDir
	Path temporaryDirectory;

	private static final class Crash extends Error {}

	// ---- immutable projection, ownership, metadata-only advances ----

	@Test
	void commitsAnImmutableProjectionFromCas() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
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
		assertEquals(target.selection().intent(), storage.selections().get(target.manifest().modpackId()).orElseThrow());
		assertEquals(target.manifest().modpackId(), storage.activeModpackId());
		assertFalse(Files.exists(storage.automodpackDirectory().resolve("modpacks")));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void aMetadataOnlyPolicyAdvanceCommitsAgainstTheInstalledGeneration() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(installed, "mods/new.jar", bytes), installed));

		// The server reorganized the policy without touching the served bytes: same content token, new policy document.
		GroupManifest reorganized = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advanced = PackDocument.create(reorganized, TestPacks.policySha1(reorganized), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(advanced, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		assertEquals(installed.packTarget().contentToken(), target.packTarget().contentToken());
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(), List.of(), List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertNotEquals(installed.document().policySha1(), target.document().policySha1());
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void aPolicyOnlyAdvanceRecoversFromALaggingMirror() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("projection-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget installed = UpdateTestFixtures.target(storage, "mods/new.jar", "mod", false, hash, bytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(installed, "mods/new.jar", bytes), installed));

		GroupManifest advanced = GroupManifestValidator.validate(reorganizedFields(hash, bytes.length));
		PackDocument advancedDocument = PackDocument.create(advanced, TestPacks.policySha1(advanced), TestPacks.CREATED, null);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(advancedDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(), List.of(), List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, hash, bytes.length)));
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
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash, rootBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash, nestedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(), List.of(generated), ChangeSet.empty());

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		GeneratedCopyState state = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(target.selection().intent()));
		assertEquals(nestedHash, state.bundleSha1());
		assertEquals(nestedBytes.length, state.bundleSize());
		assertTrue(FileIntegrity.matches(storage.modsDirectory().resolve("nested.jar"), nestedBytes.length, nestedHash));
	}

	@Test
	void persistsGeneratedCopyOwnershipBeforeTheFirstLiveMutation() throws Exception {
		ClientStorage storage = storage();
		byte[] rootBytes = bytes("root-object");
		byte[] nestedBytes = bytes("nested-object");
		String rootHash = store(storage, rootBytes);
		String nestedHash = store(storage, nestedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/root.jar", "mod", false, rootHash, rootBytes.length);
		UpdatePlan.NestedCopy generated = new UpdatePlan.NestedCopy("mods/nested.jar", nestedHash, nestedBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "mods/root.jar", OperationType.INSTALL_OBJECT, rootHash, rootBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "mods/nested.jar", OperationType.INSTALL_OBJECT, nestedHash, nestedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/root.jar", true, rootHash, rootBytes.length),
						PlanRows.projected(Root.GAME_DIR, "mods/nested.jar", true, nestedHash, nestedBytes.length)),
				clientConfig(), Set.of(UpdatePlan.RestartReason.FIXED_NESTED_MODS), List.of(), List.of(), List.of(), List.of(generated), ChangeSet.empty());
		Files.createDirectories(storage.modsDirectory().resolve("nested.jar"));

		assertInstanceOf(UpdateCommit.ReplanRequired.class, commit(storage, plan, target));
		GeneratedCopyState state = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(),
				UpdateTransaction.digest(target.selection().intent()));
		assertEquals(nestedHash, state.bundleSha1());
		assertEquals(nestedBytes.length, state.bundleSize());
		assertTrue(Files.isDirectory(storage.modsDirectory().resolve("nested.jar")));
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
		ClientStorage storage = storage();
		byte[] bytes = bytes("metadata-only-projection");
		Files.createDirectories(storage.activePath("mods"));
		String hash = HashUtils.getHash(Files.write(storage.activePath("mods/existing.jar"), bytes));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(), List.of(),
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
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/existing.jar", "mod", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, clientConfig(), List.of(), List.of(PlanRows.projected(Root.PROJECTION, "mods/existing.jar", true, hash, bytes.length)));

		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/existing.jar"), bytes.length, hash));
		assertFalse(Files.exists(stray));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	@Test
	void everyProjectionChangeMovesTheTreeDigestAndIsAScannedChangeOnceADirectoryScanTookIt() throws Exception {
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
		assertTrue(commit(storage, installedPlan, installed) instanceof UpdateCommit.Applied applied && !applied.scannedFilesChanged());
		String installedDigest = ProjectionMarker.read(storage).treeDigest();
		assertNotNull(installedDigest);

		try {
			ProjectionAvailability.loadableModsDirectory(storage.gameDirectory());
			SelectedModpackTarget next = nextTarget(storage, installed, "mods/keep.jar", keepHash, keepBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
			UpdatePlan update = UpdateTestFixtures.plan(next, clientConfig(), List.of(PlanRows.operation(Root.PROJECTION, "mods/gone.jar", OperationType.DELETE, null, -1, goneHash)),
					List.of(PlanRows.projected(Root.PROJECTION, "mods/gone.jar", false, null, -1), PlanRows.projected(Root.PROJECTION, "mods/keep.jar", true, keepHash, keepBytes.length)));
			UpdateCommit.Applied applied = assertInstanceOf(UpdateCommit.Applied.class, commit(storage, update, next));
			assertTrue(applied.scannedChanges().contains(UpdateCommit.PROJECTION_SCANNED_CHANGE));
			assertNotEquals(installedDigest, ProjectionMarker.read(storage).treeDigest());
			assertFalse(ProjectionMarker.read(storage).dirty());
		} finally {
			ProjectionAvailability.forget(storage.gameDirectory());
		}
	}

	@Test
	void recoveryRebuildsAPartialProjectionSwapFromCas() throws Exception {
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("old-projection");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(oldTarget, "mods/old.jar", oldBytes), oldTarget));

		byte[] newBytes = bytes("new-projection");
		String newHash = store(storage, newBytes);
		GroupManifest newManifest = GroupManifestValidator.validate(UpdateTestFixtures.fields("mods/new.jar", "mod", false, newHash, newBytes.length));
		PackDocument newRecord = PackDocument.create(newManifest, TestPacks.policySha1(newManifest), Instant.parse("2026-01-02T00:00:00Z"), oldTarget.document().ownershipLedger());
		SelectionIntent intent = oldTarget.selection().intent();
		TestPacks.stageGeneration(storage, newRecord);
		SelectedModpackTarget newTarget = SelectedModpackTarget.prepare(newRecord, intent, intent, ClientPlatform.LINUX);
		UpdatePlan newPlan = projectionPlan(newTarget, "mods/new.jar", newBytes);
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, newPlan, newTarget));
		Files.move(storage.activeDirectory(), storage.legacyBackupDirectory());
		Files.createDirectories(storage.activeDirectory().resolve("mods"));
		Files.writeString(storage.activePath("mods/partial.jar"), "partial", StandardCharsets.UTF_8);

		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertTrue(FileIntegrity.matches(storage.activePath("mods/new.jar"), newBytes.length, newHash));
		assertFalse(Files.exists(storage.activePath("mods/partial.jar")));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void retiringAJournalMidSwapPutsTheOnlyProjectionBack() throws Exception {
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("old-projection");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(oldTarget, "mods/old.jar", oldBytes), oldTarget));

		byte[] newBytes = bytes("new-projection");
		String newHash = store(storage, newBytes);
		SelectedModpackTarget newTarget = nextTarget(storage, oldTarget, "mods/new.jar", newHash, newBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, projectionPlan(newTarget, "mods/new.jar", newBytes), newTarget));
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
		ClientStorage storage = storage();
		byte[] oldBytes = bytes("old-projection");
		String oldHash = store(storage, oldBytes);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, oldHash, oldBytes.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(oldTarget, "mods/old.jar", oldBytes), oldTarget));

		byte[] newBytes = bytes("new-projection");
		String newHash = store(storage, newBytes);
		SelectedModpackTarget newTarget = nextTarget(storage, oldTarget, "mods/new.jar", newHash, newBytes.length, Instant.parse("2026-01-02T00:00:00Z"));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, projectionPlan(newTarget, "mods/new.jar", newBytes), newTarget));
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
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/applied.json", "config", false, hash, bytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(PlanRows.operation(Root.PROJECTION, "config/applied.json", OperationType.INSTALL_OBJECT, hash, bytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/applied.json", OperationType.INSTALL_OBJECT, hash, bytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/applied.json", true, hash, bytes.length), PlanRows.projected(Root.GAME_DIR, "config/applied.json", true, hash, bytes.length)));
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, plan, target));
		assertArrayEquals(bytes, Files.readAllBytes(storage.gameDirectory().resolve("config/applied.json")));
	}

	@Test
	void gameDirectoryDriftRequestsAReplanWithoutOverwritingTheNewBytes() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/replanned.json", "config", false, expectedHash, expectedBytes.length);
		UpdatePlan plan = gamePlan(target, "config/replanned.json", expectedBytes, null);
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		Path live = storage.gameDirectory().resolve("config/replanned.json");
		byte[] newerBytes = bytes("newer-player-file");
		Files.createDirectories(live.getParent());
		Files.write(live, newerBytes);
		new UpdateJournal(storage).write(transaction);

		UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.ReplanRequired.class, execution);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, execution.status());
		assertArrayEquals(newerBytes, Files.readAllBytes(live));
		assertEquals(UpdateTransaction.Phase.PLANNED, new UpdateJournal(storage).read().phase());
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
	}

	@Test
	void aChangedBaselineCaptureRequestsAReplanInsteadOfFailingTheRecovery() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = bytes("expected-cache-content");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/durw/cache.db", "config", false, expectedHash, expectedBytes.length);
		Path live = storage.gameDirectory().resolve("config/durw/cache.db");
		byte[] plannedBytes = bytes("planned-cache-content");
		Files.createDirectories(live.getParent());
		Files.write(live, plannedBytes);
		String plannedHash = HashUtils.sha1(plannedBytes);
		UpdatePlan plan = UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/durw/cache.db", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/durw/cache.db", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, plannedHash)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/durw/cache.db", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/durw/cache.db", true, expectedHash, expectedBytes.length)),
				clientConfig(), Set.of(), List.of(), List.of(PlanRows.baseline(Root.GAME_DIR, "config/durw/cache.db", plannedHash, plannedBytes.length, false)), List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		byte[] rewrittenBytes = bytes("rewritten-by-the-running-mod");
		Files.write(live, rewrittenBytes);

		UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.ReplanRequired.class, execution);
		assertArrayEquals(rewrittenBytes, Files.readAllBytes(live));
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		assertTrue(Files.exists(storage.transactionFile()));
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
		SelectedModpackTarget target = twoFileTarget(storage, "config/first.properties", "config/later.properties", configHash, configBytes.length, newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(liveConfig.getParent());
		Files.write(liveConfig, configBytes);
		Files.write(livePack, oldPack);
		UpdatePlan plan = twoFilePlan(target, configHash, configBytes, newPackHash, newPack, oldPackHash, configBytes);
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));

		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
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
		SelectedModpackTarget target = twoFileTarget(storage, "config/first.properties", "config/later.properties", configHash, configBytes.length, newPackHash, newPack.length);
		Path liveConfig = storage.gameDirectory().resolve("config/first.properties");
		Path livePack = storage.gameDirectory().resolve("config/later.properties");
		Files.createDirectories(livePack.getParent());
		Files.write(livePack, oldPack);
		UpdatePlan plan = twoFilePlan(target, configHash, configBytes, newPackHash, newPack, oldPackHash, null);

		try (FileChannel ignored = FileChannel.open(livePack, StandardOpenOption.READ, StandardOpenOption.WRITE, noShareDelete)) {
			UpdateCommit.Outcome deferred = commit(storage, plan, target);
			assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, deferred.status(), () -> "share-locked later file was " + deferred);
			assertArrayEquals(configBytes, Files.readAllBytes(liveConfig));
			assertArrayEquals(oldPack, Files.readAllBytes(livePack));
		}
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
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
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/locked.bin", "config", false, expectedHash, expectedBytes.length);
		Path live = storage.gameDirectory().resolve("config/locked.bin");
		Files.createDirectories(live.getParent());
		Files.write(live, plannedBytes);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(PlanRows.operation(Root.PROJECTION, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/locked.bin", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, plannedHash)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/locked.bin", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/locked.bin", true, expectedHash, expectedBytes.length)),
				clientConfig(), Set.of(), List.of(), List.of(PlanRows.baseline(Root.GAME_DIR, "config/locked.bin", plannedHash, plannedBytes.length, false)), List.of(), List.of(), ChangeSet.empty());
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		Set<PosixFilePermission> previous = Files.getPosixFilePermissions(live);
		Files.setPosixFilePermissions(live, Set.of());
		try {
			try (var ignored = Files.newByteChannel(live, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
				Assumptions.assumeTrue(false, "this uid can still read a mode-000 file");
			} catch (AccessDeniedException expected) {
			}
			try {
				UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Recover(null));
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
		ClientStorage storage = storage();
		byte[] earlyBytes = bytes("early-game-file");
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = bytes("newer-player-file");
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);

		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdateCommit.Outcome first = commit(storage, interruptedPlan, target);
		assertInstanceOf(UpdateCommit.ReplanRequired.class, first);
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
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
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = bytes("newer-player-file");
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);
		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdatePlan rebuiltPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, playerHash);

		UpdatePlan applied = commits(storage).commit(() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
				cause -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, rebuiltPlan, target)));
		assertEquals(rebuiltPlan, applied);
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
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		Files.write(drifted, bytes("newer-player-file"));
		UpdatePlan interruptedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);

		assertThrows(UpdateReplanRequiredException.class, () -> commits(storage).commit(
				() -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target)),
				cause -> UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, interruptedPlan, target))));
		assertEquals(UpdateTransaction.Status.REPLAN_REQUIRED, persistedTransaction(storage).resultStatus);
		assertTrue(Files.exists(storage.transactionFile()));
	}

	@Test
	void aRefusingRecoveryRebuildIsTerminalWithoutASecondRebuild() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = bytes("refused-rebuild-object");
		String hash = store(storage, bytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/refused.jar", "mod", false, hash, bytes.length);
		UpdateTransaction pending = UpdateTestFixtures.createTransaction(storage, projectionPlan(target, "mods/refused.jar", bytes), target);
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(pending.expectedClientConfig);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(pending);
		AtomicInteger rebuilds = new AtomicInteger();

		UpdateCommit.Outcome outcome = commits(storage).run(new UpdateCommit.Recover(cause -> {
			rebuilds.incrementAndGet();
			throw new UpdateReplanRequiredException(cause.blockedPath(), "Mutable inputs changed the pending update outcome; a new review is required");
		}));
		assertInstanceOf(UpdateCommit.ReplanRequired.class, outcome);
		assertEquals(1, rebuilds.get());
		assertTrue(Files.exists(storage.transactionFile()));
	}

	@Test
	void theRecoveryDoorRebuildsAtTheDriftTriggerAndOncePastTheRebuild() throws Exception {
		ClientStorage storage = storage();
		byte[] earlyBytes = bytes("early-game-file");
		String earlyHash = store(storage, earlyBytes);
		byte[] expectedBytes = bytes("expected-game-file");
		String expectedHash = store(storage, expectedBytes);
		SelectedModpackTarget target = twoFileTarget(storage, "config/early.txt", "config/replanned.json", earlyHash, earlyBytes.length, expectedHash, expectedBytes.length);
		Path drifted = storage.gameDirectory().resolve("config/replanned.json");
		Files.createDirectories(drifted.getParent());
		byte[] playerBytes = bytes("newer-player-file");
		Files.write(drifted, playerBytes);
		String playerHash = HashUtils.sha1(playerBytes);
		UpdatePlan pendingPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdatePlan stillDriftedPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, null);
		UpdatePlan settledPlan = retryPlan(target, earlyHash, earlyBytes, expectedHash, expectedBytes, playerHash);
		UpdateTransaction pending = UpdateTestFixtures.createTransaction(storage, pendingPlan, target);
		ClientConfigJsons.ClientConfigFieldsV3 newer = new ClientConfigJsons.ClientConfigFieldsV3(pending.expectedClientConfig);
		newer.playMusic = false;
		TomlConfigs.save(storage.clientConfigFile(), newer, ClientConfigJsons.ClientConfigFieldsV3.class, ClientConfigJsons.ClientConfigFieldsV3::new);
		new UpdateJournal(storage).write(pending);
		AtomicInteger rebuilds = new AtomicInteger();

		UpdateCommit.Outcome outcome = commits(storage).run(new UpdateCommit.Recover(cause -> {
			UpdatePlan plan = rebuilds.incrementAndGet() == 1 ? stillDriftedPlan : settledPlan;
			return UpdateCommit.Built.of(UpdateTestFixtures.createTransaction(storage, plan, target));
		}));
		assertInstanceOf(UpdateCommit.Applied.class, outcome);
		assertEquals(2, rebuilds.get());
		assertArrayEquals(expectedBytes, Files.readAllBytes(drifted));
		assertFalse(Files.exists(storage.transactionFile()));
		assertEquals(target.packTarget().contentToken(), storage.readActiveState().contentToken);
	}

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

	// ---- confinement, overlay tombstones, recorded ledger ----

	@Test
	void aDirectorySwappedAfterARemovalIsRefusedByTheNextOperation() throws Exception {
		ClientStorage storage = storage();
		byte[] shipped = bytes("shipped");
		String shippedHash = store(storage, shipped);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/new.jar", "mods", false, shippedHash, shipped.length);
		byte[] first = bytes("first");
		byte[] second = bytes("second");
		Path config = Files.createDirectories(storage.gameDirectory().resolve("config"));
		Files.write(config.resolve("a.toml"), first);
		Files.write(config.resolve("b.toml"), second);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(
				PlanRows.operation(Root.PROJECTION, "mods/new.jar", OperationType.INSTALL_OBJECT, shippedHash, shipped.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/a.toml", OperationType.DELETE, null, -1, HashUtils.sha1(first)),
				PlanRows.operation(Root.GAME_DIR, "config/b.toml", OperationType.DELETE, null, -1, HashUtils.sha1(second))).stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "mods/new.jar", true, shippedHash, shipped.length), PlanRows.projected(Root.GAME_DIR, "config/a.toml", false, null, -1),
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
		IOException refused = assertThrows(IOException.class,
				() -> new UpdateCommit(storage, swapAfterFirstRemoval).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null)));
		assertTrue(refused.getMessage().contains("contains a symbolic link: " + config), refused.getMessage());
		assertTrue(Files.isSymbolicLink(config));
		assertFalse(Files.exists(outside.resolve("b.toml")));
	}

	@Test
	void aFreshPlanCannotDeleteWhatItNeverObserved() throws Exception {
		ClientStorage storage = storage();
		String kept = store(storage, bytes("kept\n"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/kept.txt", "config", false, kept, bytes("kept\n").length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, sorted(PlanRows.operation(Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept, bytes("kept\n").length, null),
				PlanRows.operation(Root.OVERLAY, "config/example-client.toml", OperationType.DELETE, null, -1, null)),
				finalState(kept, PlanRows.projected(Root.OVERLAY, "config/example-client.toml", false, null, -1)));
		IOException refused = assertThrows(IOException.class, () -> commit(storage, plan, target));
		assertTrue(refused.getMessage().contains("no baseline"), refused.getMessage());
		assertFalse(Files.exists(storage.activeDirectory()));
	}

	@Test
	void theCommitKeepsOnlyTombstonesTheTargetShipsAsEditable() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/kept.txt", "config", true, kept, keptBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, sorted(PlanRows.operation(Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept, keptBytes.length, null)),
				finalState(kept, PlanRows.projected(Root.OVERLAY, "config/kept.txt", false, null, -1)));
		storage.writeOverlayState(PACK, Set.of("config/stale.toml", "config/kept.txt"));
		new UpdateJournal(storage).write(UpdateTestFixtures.createTransaction(storage, plan, target));
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertEquals(List.of("config/kept.txt"), storage.readOverlayState(PACK).deletedPaths);
		assertFalse(Files.exists(storage.gamePath("config/kept.txt")));
	}

	@Test
	void aPublishedReplayDoesNotCompareTombstonesThePlanItselfRewrites() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/kept.txt", "config", false, kept, keptBytes.length);
		storage.writeOverlayState(PACK, Set.of("config/example-client.toml"));
		UpdatePlan plan = UpdateTestFixtures.plan(target, sorted(PlanRows.operation(Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept, keptBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, "config/kept.txt", true, kept, keptBytes.length)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		new UpdateJournal(storage).write(transaction);
		new UpdateJournal(storage).advance(transaction, UpdateTransaction.Phase.PROJECTED);
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a published replay must not rebuild: " + cause.message());
		})));
		assertTrue(storage.readOverlayState(PACK).deletedPaths.isEmpty());
	}

	@Test
	void aJournalSentBackForAReplanBeforeItsFirstWriteSeesALaterOverlayEdit() throws Exception {
		ClientStorage storage = storage();
		byte[] keptBytes = bytes("kept\n");
		String kept = store(storage, keptBytes);
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "config/kept.txt", "config", true, kept, keptBytes.length);
		UpdatePlan plan = UpdateTestFixtures.plan(target, sorted(PlanRows.operation(Root.PROJECTION, "config/kept.txt", OperationType.INSTALL_OBJECT, kept, keptBytes.length, null)), finalState(kept));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		transaction.resultStatus = UpdateTransaction.Status.REPLAN_REQUIRED;
		new UpdateJournal(storage).write(transaction);
		byte[] edit = bytes("player edit\n");
		Path overlay = storage.overlayFile(PACK, "config/kept.txt");
		Files.createDirectories(overlay.getParent());
		Files.write(overlay, edit);
		assertInstanceOf(UpdateCommit.ReplanRequired.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(edit, Files.readAllBytes(overlay));
	}

	@Test
	void aPublicationStartedPendingGenerationProvesTheReplacementPlansLedgerCleanup() throws Exception {
		ClientStorage storage = storage();
		StagedReplacement replacement = stagedReplacement(storage);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, replacement.plan(), replacement.target()));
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
		UpdateCommit.Outcome execution = commits(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(replacement.transaction(), replacement.target()), null));
		assertInstanceOf(UpdateCommit.Applied.class, execution);
		assertLedgerCleanupApplied(storage, replacement);
		assertEquals(replacement.target().packTarget().contentToken(), storage.readActiveState().contentToken);
	}

	// ---- held projections, full disks, stacked actions ----

	@Test
	void aHeldProjectionFinishesAtTheNextBootWithoutReplanningAModsRewrite() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit inGame = HeldFiles.inGame(fixture.storage, path -> path.equals(fixture.storage.activePath("mods/old.jar")));
		UpdateCommit.Outcome deferred = inGame.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null));
		assertInstanceOf(UpdateCommit.Deferred.class, deferred, String.valueOf(deferred));
		assertArrayEquals(LF, Files.readAllBytes(fixture.storage.gamePath(CONFIG)));
		UpdateJournal.Cursor owed = new UpdateJournal(fixture.storage).read();
		assertTrue(owed.transaction().plan().operations().stream().allMatch(operation -> operation.root() == Root.PROJECTION));
		write(fixture.storage.gamePath(CONFIG), CRLF);
		assertInstanceOf(UpdateCommit.Applied.class, commits(fixture.storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		})));
		assertArrayEquals(CRLF, Files.readAllBytes(fixture.storage.gamePath(CONFIG)));
		assertArrayEquals(LF, Files.readAllBytes(fixture.storage.activePath(CONFIG)));
		assertEquals(fixture.target.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);
		assertInstanceOf(UpdateCommit.Idle.class, commits(fixture.storage).run(new UpdateCommit.Recover(null)));
	}

	@Test
	void aFullDiskInAnyLanguageFailsInsteadOfDeferring() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit full = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(fixture.storage.activePath("mods/old.jar"))) throw new FileSystemException(target.toString(), null, "Brak miejsca na urządzeniu");
			}
		});
		StorageConditions.Stores real = StorageConditions.stores;
		try {
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 4096);
			UpdateExecutionException failure = assertThrows(UpdateExecutionException.class, () -> full.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
			assertTrue(failure.getMessage().contains("the disk is full"), failure.getMessage());
		} finally {
			StorageConditions.stores = real;
		}
		assertEquals(UpdateTransaction.Status.FAILED, new UpdateJournal(fixture.storage).read().transaction().resultStatus);
	}

	@Test
	void aFullDiskFailsWithItsReasonInsteadOfDeferring() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit full = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.equals(fixture.storage.activePath("mods/old.jar"))) throw new FileSystemException(target.toString(), null, "No space left on device");
			}
		});
		UpdateExecutionException failure = assertThrows(UpdateExecutionException.class, () -> full.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
		assertTrue(failure.getMessage().contains("the disk is full"), failure.getMessage());
		UpdateTransaction journal = new UpdateJournal(fixture.storage).read().transaction();
		assertEquals(UpdateTransaction.Status.FAILED, journal.resultStatus);
		assertTrue(journal.resultMessage.contains("the disk is full"), journal.resultMessage);
	}

	@Test
	void aHeldJarKeepsTheProjectionOwedAndABootGetsTheCompleteOldOne() throws Exception {
		Generation fixture = twoGenerations();
		UpdateCommit inGame = HeldFiles.inGame(fixture.storage, path -> path.equals(fixture.storage.activePath("mods/old.jar")));
		assertInstanceOf(UpdateCommit.Deferred.class, inGame.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null)));
		assertTrue(ProjectionMarker.read(fixture.storage).dirty());
		assertNotNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertNull(ProjectionAvailability.loadableModsDirectory(fixture.storage.gameDirectory()));
		ProjectionAvailability.forget(fixture.storage.gameDirectory());
		assertTrue(Files.exists(fixture.storage.activePath(CONFIG)) && Files.exists(fixture.storage.activePath("mods/old.jar")));
		assertEquals(UpdateTransaction.Phase.PROJECTED, new UpdateJournal(fixture.storage).read().phase());
		assertTrue(PublicationSweep.restoreFallback(fixture.storage));
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertTrue(FileIntegrity.matches(fixture.storage.activePath("mods/old.jar"), OLD_JAR.length, fixture.oldHash));
		assertFalse(Files.exists(fixture.storage.activePath(CONFIG)));
		assertEquals(fixture.oldTarget.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);
		write(fixture.storage.gamePath(CONFIG), CRLF);
		assertInstanceOf(UpdateCommit.Applied.class, commits(fixture.storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		})));
		assertArrayEquals(LF, Files.readAllBytes(fixture.storage.activePath(CONFIG)));
		assertFalse(Files.exists(fixture.storage.activePath("mods/old.jar")));
		assertArrayEquals(CRLF, Files.readAllBytes(fixture.storage.gamePath(CONFIG)));
		assertEquals(fixture.target.packTarget().contentToken(), fixture.storage.readActiveState().contentToken);
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
	}

	@Test
	void retiringAConvergingJournalRestoresTheProjectionItStartedFrom() throws Exception {
		Generation fixture = twoGenerations();
		HeldFiles.inGame(fixture.storage, path -> path.equals(fixture.storage.activePath("mods/old.jar")))
				.run(new UpdateCommit.Fresh(() -> built(fixture.storage, fixture.plan, fixture.target), null));
		assertTrue(ProjectionMarker.read(fixture.storage).dirty());
		assertNotNull(PublicationSweep.retireJournal(fixture.storage));
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertTrue(FileIntegrity.matches(fixture.storage.activePath("mods/old.jar"), OLD_JAR.length, fixture.oldHash));
		assertFalse(Files.exists(fixture.storage.activePath(CONFIG)));
	}

	@ParameterizedTest
	@ValueSource(ints = {2, 3})
	void consecutiveInGameActionsWithAHeldFileConvergeOnTheLatestTargetAtRestart(int actions) throws Exception {
		ClientStorage storage = storage();
		ServerGeneration current = install(storage, 0);
		UpdateCommit inGame = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)));
		byte[] edit = bytes("player edit");
		for (int action = 1; action <= actions; action++) {
			ServerGeneration next = generation(storage, current, action, action == 1 ? action : 1);
			UpdatePlan plan = stackedPlan(storage, current, next);
			UpdateCommit.Outcome outcome = inGame.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null));
			assertInstanceOf(UpdateCommit.Deferred.class, outcome, String.valueOf(outcome));
			assertArrayEquals(bytes(MANAGED, 0), Files.readAllBytes(storage.gamePath(MANAGED)));
			assertArrayEquals(bytes(MOD, 0), Files.readAllBytes(storage.activePath(MOD)));
			UpdateJournal.Cursor owed = new UpdateJournal(storage).read();
			assertEquals(List.of(MANAGED), owed.transaction().plan().operations().stream().filter(operation -> operation.root() != Root.PROJECTION).map(FileEdit::relativePath).toList());
			assertTrue(owed.started());
			assertFalse(owed.published());
			if (action == 1) {
				assertArrayEquals(bytes(EDITABLE, 1), Files.readAllBytes(storage.gamePath(EDITABLE)));
				write(storage.gamePath(EDITABLE), edit);
			}
			current = next;
		}
		UpdateCommit.Outcome restart = commits(storage).run(new UpdateCommit.Recover(cause -> {
			throw new AssertionError("a started journal never replans: " + cause.message());
		}));
		assertInstanceOf(UpdateCommit.Applied.class, restart, String.valueOf(restart));
		assertArrayEquals(bytes(MANAGED, actions), Files.readAllBytes(storage.gamePath(MANAGED)));
		assertArrayEquals(edit, Files.readAllBytes(storage.gamePath(EDITABLE)));
		assertArrayEquals(bytes(MOD, actions), Files.readAllBytes(storage.activePath(MOD)));
		assertEquals(current.target.packTarget().contentToken(), storage.readActiveState().contentToken);
		assertFalse(Files.exists(storage.legacyIncomingDirectory()));
		assertFalse(Files.exists(storage.legacyBackupDirectory()));
		assertInstanceOf(UpdateCommit.Idle.class, commits(storage).run(new UpdateCommit.Recover(null)));
	}

	@ParameterizedTest
	@ValueSource(strings = {MANAGED, EDITABLE})
	void aHeldFileRewrittenBeforeItsWriteLandedStillGetsTheTarget(String held) throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		UpdateCommit inGame = HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(held)));
		assertInstanceOf(UpdateCommit.Deferred.class, inGame.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null)));
		byte[] rewrite = bytes("rewritten while held");
		write(storage.gamePath(held), rewrite);
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(held, 1), Files.readAllBytes(storage.gamePath(held)));
		assertTrue(ClientStateJournal.open(storage).entries().stream().map(ClientStateJournal.Snapshot::tree)
				.anyMatch(tree -> tree.files().stream().anyMatch(file -> file.path().equals(held) && file.sha1().equals(HashUtils.sha1(rewrite)))));
	}

	@Test
	void anActionReplacingAJournalWithAnOwedProjectionConvergesOntoItsOwnTarget() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration first = generation(storage, installed, 1, 1);
		UpdatePlan firstPlan = stackedPlan(storage, installed, first);
		assertInstanceOf(UpdateCommit.Deferred.class, HeldFiles.inGame(storage, path -> path.equals(storage.activePath(MANAGED)))
				.run(new UpdateCommit.Fresh(() -> built(storage, firstPlan, first.target), null)));
		List<ProjectionMarker.Row> fallback = ProjectionMarker.read(storage).fallback();
		assertFalse(fallback.isEmpty());
		ServerGeneration second = generation(storage, first, 2, 2);
		UpdatePlan secondPlan = stackedPlan(storage, first, second);
		assertInstanceOf(UpdateCommit.Deferred.class, HeldFiles.inGame(storage, path -> path.equals(storage.activePath(MANAGED)))
				.run(new UpdateCommit.Fresh(() -> built(storage, secondPlan, second.target), null)));
		assertEquals(fallback, ProjectionMarker.read(storage).fallback());
		assertArrayEquals(bytes(MOD, 2), Files.readAllBytes(storage.activePath(MOD)));
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Recover(null)));
		assertArrayEquals(bytes(MOD, 2), Files.readAllBytes(storage.activePath(MOD)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(storage.activePath(MANAGED)));
		assertArrayEquals(bytes(MANAGED, 2), Files.readAllBytes(storage.gamePath(MANAGED)));
		assertEquals(second.target.packTarget().contentToken(), storage.readActiveState().contentToken);
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
	}

	@Test
	void anOwedJournalSpeaksOnlyTheReleaseCandidateSchema() throws Exception {
		ClientStorage storage = storage();
		ServerGeneration installed = install(storage, 0);
		ServerGeneration next = generation(storage, installed, 1, 1);
		UpdatePlan plan = stackedPlan(storage, installed, next);
		HeldFiles.inGame(storage, path -> path.equals(storage.gamePath(MANAGED)))
				.run(new UpdateCommit.Fresh(() -> built(storage, plan, next.target), null));
		Set<String> written = keys(JsonParser.parseString(documentLine(storage.transactionFile())), "");
		Set<String> released = new TreeSet<>();
		for (String release : List.of("rc.4-deferred-publication.json", "rc.4-tombstone-delete-failed.json", "rc.5-deferred-publication.json", "rc.5-tombstone-delete-failed.json"))
			try (var fixture = CommitCrashTest.class.getResourceAsStream("journals/" + release)) {
				released.addAll(keys(JsonParser.parseString(new String(fixture.readAllBytes(), StandardCharsets.UTF_8)), ""));
			}
		released.addAll(Set.of("planDigest", "resultOperation", "resultPath",
				"expectedClientConfig.auto-prune-storage", "plan.plannedClientConfig.auto-prune-storage",
				"expectedClientConfig.auto-prune-days", "plan.plannedClientConfig.auto-prune-days",
				"targetSelection", "targetSelection.enabled", "targetSelection.disabled", "targetSelection.platform",
				"expectedPriorSelection", "expectedPriorSelection.enabled", "expectedPriorSelection.disabled", "expectedPriorSelection.platform",
				"plan.files", "plan.files[].root", "plan.files[].relativePath", "plan.files[].after", "plan.files[].after.sha1", "plan.files[].after.size",
				"plan.files[].before", "plan.files[].before.sha1", "plan.files[].before.size", "plan.files[].landed"));
		Set<String> unknown = new TreeSet<>(written);
		unknown.removeAll(released);
		assertTrue(unknown.isEmpty(), "unexpected UpdateTransaction keys written: " + unknown);
		UpdateJournal.Cursor owed = new UpdateJournal(storage).read();
		assertTrue(Set.of(UpdateTransaction.Phase.PLANNED, UpdateTransaction.Phase.PREPARING).contains(owed.phase()));
		assertEquals(UpdateTransaction.Status.DEFERRED_LOCKED, owed.transaction().resultStatus);
	}

	// ---- crash sweep: every durable step and every write, sequential and parallel ----

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void aSequentialCrashAtEveryDurableStepReplaysToTheCompleteNewProjection(UpdateCommit.Step step) throws Exception {
		assertCrashAtStep(step, false);
	}

	@ParameterizedTest
	@EnumSource(UpdateCommit.Step.class)
	void aParallelCrashAtEveryDurableStepReplaysToTheCompleteNewProjection(UpdateCommit.Step step) throws Exception {
		assertCrashAtStep(step, true);
	}

	@TestFactory
	Stream<DynamicTest> aCrashBeforeEveryWriteLandsOldOrNewNeverMixed() throws Exception {
		int sequentialWrites = countWrites(temporaryDirectory.resolve("count-sequential"), false);
		int parallelWrites = countWrites(temporaryDirectory.resolve("count-parallel"), true);
		return Stream.concat(
				IntStream.range(0, sequentialWrites).mapToObj(write -> dynamicTest("sequential write " + write, () -> assertCrashAtWrite(write, false))),
				IntStream.range(0, parallelWrites).mapToObj(write -> dynamicTest("parallel write " + write, () -> assertCrashAtWrite(write, true))));
	}

	private void assertCrashAtStep(UpdateCommit.Step step, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			SweepFixture fixture = sweepFixture(temporaryDirectory.resolve(step.name() + "-" + parallel));
			UpdateCommit crashes = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
				@Override
				public void reached(UpdateCommit.Step reached) {
					if (reached == step) throw new Crash();
				}

				@Override
				public boolean parallelSafe() {
					return parallel;
				}
			});
			assertThrows(Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)));
			assertOldOrRefused(fixture);
			assertReplayConverges(fixture);
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private void assertCrashAtWrite(int crashAt, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			SweepFixture fixture = sweepFixture(temporaryDirectory.resolve("write-" + parallel + "-" + crashAt));
			AtomicInteger seen = new AtomicInteger();
			UpdateCommit crashes = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
				@Override
				public void beforeWrite(Path target) {
					if (seen.getAndIncrement() == crashAt) throw new Crash();
				}

				@Override
				public boolean parallelSafe() {
					return parallel;
				}
			});
			assertThrows(Crash.class, () -> crashes.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)), "write " + crashAt + " of " + seen.get());
			// Every generated index is below the counted write total, so it must have been reached. The parallel
			// probe may be called concurrently, so the counter can legitimately pass the index before the throw.
			assertTrue(seen.get() > crashAt, "the sweep never reached write " + crashAt);
			assertOldOrRefused(fixture);
			assertReplayConverges(fixture);
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private static void assertOldOrRefused(SweepFixture fixture) throws Exception {
		boolean loadable = ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).none();
		if (!loadable) {
			assertNotNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
			return;
		}
		assertEquals(sweepTree(fixture.oldGeneration), ProjectionTestFixtures.tree(fixture.storage));
	}

	private static void assertReplayConverges(SweepFixture fixture) throws Exception {
		UpdateCommit.Outcome recovered = UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null));
		assertInstanceOf(UpdateCommit.Applied.class, recovered, String.valueOf(recovered));
		assertFalse(ProjectionMarker.read(fixture.storage).dirty());
		assertNull(ProjectionAvailability.stateStanding(fixture.storage.gameDirectory()).reason());
		assertEquals(sweepTree(fixture.newGeneration), ProjectionTestFixtures.tree(fixture.storage));
		for (String path : List.of("config/one.toml", "config/two.toml"))
			assertEquals(new String(fixture.newGeneration.files.get(path), StandardCharsets.UTF_8), Files.readString(fixture.storage.gamePath(path)));
		assertFalse(Files.exists(fixture.storage.transactionFile()));
		assertInstanceOf(UpdateCommit.Idle.class, UpdateTestFixtures.commits(fixture.storage).run(new UpdateCommit.Recover(null)));
	}

	private int countWrites(Path directory, boolean parallel) throws Exception {
		ForceProfilePin.pinRotational(!parallel);
		try {
			SweepFixture fixture = sweepFixture(directory);
			AtomicInteger seen = new AtomicInteger();
			UpdateCommit counting = new UpdateCommit(fixture.storage, new UpdateCommit.Probe() {
				@Override
				public void beforeWrite(Path target) {
					seen.incrementAndGet();
				}

				@Override
				public boolean parallelSafe() {
					return parallel;
				}
			});
			assertInstanceOf(UpdateCommit.Applied.class, counting.run(new UpdateCommit.Fresh(() -> sweepBuilt(fixture), null)));
			assertEquals(sweepTree(fixture.newGeneration), ProjectionTestFixtures.tree(fixture.storage));
			return seen.get();
		} finally {
			ForceProfilePin.pinRotational(false);
		}
	}

	private static final List<String> SWEEP_MODS = List.of("mods/alpha.jar", "mods/beta.jar", "mods/gamma.jar", "mods/delta.jar", "mods/epsilon.jar");
	private static final List<String> SWEEP_CONFIGS = List.of("config/one.toml", "config/two.toml");

	private record SweepGeneration(SelectedModpackTarget target, Map<String, byte[]> files) {}

	private record SweepFixture(ClientStorage storage, SweepGeneration oldGeneration, UpdatePlan plan, SweepGeneration newGeneration) {}

	private SweepFixture sweepFixture(Path directory) throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(directory);
		SweepGeneration oldGeneration = sweepGeneration(storage, null, 0);
		UpdatePlan oldPlan = sweepPlan(storage, oldGeneration, null);
		assertInstanceOf(UpdateCommit.Applied.class, UpdateTestFixtures.commits(storage).run(new UpdateCommit.Fresh(() -> sweepBuilt(storage, oldPlan, oldGeneration.target), null)));
		SweepGeneration newGeneration = sweepGeneration(storage, oldGeneration, 1);
		return new SweepFixture(storage, oldGeneration, sweepPlan(storage, newGeneration, oldGeneration), newGeneration);
	}

	private static UpdateCommit.Built sweepBuilt(SweepFixture fixture) throws IOException {
		return sweepBuilt(fixture.storage, fixture.plan, fixture.newGeneration.target);
	}

	private static UpdateCommit.Built sweepBuilt(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target) throws IOException {
		return new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target);
	}

	private static Map<String, String> sweepTree(SweepGeneration generation) {
		Map<String, String> tree = new TreeMap<>();
		generation.files.forEach((path, bytes) -> tree.put(path, new String(bytes, StandardCharsets.UTF_8)));
		return tree;
	}

	private static SweepGeneration sweepGeneration(ClientStorage storage, SweepGeneration parent, int version) throws Exception {
		Map<String, byte[]> files = new LinkedHashMap<>();
		for (String path : SWEEP_MODS) files.put(path, bytes(path + " v" + version));
		for (String path : SWEEP_CONFIGS) files.put(path, bytes(path + " v" + version));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Crash sweep";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			String hash = UpdateTestFixtures.store(storage, entry.getValue());
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(entry.getValue().length), false, hash, "0"));
		}
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		SelectionIntent intent = SelectionIntent.ofEnabled(Set.of("main"));
		PackDocument document = parent == null
				? TestPacks.document(manifest)
				: PackDocument.create(manifest, TestPacks.policySha1(manifest), Instant.parse("2026-01-01T00:00:00Z").plusSeconds(version), parent.target.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return new SweepGeneration(SelectedModpackTarget.prepare(document, parent == null ? null : intent, intent, ClientPlatform.LINUX), files);
	}

	private static UpdatePlan sweepPlan(ClientStorage storage, SweepGeneration generation, SweepGeneration previous) throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> finalState = new ArrayList<>();
		for (var entry : generation.files.entrySet()) {
			String path = entry.getKey();
			byte[] content = entry.getValue();
			String hash = HashUtils.sha1(content);
			long size = content.length;
			finalState.add(PlanRows.projected(Root.PROJECTION, path, true, hash, size));
			if (previous == null || !Arrays.equals(previous.files.get(path), content)) operations.add(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, size, null));
			if (!SWEEP_CONFIGS.contains(path)) continue;
			finalState.add(PlanRows.projected(Root.GAME_DIR, path, true, hash, size));
			Path live = storage.gamePath(path);
			byte[] observed = Files.exists(live) ? Files.readAllBytes(live) : null;
			if (observed != null && Arrays.equals(observed, content)) continue;
			operations.add(PlanRows.operation(Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, size, observed == null ? null : HashUtils.sha1(observed)));
		}
		operations.sort(FileEdit.ORDER);
		finalState.sort(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return UpdateTestFixtures.plan(generation.target, operations, finalState);
	}

	// ---- release-candidate journal fixtures and small generators ----

	private record Generation(ClientStorage storage, SelectedModpackTarget oldTarget, String oldHash, SelectedModpackTarget target, UpdatePlan plan) {}

	private Generation twoGenerations() throws Exception {
		ClientStorage storage = storage();
		String old = UpdateTestFixtures.store(storage, OLD_JAR);
		SelectedModpackTarget oldTarget = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, old, OLD_JAR.length);
		assertInstanceOf(UpdateCommit.Applied.class, commit(storage, projectionPlan(oldTarget, "mods/old.jar", OLD_JAR), oldTarget));
		String lf = UpdateTestFixtures.store(storage, LF);
		var manifest = GroupManifestValidator.validate(UpdateTestFixtures.fields(CONFIG, "config", true, lf, LF.length));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, oldTarget.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(document, SelectionIntent.ofEnabled(Set.of("main")), SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(PlanRows.operation(Root.PROJECTION, CONFIG, OperationType.INSTALL_OBJECT, lf, LF.length, null),
				PlanRows.operation(Root.PROJECTION, "mods/old.jar", OperationType.DELETE, null, -1, old), PlanRows.operation(Root.GAME_DIR, CONFIG, OperationType.INSTALL_OBJECT, lf, LF.length, HashUtils.sha1(CRLF)))
				.stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, CONFIG, true, lf, LF.length), PlanRows.projected(Root.PROJECTION, "mods/old.jar", false, null, -1),
						PlanRows.projected(Root.GAME_DIR, CONFIG, true, lf, LF.length)).stream().sorted(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath)).toList());
		write(storage.gamePath(CONFIG), CRLF);
		return new Generation(storage, oldTarget, old, target, plan);
	}

	// ---- helpers ----

	private static final byte[] KEPT_BYTES = "kept\n".getBytes(StandardCharsets.UTF_8);

	private ClientStorage storage() throws Exception {
		return UpdateTestFixtures.storage(temporaryDirectory);
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	private static UpdatePlan projectionPlan(SelectedModpackTarget target, String path, byte[] content) throws Exception {
		String hash = HashUtils.sha1(content);
		return UpdateTestFixtures.plan(target, List.of(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, path, true, hash, content.length)));
	}

	private static UpdatePlan gamePlan(SelectedModpackTarget target, String path, byte[] content, String expectedExisting) throws Exception {
		String hash = HashUtils.sha1(content);
		return UpdateTestFixtures.plan(target, List.of(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, content.length, null),
				PlanRows.operation(Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, content.length, expectedExisting)),
				List.of(PlanRows.projected(Root.PROJECTION, path, true, hash, content.length), PlanRows.projected(Root.GAME_DIR, path, true, hash, content.length)));
	}

	private static UpdatePlan twoFilePlan(SelectedModpackTarget target, String configHash, byte[] configBytes, String laterHash, byte[] laterBytes, String oldLaterHash, byte[] liveConfig) {
		return UpdateTestFixtures.plan(target.manifest().modpackId(), target.packTarget(), List.of(
				PlanRows.operation(Root.PROJECTION, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.PROJECTION, "config/later.properties", OperationType.INSTALL_OBJECT, laterHash, laterBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/first.properties", OperationType.INSTALL_OBJECT, configHash, configBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/later.properties", OperationType.INSTALL_OBJECT, laterHash, laterBytes.length, oldLaterHash)).stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/later.properties", true, laterHash, laterBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/first.properties", true, configHash, configBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/later.properties", true, laterHash, laterBytes.length)),
				clientConfig(), Set.of(UpdatePlan.RestartReason.SELECTED_MODPACK), List.of(),
				List.of(PlanRows.baseline(Root.GAME_DIR, "config/first.properties", "", -1, true),
						PlanRows.baseline(Root.GAME_DIR, "config/later.properties", oldLaterHash, laterBytes.length, false)),
				List.of(), List.of(), ChangeSet.empty());
	}

	private static UpdatePlan retryPlan(SelectedModpackTarget target, String earlyHash, byte[] earlyBytes, String expectedHash, byte[] expectedBytes, String playerHash) {
		return UpdateTestFixtures.plan(target, clientConfig(), List.of(
				PlanRows.operation(Root.GAME_DIR, "config/early.txt", OperationType.INSTALL_OBJECT, earlyHash, earlyBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, playerHash),
				PlanRows.operation(Root.PROJECTION, "config/replanned.json", OperationType.INSTALL_OBJECT, expectedHash, expectedBytes.length, null)).stream().sorted(FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(Root.PROJECTION, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.PROJECTION, "config/replanned.json", true, expectedHash, expectedBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/early.txt", true, earlyHash, earlyBytes.length),
						PlanRows.projected(Root.GAME_DIR, "config/replanned.json", true, expectedHash, expectedBytes.length)));
	}

	private record StagedReplacement(UpdatePlan plan, UpdateTransaction transaction, SelectedModpackTarget target, String preservedPath, String preservedHash, long preservedSize) {}

	private static StagedReplacement stagedReplacement(ClientStorage storage) throws Exception {
		byte[] stagedBytes = bytes("staged-generation");
		String stagedHash = store(storage, stagedBytes);
		String preservedPath = "config/old.json";
		SelectedModpackTarget stagedTarget = UpdateTestFixtures.target(storage, preservedPath, "config", false, stagedHash, stagedBytes.length);
		UpdateTransaction staged = UpdateTestFixtures.createTransaction(storage, UpdateTestFixtures.plan(stagedTarget, List.of(
				PlanRows.operation(Root.PROJECTION, preservedPath, OperationType.INSTALL_OBJECT, stagedHash, stagedBytes.length, null),
				PlanRows.operation(Root.GAME_DIR, preservedPath, OperationType.INSTALL_OBJECT, stagedHash, stagedBytes.length, null)),
				List.of(PlanRows.projected(Root.PROJECTION, preservedPath, true, stagedHash, stagedBytes.length),
						PlanRows.projected(Root.GAME_DIR, preservedPath, true, stagedHash, stagedBytes.length))),
				stagedTarget);
		UpdateJournal journal = new UpdateJournal(storage);
		journal.write(staged);
		journal.advance(staged, UpdateTransaction.Phase.PROJECTED);
		Files.createDirectories(storage.gameDirectory().resolve("config"));
		Files.write(storage.gameDirectory().resolve(preservedPath), stagedBytes);

		byte[] targetBytes = bytes("target-generation");
		String targetHash = store(storage, targetBytes);
		ModpackJsons.CompleteModpackContentFields targetFields = UpdateTestFixtures.fields("config/new.json", "config", false, targetHash, targetBytes.length);
		targetFields.modpackId = "def5678";
		PackDocument targetDocument = TestPacks.document(GroupManifestValidator.validate(targetFields));
		TestPacks.stageGeneration(storage, targetDocument);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(targetDocument, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		ModpackJsons.ModpackContentFields installed = UpdateTestFixtures.installed(storage);
		UpdatePlan replacement = UpdatePlanner.plan(new UpdatePlanner.Input(installed, target.flatTarget(),
				Map.of(new UpdatePlan.FileKey(Root.GAME_DIR, preservedPath), new UpdatePlan.FileState(stagedHash, stagedBytes.length, true)), Set.of(), List.of(), List.of(), List.of(), List.of(),
				new UpdatePlanner.SelectionContext(installed.modpackId, installed), clientConfig()));
		assertEquals(List.of(PlanRows.preservation(Root.GAME_DIR, preservedPath, stagedHash, stagedBytes.length, UpdatePlan.PreservationProof.ACTIVE_LEDGER)), PlanRows.preservations(replacement));
		return new StagedReplacement(replacement, UpdateTestFixtures.createTransaction(storage, replacement, target, installed.ownershipLedger), target, preservedPath, stagedHash, stagedBytes.length);
	}

	private static void assertLedgerCleanupApplied(ClientStorage storage, StagedReplacement replacement) throws Exception {
		assertFalse(Files.exists(storage.gameDirectory().resolve(replacement.preservedPath())));
		assertTrue(FileIntegrity.matches(storage.objectFile(replacement.preservedHash()), replacement.preservedSize(), replacement.preservedHash()));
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

	private static UpdateCommit.Outcome commit(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target) throws IOException {
		return commits(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target), null));
	}

	private static UpdateCommit.Outcome commit(ClientStorage storage, UpdateTransaction transaction, SelectedModpackTarget target) throws IOException {
		return commits(storage).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null));
	}

	private static UpdateCommit commits(ClientStorage storage) {
		return new UpdateCommit(storage);
	}

	private static ClientConfigJsons.ClientConfigFieldsV3 clientConfig() {
		return new ClientConfigJsons.ClientConfigFieldsV3();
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

	private static SelectedModpackTarget twoFileTarget(ClientStorage storage, String pathA, String pathB, String hashA, long sizeA, String hashB, long sizeB) throws IOException {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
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

	private static SelectedModpackTarget nextTarget(ClientStorage storage, SelectedModpackTarget parent, String path, String hash, long size, Instant createdAt) throws IOException {
		GroupManifest manifest = GroupManifestValidator.validate(UpdateTestFixtures.fields(path, "mod", false, hash, size));
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), createdAt, parent.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(document, parent.selection().intent(), parent.selection().intent(), ClientPlatform.LINUX);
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

	private static String documentLine(Path journal) throws IOException {
		return Files.readString(journal, StandardCharsets.UTF_8).split("\n", 2)[0];
	}

	private static Set<String> keys(JsonElement element, String prefix) {
		Set<String> keys = new TreeSet<>();
		if (element.isJsonObject()) {
			for (var entry : element.getAsJsonObject().entrySet()) {
				String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
				keys.add(key);
				keys.addAll(keys(entry.getValue(), key));
			}
		} else if (element.isJsonArray()) {
			for (JsonElement item : element.getAsJsonArray()) keys.addAll(keys(item, prefix + "[]"));
		}
		return keys;
	}

	private static List<FileEdit> sorted(FileEdit... operations) {
		return Arrays.stream(operations).sorted(FileEdit.ORDER).toList();
	}

	private static List<FileEdit> finalState(String kept, FileEdit... others) {
		List<FileEdit> rows = new ArrayList<>(List.of(PlanRows.projected(Root.PROJECTION, "config/kept.txt", true, kept, KEPT_BYTES.length)));
		rows.addAll(List.of(others));
		rows.sort(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return rows;
	}

	private static void write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		Files.write(path, bytes);
	}

	// ---- stacked in-game generation fixture ----

	private record ServerGeneration(SelectedModpackTarget target, Map<String, byte[]> files) {}

	private static byte[] bytes(String path, int version) {
		return (path + " v" + version).getBytes(StandardCharsets.UTF_8);
	}

	private static ServerGeneration install(ClientStorage storage, int version) throws Exception {
		ServerGeneration installed = generation(storage, null, version, version);
		UpdatePlan plan = stackedPlan(storage, null, installed);
		assertInstanceOf(UpdateCommit.Applied.class, commits(storage).run(new UpdateCommit.Fresh(() -> built(storage, plan, installed.target), null)));
		return installed;
	}

	private static ServerGeneration generation(ClientStorage storage, ServerGeneration parent, int version, int editableVersion) throws Exception {
		Map<String, byte[]> files = new LinkedHashMap<>();
		files.put(MOD, bytes(MOD, version));
		files.put(MANAGED, bytes(MANAGED, version));
		files.put(EDITABLE, bytes(EDITABLE, editableVersion));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> groupFiles = new LinkedHashMap<>();
		for (var entry : files.entrySet()) {
			String hash = UpdateTestFixtures.store(storage, entry.getValue());
			groupFiles.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(entry.getValue().length), entry.getKey().equals(EDITABLE), hash, "0"));
		}
		group.files = groupFiles;
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		SelectionIntent main = SelectionIntent.ofEnabled(Set.of("main"));
		PackDocument document = parent == null
				? TestPacks.document(manifest)
				: PackDocument.create(manifest, TestPacks.policySha1(manifest), Instant.parse("2026-01-01T00:00:00Z").plusSeconds(version), parent.target.document().ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return new ServerGeneration(SelectedModpackTarget.prepare(document, parent == null ? null : main, main, ClientPlatform.LINUX), files);
	}

	private static UpdatePlan stackedPlan(ClientStorage storage, ServerGeneration previous, ServerGeneration next) throws Exception {
		List<FileEdit> operations = new ArrayList<>();
		List<FileEdit> finalState = new ArrayList<>();
		for (var entry : next.files.entrySet()) {
			String path = entry.getKey();
			String hash = HashUtils.sha1(entry.getValue());
			long size = entry.getValue().length;
			finalState.add(PlanRows.projected(Root.PROJECTION, path, true, hash, size));
			if (previous == null || !Arrays.equals(previous.files.get(path), entry.getValue()))
				operations.add(PlanRows.operation(Root.PROJECTION, path, OperationType.INSTALL_OBJECT, hash, size, null));
			if (path.startsWith("mods/")) continue;
			finalState.add(PlanRows.projected(Root.GAME_DIR, path, true, hash, size));
			Path live = storage.gamePath(path);
			byte[] observed = Files.exists(live) ? Files.readAllBytes(live) : null;
			boolean shipped = previous != null && Arrays.equals(previous.files.get(path), entry.getValue());
			if (shipped || Arrays.equals(observed, entry.getValue())) continue;
			operations.add(PlanRows.operation(Root.GAME_DIR, path, OperationType.INSTALL_OBJECT, hash, size, observed == null ? null : HashUtils.sha1(observed)));
		}
		operations.sort(FileEdit.ORDER);
		finalState.sort(Comparator.comparing((FileEdit row) -> row.root().ordinal()).thenComparing(FileEdit::relativePath));
		return UpdateTestFixtures.plan(next.target, operations, finalState);
	}

	private static UpdateCommit.Built built(ClientStorage storage, UpdatePlan plan, SelectedModpackTarget target) throws IOException {
		return new UpdateCommit.Built(UpdateTestFixtures.createTransaction(storage, plan, target), target);
	}
}
