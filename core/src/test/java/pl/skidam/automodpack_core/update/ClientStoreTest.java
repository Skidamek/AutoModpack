package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.SelectionJsons;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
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
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.VerifiedFileTransfer;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * Every store the update flow keeps: the generation mirror and its head/journal, the content-addressed object store and
 * its cross-instance receipts, the generated-copy index, and detached-pack ownership.
 */
class ClientStoreTest {
	private static final String FIRST_PACK = "abc1234";
	private static final String SECOND_PACK = "def5678";

	@TempDir
	Path temporaryDirectory;

	// ---- generation store ----

	@Test
	void aMutatedReadCannotCorruptTheNextRead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document, SelectionIntent.ofEnabled(Set.of("main")));
		ClientStorageJsons.ClientGenerationStateFields read = storage.readActiveState();
		read.contentToken = "0".repeat(40);
		read.detached = true;
		read.selection.enabled = List.of("tampered");
		read.manifest = null;
		read.ownershipLedger = null;
		ClientStorageJsons.ClientGenerationStateFields next = storage.readActiveState();
		assertEquals(document.contentToken(), next.contentToken);
		assertFalse(next.detached);
		assertNotNull(next.manifest);
		assertEquals(List.of("main"), next.selection.enabled);
		assertEquals(document.contentToken(), new ClientGenerationStore(storage).activeDocument().orElseThrow().contentToken());
	}

	@Test
	void reconstructsTheActiveTargetFromMirrorCasAndActiveState() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		assertTrue(new ClientGenerationStore(storage).activeDocument().isEmpty());
		storage.writeActiveState(document);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(document, target.document());
		assertEquals(SelectionIntent.ofEnabled(Set.of("main")), target.selection().intent());
		assertEquals(document.contentToken(), target.flatTarget().contentToken);
		assertEquals(document.ownershipLedger(), target.document().ownershipLedger());
	}

	@Test
	void aDeactivatedPackOwnsOnlyItsOwnBytes() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		PackDocument document = republished(FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		String fetched = store(storage, "fetched-only");
		TestPacks.stageGeneration(storage, republished(SECOND_PACK, "mods/fetched.jar", fetched, 12, TestPacks.CREATED));
		var owned = new ClientGenerationStore(storage).packOwnedFiles();
		assertTrue(owned.owns("mods/test.jar", hash));
		assertFalse(owned.owns("mods/test.jar", HashUtils.sha1("edited by the player".getBytes(StandardCharsets.UTF_8))));
		assertFalse(owned.owns("mods/fetched.jar", fetched));
	}

	@Test
	void anInstanceRunningAPackHasNoOwnedFiles() throws Exception {
		ClientStorage storage = storage();
		PackDocument applied = TestPacks.document(withOptionalGroup(FIRST_PACK, Map.of("mods/test.jar", "pack-jar"), Map.of()));
		TestPacks.stageGeneration(storage, applied);
		storage.writeActiveState(applied);
		assertThrows(IOException.class, () -> new ClientGenerationStore(storage).packOwnedFiles());
	}

	@Test
	void aRemovedPacksHeldFilesStayOwnedButThePlayersFilesItKeptDoNot() throws Exception {
		ClientStorage storage = storage();
		String packBytes = HashUtils.sha1("written by the pack".getBytes(StandardCharsets.UTF_8));
		String playerBytes = HashUtils.sha1("the player's own".getBytes(StandardCharsets.UTF_8));
		InstanceTree.TrackedFile player = new InstanceTree.TrackedFile(UpdatePlan.Root.GAME_DIR, "", "config/player.txt", playerBytes, 16);
		InstanceTree before = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(player));
		InstanceTree installed = InstanceTree.of(InstanceTree.LiveIdentity.empty(),
				List.of(player, new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "config/pack.txt", packBytes, 19)));
		InstanceTree removed = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(player));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(before, ClientStateJournal.Kind.LIVE, FIRST_PACK, "before");
		journal.append(installed, ClientStateJournal.Kind.INSTALL, FIRST_PACK, "install");
		journal.append(removed, ClientStateJournal.Kind.REMOVAL, FIRST_PACK, "removal");
		var owned = new ClientGenerationStore(storage).packOwnedFiles();
		assertTrue(owned.owns("config/pack.txt", packBytes));
		assertFalse(owned.owns("config/player.txt", playerBytes));
	}

	@Test
	void aSavedDesireNeverMovesTheInstalledSelection() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(document, applied);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main", "extra")));
		assertEquals(applied, new ClientGenerationStore(storage).appliedSelection(FIRST_PACK).orElseThrow());
		assertEquals(applied, new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow().selection().intent());
		storage.writeActiveState(document);
		assertEquals(SelectionIntent.ofEnabled(Set.of("main", "extra")), new ClientGenerationStore(storage).appliedSelection(FIRST_PACK).orElseThrow());
	}

	@Test
	void reconstructsTheActiveDefaultTargetWithoutStoredSelection() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "default-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document);
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(document, target.document());
		assertNull(target.expectedPriorIntent());
		assertEquals(Set.of("main"), target.selection().selectedGroups());
	}

	@Test
	void declaringDetachmentDoesNotUnprotectAFileBehindAJunction() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		ClientStorage storage = storage();
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path kept = Files.writeString(outside.resolve("kept.txt"), "outside", StandardCharsets.UTF_8);
		ImmutableFiles.protect(kept);
		assertTrue(ImmutableFiles.isProtected(kept));
		Files.createDirectories(storage.activeDirectory());
		assertEquals(0, mklinkJunction(storage.activeDirectory().resolve("escape"), outside));
		new ClientGenerationStore(storage).declareDetached(FIRST_PACK);
		assertTrue(ImmutableFiles.isProtected(kept));
	}

	@Test
	void declaringDetachmentFreesTheActiveProjection() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "kept".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		Path object = storage.objectFile(hash);
		PackDocument document = document(FIRST_PACK, hash, bytes.length, Instant.now());
		storage.writeActiveState(document);
		Path activeFile = storage.activePath("config/kept.txt");
		Files.createDirectories(activeFile.getParent());
		VerifiedFileTransfer.linkAtomic(object, activeFile, bytes.length, hash, null);
		assertTrue(ImmutableFiles.isProtected(object));
		assertTrue(ImmutableFiles.isProtected(activeFile));
		new ClientGenerationStore(storage).declareDetached(FIRST_PACK);
		assertTrue(storage.isDetached(FIRST_PACK));
		assertTrue(ImmutableFiles.isProtected(object));
		assertFalse(ImmutableFiles.isProtected(activeFile));
		Files.writeString(activeFile, "edited", StandardCharsets.UTF_8);
		assertEquals("kept", Files.readString(object, StandardCharsets.UTF_8));
		Files.delete(activeFile);
	}

	@Test
	void replaysTheExactLedgerForAFullyWitnessedHistory() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(first);
		PackDocument newest = new ClientGenerationStore(storage).newestDocument(FIRST_PACK);
		assertEquals(second.contentToken(), newest.contentToken());
		assertEquals(second.ownershipLedger(), newest.ownershipLedger());
	}

	@Test
	void rebuildsARollbackTargetDocumentFromItsMirrorEntry() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(second);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = generations.journalEntries(FIRST_PACK);
		PackDocument rollback = generations.document(FIRST_PACK, entries.get(0));
		PackDocument active = generations.document(FIRST_PACK, entries.get(1));
		assertEquals(first.contentToken(), rollback.contentToken());
		assertEquals(first.createdAt(), rollback.createdAt());
		assertEquals(first.ownershipLedger(), rollback.ownershipLedger());
		assertEquals(second.contentToken(), active.contentToken());
		assertEquals(second.ownershipLedger(), active.ownershipLedger());
	}

	@Test
	void aPolicyOnlyRepublishResolvesTheGenerationToTheWitnessedPolicy() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "shared-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument first = document(FIRST_PACK, hash, size, Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = republished(FIRST_PACK, hash, size, Instant.parse("2026-01-02T00:00:00Z"));
		assertEquals(first.contentToken(), second.contentToken());
		assertNotEquals(first.policySha1(), second.policySha1());
		ClientObjectStore.storeObject(storage, second.policySha1(), ConfigTools.GSON.toJson(second.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		appendEntry(storage, first);
		appendEntry(storage, second);
		storage.writeActiveState(second);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(second.policySha1(), target.document().policySha1());
		assertEquals(second.createdAt(), target.document().createdAt());
	}

	@Test
	void aPlayersEditOfAFileACrashedUpdateWroteStaysOut() throws Exception {
		assertPendingUpdateManagesItsFiles(new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step step) {
				if (step == UpdateCommit.Step.LIVE_APPLIED) throw new IllegalStateException("crash");
			}
		});
	}

	@Test
	void aPlayersEditOfAFileADeferredUpdateWroteStaysOut() throws Exception {
		assertPendingUpdateManagesItsFiles(new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (target.toString().contains("active")) throw new FileSystemException(target.toString(), null, "held by another process");
			}
		});
	}

	private void assertPendingUpdateManagesItsFiles(UpdateCommit.Probe probe) throws Exception {
		ClientStorage storage = storage();
		String config = "config/new.toml";
		String pack = store(storage, "pack-config");
		GroupManifest manifest = GroupManifestValidator.validate(UpdateTestFixtures.fields(config, "config", true, pack, 11));
		PackDocument next = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, next);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(next, SelectionIntent.ofEnabled(Set.of("main")), SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(target, List.of(PlanRows.operation(UpdatePlan.Root.GAME_DIR, config, UpdatePlan.OperationType.INSTALL_OBJECT, pack, 11, null),
				PlanRows.operation(UpdatePlan.Root.PROJECTION, config, UpdatePlan.OperationType.INSTALL_OBJECT, pack, 11, null)).stream().sorted(UpdatePlan.FileEdit.ORDER).toList(),
				List.of(PlanRows.projected(UpdatePlan.Root.PROJECTION, config, true, pack, 11), PlanRows.projected(UpdatePlan.Root.GAME_DIR, config, true, pack, 11)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		try {
			new UpdateCommit(storage, probe).run(new UpdateCommit.Fresh(() -> new UpdateCommit.Built(transaction, target), null));
		} catch (RuntimeException crashed) {
			// The crash probe ends the run where a killed process would.
		}
		assertTrue(Files.exists(storage.transactionFile()));
		assertNull(storage.readActiveState());
		assertEquals("pack-config", Files.readString(storage.gamePath(config), StandardCharsets.UTF_8));
		Files.writeString(storage.gamePath(config), "edited by the player", StandardCharsets.UTF_8);
		assertTrue(new ClientGenerationStore(storage).packOwnedFiles().owns(config, sha1("edited by the player")));
	}

	@Test
	void anUnreadablePendingUpdateLeavesOutEveryPathAMirroredPackShipsAndStaysInPlace() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		TestPacks.stageGeneration(storage, republished(FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED));
		assertFalse(new ClientGenerationStore(storage).packOwnedFiles().owns("mods/test.jar", sha1("the player's own")));
		Files.writeString(storage.transactionFile(), "{", StandardCharsets.UTF_8);
		assertTrue(new ClientGenerationStore(storage).packOwnedFiles().owns("mods/test.jar", sha1("the player's own")));
		assertEquals("{", Files.readString(storage.transactionFile(), StandardCharsets.UTF_8));
	}

	@Test
	void aMirrorWithoutItsDocumentsIsSkippedWhenThePendingUpdateCannotBeRead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		TestPacks.stageGeneration(storage, republished(FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED));
		PackDocument fetched = republished(SECOND_PACK, "mods/fetched.jar", store(storage, "fetched-only"), 12, TestPacks.CREATED);
		TestPacks.stageGeneration(storage, fetched);
		Files.delete(storage.objectFile(fetched.policySha1()));
		Files.writeString(storage.transactionFile(), "{", StandardCharsets.UTF_8);
		var owned = new ClientGenerationStore(storage).packOwnedFiles();
		assertTrue(owned.owns("mods/test.jar", sha1("the player's own")));
		assertFalse(owned.owns("mods/fetched.jar", sha1("the player's own")));
	}

	@Test
	void aJournalRetiredDuringTheReadIsNoPendingUpdate() throws Exception {
		ClientStorage storage = storage();
		Path journal = storage.transactionFile();
		String old = store(storage, "old-jar");
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/old.jar", "mod", false, old, 7);
		new UpdateJournal(journal).write(UpdateTestFixtures.createTransaction(storage, UpdateTestFixtures.plan(target, List.of(PlanRows.operation(UpdatePlan.Root.PROJECTION,
				"mods/old.jar", UpdatePlan.OperationType.INSTALL_OBJECT, old, 7, null)), List.of(PlanRows.projected(UpdatePlan.Root.PROJECTION, "mods/old.jar", true, old, 7))), target));
		byte[] pending = Files.readAllBytes(journal);
		assertNotNull(new UpdateJournal(journal).readWithoutRepair());
		for (int attempt = 0; attempt < 500; attempt++) {
			Files.write(journal, pending);
			Thread retire = new Thread(() -> {
				try {
					Files.deleteIfExists(journal);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			});
			retire.start();
			new UpdateJournal(journal).readWithoutRepair();
			retire.join();
		}
		assertNull(new UpdateJournal(journal).readWithoutRepair());
	}

	@Test
	void aWaitingTrackBelongsOnlyToThePolicyGenerationNamedByTheHead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "shared-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument first = document(FIRST_PACK, hash, size, Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = republished(FIRST_PACK, hash, size, Instant.parse("2026-01-02T00:00:00Z"));
		ClientObjectStore.storeObject(storage, first.policySha1(), ConfigTools.GSON.toJson(first.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		ClientObjectStore.storeObject(storage, second.policySha1(), ConfigTools.GSON.toJson(second.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		appendEntry(storage, first);
		appendEntry(storage, second);
		String trackSha1 = store(storage, "waiting-track");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(second.manifest());
		head.policySha1 = second.policySha1();
		head.waitingMusicSha1 = trackSha1;
		ConfigTools.writeAtomic(storage.historyHeadFile(FIRST_PACK), head);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = generations.journalEntries(FIRST_PACK);
		assertEquals("", generations.document(FIRST_PACK, entries.get(0)).waitingMusicSha1());
		assertEquals(trackSha1, generations.document(FIRST_PACK, entries.get(1)).waitingMusicSha1());
	}

	@Test
	void marksARollbackTargetRestorableOnlyWhenEveryTreeObjectIsAvailableLocally() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(second);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = generations.journalEntries(FIRST_PACK);
		assertTrue(generations.locallyRestorable(FIRST_PACK, entries.get(0)));
		assertTrue(generations.locallyRestorable(FIRST_PACK, entries.get(1)));
		Files.delete(storage.objectFile(firstHash));
		assertFalse(generations.locallyRestorable(FIRST_PACK, entries.get(0)));
		Files.createDirectories(storage.gamePath("mods/test.jar").getParent());
		Files.writeString(storage.gamePath("mods/test.jar"), "first-object", StandardCharsets.UTF_8);
		assertTrue(generations.locallyRestorable(FIRST_PACK, entries.get(0)));
		Files.delete(storage.objectFile(first.policySha1()));
		assertFalse(generations.locallyRestorable(FIRST_PACK, entries.get(0)));
	}

	@Test
	void theInstalledGenerationSurvivesLosingItsContentAddressedPolicyCopy() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document);
		Files.delete(storage.objectFile(document.policySha1()));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(document.manifest(), target.document().manifest());
		assertEquals(document.policySha1(), target.document().policySha1());
		assertEquals(document.contentToken(), target.document().contentToken());
	}

	@Test
	void aRepublishedGenerationUnderTheSameTokenResolvesToWhatThePointerCommitted() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "shared-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument first = document(FIRST_PACK, hash, size, Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = republished(FIRST_PACK, hash, size, Instant.parse("2026-01-02T00:00:00Z"));
		appendEntry(storage, first);
		appendEntry(storage, second);
		storage.writeActiveState(second);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(second.manifest(), target.document().manifest());
		assertEquals(second.policySha1(), target.document().policySha1());
		assertNotEquals(first.policySha1(), target.document().policySha1());
	}

	@Test
	void aPointerWrittenBeforeTheManifestFieldStillResolves() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document);
		Path pointer = storage.stateFile();
		JsonObject written = JsonParser.parseString(Files.readString(pointer, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject shipped = written.deepCopy();
		JsonObject activeWritten = written.getAsJsonObject("active");
		JsonObject activeShipped = shipped.getAsJsonObject("active");
		activeShipped.remove("manifest");
		activeShipped.remove("manifestSha1");
		assertEquals(2, activeWritten.size() - activeShipped.size());
		Files.writeString(pointer, shipped.toString(), StandardCharsets.UTF_8);
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX).orElseThrow();
		assertEquals(document.manifest(), target.document().manifest());
	}

	@Test
	void rejectsAPointerWhoseCarriedManifestIsNotItsOwnGeneration() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument document = document(FIRST_PACK, hash, size, TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(document);
		Path pointer = storage.stateFile();
		JsonObject written = JsonParser.parseString(Files.readString(pointer, StandardCharsets.UTF_8)).getAsJsonObject();
		GroupManifest.GroupFile other = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/other.jar", other)));
		written.getAsJsonObject("active").add("manifest",
				ConfigTools.GSON.toJsonTree(new GroupManifest(FIRST_PACK, "Test", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)))));
		Files.writeString(pointer, written.toString(), StandardCharsets.UTF_8);
		assertThrows(IOException.class, storage::readActiveState);
	}

	@Test
	void forgetModpackDeletesOnlyTheInactivePacksRetainedState() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		storage.writeActiveState(second);
		Path overlay = storage.overlayFile(FIRST_PACK, "config/options.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "edit", StandardCharsets.UTF_8);
		Files.createDirectories(storage.connectionFile(FIRST_PACK).getParent());
		Files.writeString(storage.connectionFile(FIRST_PACK).getParent().resolve("connection.json"), "{}", StandardCharsets.UTF_8);
		generations.forgetModpack(FIRST_PACK);
		assertEquals(List.of(SECOND_PACK), generations.installedPackIds());
		assertFalse(Files.exists(storage.overlayDirectory(FIRST_PACK)));
		assertFalse(Files.exists(storage.connectionFile(FIRST_PACK).getParent()));
		assertTrue(storage.selections().get(FIRST_PACK).isEmpty());
		assertFalse(Files.exists(storage.objectFile(firstHash)));
		assertTrue(Files.exists(storage.objectFile(secondHash)));
		assertNotNull(generations.newestDocument(SECOND_PACK));
		assertEquals(second.contentToken(), storage.readActiveState().contentToken);
		assertThrows(IOException.class, () -> generations.forgetModpack(SECOND_PACK));
	}

	@Test
	void listingListsOnlyConsentedPacksAndStillFailsLoudlyOnCorruptGenerations() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		assertTrue(generations.installedPackIds().isEmpty());
		Files.delete(storage.objectFile(first.policySha1()));
		assertThrows(IOException.class, () -> generations.newestDocument(FIRST_PACK));
		storage.selections().put(SECOND_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		assertEquals(List.of(SECOND_PACK), new ClientGenerationStore(storage).installedPackIds());
		assertEquals(second, new ClientGenerationStore(storage).newestDocument(SECOND_PACK));
	}

	@Test
	void reportsUnstoredGenerationContentDistinctlyFromADamagedMirror() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		Files.delete(storage.objectFile(document.policySha1()));
		MissingGenerationContentException failure = assertThrows(MissingGenerationContentException.class, () -> new ClientGenerationStore(storage).newestDocument(FIRST_PACK));
		assertTrue(failure.getMessage().contains(document.contentToken()));
		assertFalse(failure.getMessage().contains("never reaches"));
	}

	@Test
	void newestDocumentSkipsAnUnwitnessedMiddlePolicy() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), Instant.parse("2026-01-02T00:00:00Z"), first);
		String thirdHash = store(storage, "third-object");
		PackDocument third = document(FIRST_PACK, thirdHash, Files.size(storage.objectFile(thirdHash)), Instant.parse("2026-01-03T00:00:00Z"), second);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		TestPacks.stageGeneration(storage, third);
		Files.delete(storage.objectFile(second.policySha1()));
		PackDocument newest = new ClientGenerationStore(storage).newestDocument(FIRST_PACK);
		assertEquals(third.contentToken(), newest.contentToken());
		assertEquals(third.policySha1(), newest.policySha1());
	}

	@Test
	void newestDocumentSkipsAHeadMirrorWhoseTokensAreNotDigests() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		Path headFile = storage.historyHeadFile(FIRST_PACK);
		Files.createDirectories(headFile.getParent());
		GenerationJsons.HeadDocumentFields fields = TestPacks.head(document.manifest());
		fields.contentToken = "not-a-sha1";
		Files.writeString(headFile, ConfigTools.GSON.toJson(fields), StandardCharsets.UTF_8);
		PackDocument newest = new ClientGenerationStore(storage).newestDocument(FIRST_PACK);
		assertEquals(document.contentToken(), newest.contentToken());
		assertEquals(document.policySha1(), newest.policySha1());
	}

	@Test
	void compactionReclaimsNeverConsentedFetchesWhole() throws Exception {
		ClientStorage storage = storage();
		String keptHash = store(storage, "kept-object");
		String fetchedHash = store(storage, "fetched-object");
		PackDocument kept = document(FIRST_PACK, keptHash, Files.size(storage.objectFile(keptHash)), TestPacks.CREATED);
		PackDocument fetched = document(SECOND_PACK, fetchedHash, Files.size(storage.objectFile(fetchedHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, kept);
		TestPacks.stageGeneration(storage, fetched);
		storage.writeActiveState(kept);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		ClientGenerationStore.CompactionResult result = generations.compact();
		assertEquals(List.of(FIRST_PACK), generations.installedPackIds());
		assertFalse(Files.exists(storage.historyPackDirectory(SECOND_PACK)));
		assertTrue(Files.exists(storage.objectFile(keptHash)));
		assertFalse(Files.exists(storage.objectFile(fetchedHash)));
		assertFalse(Files.exists(storage.objectFile(fetched.policySha1())));
		assertEquals(2, result.collection().deletedObjectCount());
	}

	@Test
	void decliningAnAdvanceDetachesUntilAnExplicitAttach() throws Exception {
		ClientStorage storage = storage();
		String activeHash = store(storage, "active-object");
		String newerHash = store(storage, "newer-object");
		PackDocument active = document(FIRST_PACK, activeHash, Files.size(storage.objectFile(activeHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, active);
		storage.writeActiveState(active);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		generations.detachOnDeclinedAdvance(FIRST_PACK, active.contentToken());
		assertFalse(generations.isDetached(FIRST_PACK));
		generations.detachOnDeclinedAdvance(FIRST_PACK, newerHash);
		assertTrue(generations.isDetached(FIRST_PACK));
		assertTrue(generations.headMatchesActive(FIRST_PACK, active.contentToken()));
		assertTrue(generations.isDetached(FIRST_PACK));
		assertFalse(generations.headMatchesActive(FIRST_PACK, newerHash));
		storage.setDetached(FIRST_PACK, false);
		assertFalse(generations.isDetached(FIRST_PACK));
	}

	@Test
	void detachmentSurvivesRepublishingTheSamePackAndNeverLeavesTheActiveState() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		generations.detachOnDeclinedAdvance(FIRST_PACK, firstHash);
		assertFalse(generations.isDetached(FIRST_PACK));
		TestPacks.stageGeneration(storage, first);
		storage.writeActiveState(first);
		generations.detachOnDeclinedAdvance(FIRST_PACK, secondHash);
		assertTrue(generations.isDetached(FIRST_PACK));
		storage.writeActiveState(first);
		assertTrue(generations.isDetached(FIRST_PACK));
		generations.detachOnDeclinedAdvance(SECOND_PACK, firstHash);
		assertFalse(generations.isDetached(SECOND_PACK));
		storage.writeActiveState(second);
		assertFalse(generations.isDetached(FIRST_PACK));
		assertFalse(generations.isDetached(SECOND_PACK));
	}

	@Test
	void compactionKeepsActiveNewestAndPoliciesAndTrimsOnlyOlderGenerations() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		String thirdHash = store(storage, "third-object");
		String orphanHash = store(storage, "orphan");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), Instant.parse("2026-01-02T00:00:00Z"), first);
		PackDocument third = document(FIRST_PACK, thirdHash, Files.size(storage.objectFile(thirdHash)), Instant.parse("2026-01-03T00:00:00Z"), second);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		TestPacks.stageGeneration(storage, third);
		storage.writeActiveState(first);
		Files.createDirectories(storage.overlayFile(FIRST_PACK, "config/options.txt").getParent());
		Files.writeString(storage.overlayFile(FIRST_PACK, "config/options.txt"), "overlay-object", StandardCharsets.UTF_8);
		String overlayHash = HashUtils.sha1("overlay-object".getBytes(StandardCharsets.UTF_8));
		ClientObjectStore.storeObject(storage, overlayHash, "overlay-object".getBytes(StandardCharsets.UTF_8));
		String selectionDigest = HashUtils.sha1("selection".getBytes(StandardCharsets.UTF_8));
		new GeneratedCopyState(FIRST_PACK, second.contentToken(), selectionDigest, secondHash, Files.size(storage.objectFile(secondHash))).write(storage);
		new GeneratedCopyState(FIRST_PACK, third.contentToken(), selectionDigest, thirdHash, Files.size(storage.objectFile(thirdHash))).write(storage);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = generations.journalEntries(FIRST_PACK);
		byte[] mirrorBefore = Files.readAllBytes(storage.historyJournalFile(FIRST_PACK));
		for (JournalEntry entry : entries) assertTrue(generations.locallyRestorable(FIRST_PACK, entry));
		ClientGenerationStore.CompactionResult result = generations.compact();
		assertTrue(Files.exists(storage.objectFile(firstHash)));
		assertTrue(Files.exists(storage.objectFile(thirdHash)));
		assertTrue(Files.exists(storage.objectFile(first.policySha1())) && Files.exists(storage.objectFile(second.policySha1())) && Files.exists(storage.objectFile(third.policySha1())));
		assertTrue(Files.exists(storage.objectFile(overlayHash)));
		assertTrue(GeneratedCopyState.loadAll(storage).stream().anyMatch(state -> state.contentToken().equals(third.contentToken()) && state.selectionDigest().equals(selectionDigest)));
		assertTrue(GeneratedCopyState.loadAll(storage).stream().noneMatch(state -> state.contentToken().equals(second.contentToken())));
		assertFalse(Files.exists(storage.objectFile(secondHash)));
		assertFalse(Files.exists(storage.objectFile(orphanHash)));
		assertEquals(2, result.collection().deletedObjectCount());
		assertEquals("second-object".getBytes(StandardCharsets.UTF_8).length + "orphan".getBytes(StandardCharsets.UTF_8).length, result.collection().deletedObjectBytes());
		assertArrayEquals(mirrorBefore, Files.readAllBytes(storage.historyJournalFile(FIRST_PACK)));
		assertEquals(first.contentToken(), storage.readActiveState().contentToken);
		assertTrue(Files.exists(storage.overlayFile(FIRST_PACK, "config/options.txt")));
		assertTrue(generations.locallyRestorable(FIRST_PACK, entries.get(0)));
		assertFalse(generations.locallyRestorable(FIRST_PACK, entries.get(1)));
		assertTrue(generations.locallyRestorable(FIRST_PACK, entries.get(2)));
		ClientGenerationStore.CompactionReceipt receipt = generations.compactionReceipt(FIRST_PACK).orElseThrow();
		assertEquals(FIRST_PACK, receipt.modpackId());
		assertEquals(entries.get(2).seq(), receipt.boundarySeq());
		assertEquals(2, receipt.reclaimedObjectCount());
		assertEquals(result.collection().deletedObjectBytes(), receipt.reclaimedObjectBytes());
	}

	@Test
	void compactionDoesNotReportNeverFetchedPoliciesAsMissing() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED.plusSeconds(1), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(second);
		Files.delete(storage.objectFile(first.policySha1()));
		new ClientGenerationStore(storage).compact();
		assertEquals(0, ClientObjectStore.measure(storage).missingReferencedObjectCount());
		assertTrue(Files.exists(storage.objectFile(second.policySha1())));
		assertFalse(Files.exists(storage.objectFile(first.policySha1())));
	}

	@Test
	void compactionRefusesWhileAnUpdateTransactionIsActive() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		String secondHash = store(storage, "second-object");
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED.plusSeconds(1), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(second);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> new ClientGenerationStore(storage).compact());
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertTrue(new ClientGenerationStore(storage).compactionReceipt(FIRST_PACK).isEmpty());
	}

	@Test
	void compactionReceiptSurvivesUntilOverwrittenAndLeavesWithThePack() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED.plusSeconds(1), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(second);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		ClientGenerationStore.CompactionReceipt receipt = generations.compact().receipts().get(0);
		assertEquals(1, receipt.reclaimedObjectCount());
		assertEquals(receipt, generations.compactionReceipt(FIRST_PACK).orElseThrow());
		ClientGenerationStore.CompactionReceipt overwritten = generations.compact().receipts().get(0);
		assertEquals(0, overwritten.reclaimedObjectCount());
		assertEquals(receipt.boundarySeq(), overwritten.boundarySeq());
		assertEquals(overwritten, generations.compactionReceipt(FIRST_PACK).orElseThrow());
		storage.clearActiveState();
		generations.forgetModpack(FIRST_PACK);
		assertTrue(generations.compactionReceipt(FIRST_PACK).isEmpty());
	}

	@Test
	void activePointerSurvivesMirrorLineageReplacementAcrossReadsCollectionAndCompaction() throws Exception {
		ClientStorage storage = storage();
		String installedHash = store(storage, "installed-object");
		PackDocument installed = document(FIRST_PACK, installedHash, Files.size(storage.objectFile(installedHash)), Instant.parse("2026-01-01T00:00:00Z"));
		TestPacks.stageGeneration(storage, installed);
		writeHead(storage, FIRST_PACK, installed);
		storage.writeActiveState(installed, SelectionIntent.ofEnabled(Set.of("main")));
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		assertNotNull(generations.hosting(FIRST_PACK));
		FileTrees.delete(storage.historyPackDirectory(FIRST_PACK));
		String newLineageHash = store(storage, "new-lineage-object");
		PackDocument newLineage = document(FIRST_PACK, newLineageHash, Files.size(storage.objectFile(newLineageHash)), Instant.parse("2026-02-01T00:00:00Z"));
		TestPacks.stageGeneration(storage, newLineage);
		writeHead(storage, FIRST_PACK, newLineage);
		assertEquals(installed.contentToken(), generations.activeDocument().orElseThrow().contentToken());
		assertEquals(installed, generations.activeDocument().orElseThrow());
		SelectedModpackTarget target = generations.readActiveTarget().orElseThrow();
		assertEquals(installed.manifest(), target.document().manifest());
		assertEquals(installed.policySha1(), target.document().policySha1());
		IOException refused = assertThrows(IOException.class, () -> generations.hosting(FIRST_PACK));
		assertTrue(refused.getMessage().contains("different generation"));
		ClientObjectStore.pruneUnreachableObjects(storage);
		assertTrue(Files.exists(storage.objectFile(installed.policySha1())));
		assertTrue(Files.exists(storage.objectFile(installedHash)));
		generations.compact();
		assertTrue(Files.exists(storage.objectFile(installed.policySha1())));
		assertTrue(Files.exists(storage.objectFile(installedHash)));
		assertTrue(Files.exists(storage.objectFile(newLineageHash)));
		assertEquals(0, ClientObjectStore.measure(storage).missingReferencedObjectCount());
		assertEquals(installed, generations.activeDocument().orElseThrow());
	}

	@Test
	void hostingServesTheActivePackFromMirrorAndCas() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		writeHead(storage, FIRST_PACK, document);
		storage.writeActiveState(document);
		GenerationHosting hosting = new ClientGenerationStore(storage).hosting(FIRST_PACK);
		assertEquals(storage.historyHeadFile(FIRST_PACK), hosting.get(GenerationHosting.HEAD_DOCUMENT_KEY));
		assertEquals(storage.historyJournalFile(FIRST_PACK), hosting.get(GenerationHosting.JOURNAL_KEY));
		assertEquals(storage.objectFile(document.policySha1()), hosting.get(document.policySha1()));
		assertEquals(storage.objectFile(hash), hosting.get(hash));
	}

	@Test
	void hostingAndItsDocumentRefuseWhenTheActivePackIsNotTheOneDecidedOn() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		writeHead(storage, FIRST_PACK, document);
		storage.writeActiveState(document);
		IOException refused = assertThrows(IOException.class, () -> new ClientGenerationStore(storage).hosting(SECOND_PACK));
		assertTrue(refused.getMessage().contains(SECOND_PACK));
		IOException refusedDocument = assertThrows(IOException.class, () -> new ClientGenerationStore(storage).activeDocument(SECOND_PACK));
		assertTrue(refusedDocument.getMessage().contains(SECOND_PACK));
		assertEquals(document.contentToken(), new ClientGenerationStore(storage).activeDocument(FIRST_PACK).contentToken());
	}

	@Test
	void hostingFailsLoudlyWhenAContentObjectIsMissing() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		writeHead(storage, FIRST_PACK, document);
		storage.writeActiveState(document);
		Files.delete(storage.objectFile(hash));
		assertThrows(IOException.class, () -> new ClientGenerationStore(storage).hosting(FIRST_PACK));
	}

	@Test
	void hostingWithoutAnActivePackFails() throws Exception {
		assertThrows(IOException.class, () -> new ClientGenerationStore(storage()).hosting(FIRST_PACK));
	}

	// ---- object store ----

	@Test
	void reportsCasReferencesAndAdjacentStateWithoutDeleting() throws Exception {
		ClientStorage storage = storage();
		String referenced = store(storage, "referenced");
		String orphan = store(storage, "orphan");
		Files.createDirectories(storage.overlayFile(FIRST_PACK, "config/options.txt").getParent());
		Files.writeString(storage.overlayFile(FIRST_PACK, "config/options.txt"), "referenced", StandardCharsets.UTF_8);
		Files.writeString(storage.fileCacheFile(), "metadata", StandardCharsets.UTF_8);
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(2, report.objectCount());
		assertEquals(1, report.referencedObjectCount());
		assertEquals(1, report.validReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		assertEquals(0, report.invalidReferencedObjectCount());
		assertEquals(Files.size(storage.objectFile(referenced)) + Files.size(storage.objectFile(orphan)), report.objectBytes());
		assertTrue(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void collectionKeepsTheAdvertisedWaitingTrack() throws Exception {
		ClientStorage storage = storage();
		String track = store(storage, "waiting-track");
		String orphan = store(storage, "orphan");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(TestPacks.manifest("waiting music pin", "config/example.txt", "body"));
		head.waitingMusicSha1 = track;
		Files.createDirectories(storage.modsDirectory());
		Path fetched = Files.writeString(storage.modsDirectory().resolve("fetched-head.json"), ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		new ClientGenerationStore(storage).replaceHeadFrom(fetched);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertTrue(Files.exists(storage.objectFile(track)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
		assertEquals(1, result.deletedObjectCount());
	}

	@Test
	void collectionKeepsMirrorReferencedBytesAndDeletesOnlyOrphans() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "generation-object".getBytes(StandardCharsets.UTF_8);
		String referenced = store(storage, bytes);
		String orphan = store(storage, "orphan");
		PackDocument record = TestPacks.document(manifest(referenced, bytes.length));
		TestPacks.stageGeneration(storage, record);
		storage.writeActiveState(record);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(1, result.deletedObjectCount());
		assertEquals("orphan".getBytes(StandardCharsets.UTF_8).length, result.deletedObjectBytes());
		assertTrue(Files.exists(storage.objectFile(referenced)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void sharedStoreCollectionRetainsObjectsOwnedByAnotherInstance() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = storage("first-game", sharedData);
		ClientStorage second = storage("second-game", sharedData);
		byte[] bytes = "second-instance-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(second, bytes);
		String orphan = store(first, "shared-orphan");
		TestPacks.stageGeneration(second, TestPacks.document(manifest(hash, bytes.length)));
		ClientObjectStore.publishOwnership(second);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(first);
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(first.objectFile(hash)));
		assertFalse(Files.exists(first.objectFile(orphan)));
	}

	@Test
	void collectionRetainsReceiptWhileItsInstallationIsUnavailable() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = storage("first-game", sharedData);
		ClientStorage removed = storage("removed-game", sharedData);
		String hash = store(removed, "removed-instance-object");
		ClientObjectStore.publishOwnership(removed, Set.of(hash));
		FileTrees.delete(removed.gameDirectory());
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(first);
		assertEquals(0, result.deletedObjectCount());
		assertTrue(Files.exists(first.objectFile(hash)));
	}

	@Test
	void collectionStopsWhenAnotherInstancesOwnershipReceiptIsCorruptUntilItIsRefreshed() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = storage("first-game", sharedData);
		ClientStorage second = storage("second-game", sharedData);
		String referenced = store(second, "second-instance-object");
		String orphan = store(first, "shared-orphan");
		ClientObjectStore.publishOwnership(second, Set.of(referenced));
		Path receipt = sharedData.resolve("object-owners").resolve(second.dataLocation().ownerId() + ".client.json");
		Files.writeString(receipt, "{not a receipt", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> ClientObjectStore.pruneUnreachableObjects(first));
		assertTrue(Files.exists(first.objectFile(referenced)));
		assertTrue(Files.exists(first.objectFile(orphan)));
		assertThrows(IOException.class, () -> ClientObjectStore.pruneUnreachableObjects(first));
		try (var receipts = Files.list(receipt.getParent())) {
			assertTrue(receipts.anyMatch(path -> path.getFileName().toString().startsWith(receipt.getFileName() + ".corrupt-")));
		}
		ClientObjectStore.publishOwnership(second, Set.of(referenced));
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(first);
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(first.objectFile(referenced)));
		assertFalse(Files.exists(first.objectFile(orphan)));
	}

	@Test
	void failedAcquisitionKeepsCorruptCasBytesUntilVerifiedReplacementIsReady() throws Exception {
		ClientStorage storage = storage();
		byte[] expected = "expected-object".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expected);
		Path object = storage.objectFile(hash);
		Files.createDirectories(object.getParent());
		Files.writeString(object, "corrupt-object", StandardCharsets.UTF_8);
		ClientObjectStore.Acquisition acquisition;
		try (var cache = FileCache.open(storage.fileCacheFile())) {
			acquisition = ClientObjectStore.acquireVerified(object, hash, expected.length, List.of(), cache, ClientObjectStore.CorruptObjectPolicy.KEEP);
		}
		assertEquals(ClientObjectStore.Acquisition.Outcome.MISSING_SOURCE, acquisition.outcome());
		assertTrue(Files.exists(object));
	}

	@Test
	void historicalAndReplacedObjectsSurviveWhileTheMirrorNamesThem() throws Exception {
		ClientStorage storage = storage();
		byte[] activeBytes = "active-object".getBytes(StandardCharsets.UTF_8);
		byte[] historicalBytes = "historical-object".getBytes(StandardCharsets.UTF_8);
		String activeHash = store(storage, activeBytes);
		String historicalHash = store(storage, historicalBytes);
		String orphanHash = store(storage, "orphan");
		PackDocument historical = TestPacks.document(manifest(FIRST_PACK, historicalHash, historicalBytes.length));
		PackDocument active = TestPacks.document(manifest(FIRST_PACK, activeHash, activeBytes.length), historical.ownershipLedger(), TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, historical);
		TestPacks.stageGeneration(storage, active);
		storage.writeActiveState(active);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(activeHash)));
		assertTrue(Files.exists(storage.objectFile(historicalHash)));
		assertTrue(Files.exists(storage.objectFile(active.policySha1())));
		assertFalse(Files.exists(storage.objectFile(orphanHash)));
	}

	@Test
	void collectionSetsAMalformedMirrorAsideAndRuns() throws Exception {
		ClientStorage storage = storage();
		String orphan = store(storage, "orphan");
		Files.createDirectories(storage.historyJournalFile(FIRST_PACK).getParent());
		Files.writeString(storage.historyJournalFile(FIRST_PACK), "{not a journal", StandardCharsets.UTF_8);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(1, result.deletedObjectCount());
		assertFalse(Files.exists(storage.objectFile(orphan)));
		assertTrue(Files.notExists(storage.historyJournalFile(FIRST_PACK)));
		try (var leftovers = Files.list(storage.historyJournalFile(FIRST_PACK).getParent())) {
			assertTrue(leftovers.anyMatch(path -> path.getFileName().toString().startsWith(storage.historyJournalFile(FIRST_PACK).getFileName() + ".corrupt-")));
		}
	}

	@Test
	void contradictoryMirrorSizeClaimsCannotFailTheSweep() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "contested-object".getBytes(StandardCharsets.UTF_8);
		String contested = store(storage, bytes);
		String orphan = store(storage, "orphan");
		writeMirror(storage, new JournalEntry.Change("mods/one.jar", null, 0, contested, bytes.length + 5), new JournalEntry.Change("mods/two.jar", null, 0, contested, bytes.length));
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(contested)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void aContestedMirrorSizeStaysUnvouchedSoTheObjectMeasuresValid() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "contested-object".getBytes(StandardCharsets.UTF_8);
		String contested = store(storage, bytes);
		writeMirror(storage, new JournalEntry.Change("mods/one.jar", null, 0, contested, bytes.length + 5), new JournalEntry.Change("mods/two.jar", null, 0, contested, bytes.length));
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(1, report.referencedObjectCount());
		assertEquals(1, report.validReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		assertEquals(0, report.invalidReferencedObjectCount());
	}

	@Test
	void neverFetchedJournalHistoryIsNotAMissingObject() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "current-object".getBytes(StandardCharsets.UTF_8);
		String current = store(storage, bytes);
		writeMirror(storage, new JournalEntry.Change("mods/one.jar", null, 0, current, bytes.length));
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(1, report.referencedObjectCount());
		assertEquals(1, report.validReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(0, ClientObjectStore.measure(storage).missingReferencedObjectCount());
		assertTrue(Files.exists(storage.objectFile(current)));
	}

	@Test
	void damagedEvidenceBytesDoNotAbortCollectionAndStillPinTheirHashes() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "only-in-damaged-evidence");
		Path evidence = storage.stateHistoryJournalFile().getParent().resolve("journal.jsonl" + DurableFiles.CORRUPT_ASIDE_MARKER + "invalid-utf8");
		Files.createDirectories(evidence.getParent());
		byte[] bytes = new byte[2 + hash.length()];
		bytes[0] = (byte) 0xC3;
		bytes[1] = 0x28;
		System.arraycopy(hash.getBytes(StandardCharsets.US_ASCII), 0, bytes, 2, hash.length());
		Files.write(evidence, bytes);
		ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
		assertEquals(0, result.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(hash)));
	}

	@Test
	void timelineSizeConflictStillFailsTheSweep() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "timeline-object");
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/one.jar", hash, 4))),
				ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-1");
		journal.append(InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/one.jar", hash, 5))),
				ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-2");
		assertThrows(IOException.class, () -> ClientObjectStore.measure(storage));
	}

	@Test
	void historyClaimsFillUnknownHashesWithoutOverridingLocalReceipts() throws Exception {
		String local = HashUtils.sha1("local".getBytes(StandardCharsets.UTF_8));
		String unknown = HashUtils.sha1("unknown".getBytes(StandardCharsets.UTF_8));
		String fresh = HashUtils.sha1("fresh".getBytes(StandardCharsets.UTF_8));
		ExpectedSizes owned = new ExpectedSizes();
		owned.optional(local, 100, "client baseline");
		owned.optional(unknown, -1, "policy document");
		ClientObjectStore.mergeHistoryClaims(owned, new TreeMap<>(Map.of(local, 5L, unknown, 7L, fresh, 9L)));
		assertEquals(100L, owned.sizes().get(local));
		assertEquals(-1L, owned.sizes().get(unknown));
		assertEquals(9L, owned.sizes().get(fresh));
	}

	@Test
	void refusesCollectionWhenObjectStoreContainsSymlink() throws Exception {
		ClientStorage storage = storage();
		Path target = temporaryDirectory.resolve("outside");
		Files.writeString(target, "outside", StandardCharsets.UTF_8);
		Files.createSymbolicLink(storage.objectsDirectory().resolve("not-an-object"), target);
		assertThrows(IOException.class, () -> ClientObjectStore.measure(storage));
		assertThrows(IOException.class, () -> ClientObjectStore.pruneUnreachableObjects(storage));
		assertTrue(Files.exists(target));
	}

	@Test
	void normalizesObjectHashesAndRejectsInvalidPins() throws Exception {
		assertEquals("0123456789abcdef0123456789abcdef01234567", ClientObjectStore.normalizeHash("0123456789ABCDEF0123456789ABCDEF01234567"));
		assertThrows(IllegalArgumentException.class, () -> ClientObjectStore.normalizeHash("not-a-sha1"));
		ClientStorage storage = storage();
		assertThrows(IOException.class, () -> ClientObjectStore.publishOwnership(storage, Set.of("not-a-sha1")));
	}

	@Test
	void referenceSweepStaysCheapOnATwoHundredEntryJournal() throws Exception {
		ClientStorage storage = storage();
		for (int generation = 0; generation < 200; generation++) {
			byte[] content = ("generation-" + generation).getBytes(StandardCharsets.UTF_8);
			String hash = store(storage, content);
			TestPacks.stageGeneration(storage, TestPacks.document(TestPacks.manifest("generation " + generation, "config/gen-" + generation + ".txt", new String(content, StandardCharsets.UTF_8))));
			assertTrue(Files.exists(storage.objectFile(hash)));
		}
		List<InstanceTree.TrackedFile> files = new ArrayList<>();
		for (int index = 0; index < 50; index++) {
			byte[] bytes = ("pack-file-" + index).getBytes(StandardCharsets.UTF_8);
			files.add(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/file-" + index + ".jar", store(storage, bytes), bytes.length));
		}
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(InstanceTree.of(InstanceTree.LiveIdentity.empty(), files), ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-base");
		for (int snapshot = 0; snapshot < 200; snapshot++) {
			byte[] changed = ("changed-" + snapshot).getBytes(StandardCharsets.UTF_8);
			int slot = snapshot % 50;
			files.set(slot, new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/file-" + slot + ".jar", store(storage, changed), changed.length));
			journal.append(InstanceTree.of(InstanceTree.LiveIdentity.empty(), files), ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-" + snapshot);
		}
		long start = System.nanoTime();
		ClientObjectStore.publishOwnership(storage);
		long sweepMillis = (System.nanoTime() - start) / 1_000_000;
		ClientObjectStore.PruneResult pruned = ClientObjectStore.pruneUnreachableObjects(storage);
		assertTrue(sweepMillis < 5_000, "The reference sweep took " + sweepMillis + "ms for a 200-entry journal and 201-snapshot timeline");
		assertEquals(0, pruned.deletedObjectCount());
	}

	// ---- cross-instance ownership ----

	@Test
	void aSlowOpenPublishCannotOverwriteANewerCommitReceipt() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String openHash = store(storage, "open-scan");
		InstanceTree openTree = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/open.jar", openHash, "open-scan".length())));
		ClientStateJournal.open(storage).append(openTree, ClientStateJournal.Kind.LIVE, "", "open");
		ClientObjectStore.publishOwnership(storage);
		String commitHash = store(storage, "commit");
		CountDownLatch collected = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicBoolean firstPublish = new AtomicBoolean(true);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		ClientObjectStore.beforePublish = () -> {
			if (!firstPublish.compareAndSet(true, false)) return;
			collected.countDown();
			try {
				if (!release.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("The open publish was never released");
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		};
		try {
			Thread opener = new Thread(() -> publish(storage, failure), "open-publish");
			opener.start();
			assertTrue(collected.await(10, TimeUnit.SECONDS));
			Thread committer = new Thread(() -> commit(storage, commitHash, failure), "commit-publish");
			committer.start();
			committer.join(2_000);
			release.countDown();
			opener.join(10_000);
			committer.join(10_000);
			assertTrue(!opener.isAlive() && !committer.isAlive());
			assertNull(failure.get(), () -> "A publisher failed: " + failure.get());
			Set<String> receipt = receipt(storage);
			assertTrue(receipt.contains(openHash));
			assertTrue(receipt.containsAll(Set.of(openHash, commitHash)));
			assertTrue(Files.exists(storage.objectFile(commitHash)));
		} finally {
			ClientObjectStore.beforePublish = null;
			release.countDown();
		}
	}

	private static void publish(ClientStorage storage, AtomicReference<Throwable> failure) {
		try {
			ClientObjectStore.publishOwnership(storage);
		} catch (Throwable e) {
			failure.set(e);
		}
	}

	private static void commit(ClientStorage storage, String hash, AtomicReference<Throwable> failure) {
		try {
			ClientStorageMutation.run(storage, () -> {
				InstanceTree tree = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/commit.jar", hash, "commit".length())));
				ClientStateJournal.open(storage).append(tree, ClientStateJournal.Kind.UPDATE, "", "commit");
				ClientObjectStore.publishOwnership(storage);
				return null;
			});
		} catch (Throwable e) {
			failure.set(e);
		}
	}

	private static Set<String> receipt(ClientStorage storage) throws Exception {
		Path receipt = storage.dataLocation().layout().objectOwnersDirectory().resolve(storage.dataLocation().ownerId() + ".client.json");
		return Set.copyOf(ConfigTools.read(receipt, StorageJsons.ObjectOwnershipFields.class).orElseThrow().objectHashes);
	}

	// ---- generated copy index ----

	private static final String CONTENT_TOKEN = HashUtils.sha1("generation");
	private static final String SELECTION_DIGEST = HashUtils.sha1("selection");

	@Test
	void stateWrittenInAForgottenFormatReadsEmpty() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("forgotten-game"), temporaryDirectory.resolve("forgotten-data"));
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\":2,\"generatedCopies\":[]}", StandardCharsets.UTF_8);
		assertFalse(GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST).hasBundle());
	}

	@Test
	void legacyPerIdentityTreeIsImportedOnceAtInitialization() throws Exception {
		seedLegacyTree();
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("legacy-game"), temporaryDirectory.resolve("legacy-data"));
		GeneratedCopyState state = GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST);
		assertEquals(HashUtils.sha1("nested"), state.bundleSha1());
		assertEquals(1, state.bundleSize());
		assertFalse(Files.exists(storage.generatedCopiesDirectory()));
		assertTrue(Files.exists(storage.runtimeFile()));
	}

	@Test
	void aLegacyTreeWithTwoSelectionsKeepsTheOneTheActivePointerCommittedUnder() throws Exception {
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main"));
		String appliedDigest = UpdateTransaction.digest(applied);
		Path game = temporaryDirectory.resolve("two-selections-game");
		Path legacy = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(legacy);
		Files.writeString(legacy.resolve(SELECTION_DIGEST + ".json"), legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
		Files.writeString(legacy.resolve(appliedDigest + ".json"), legacyDocument(FIRST_PACK, appliedDigest, HashUtils.sha1("applied"), "mods/applied.jar", 3), StandardCharsets.UTF_8);
		Path activeState = game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE);
		Files.createDirectories(activeState.getParent());
		ClientStorageJsons.ClientGenerationStateFields state = new ClientStorageJsons.ClientGenerationStateFields();
		state.modpackId = FIRST_PACK;
		state.contentToken = CONTENT_TOKEN;
		state.ownershipLedger = OwnershipLedger.empty(FIRST_PACK).toFields();
		state.selection = SelectionJsons.SelectionFields.from(applied);
		ConfigTools.writeAtomic(activeState, state);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("two-selections-data"));
		assertEquals(HashUtils.sha1("applied"), GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, appliedDigest).bundleSha1());
		assertEquals(3, GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, appliedDigest).bundleSize());
		assertFalse(GeneratedCopyState.read(storage, FIRST_PACK, CONTENT_TOKEN, SELECTION_DIGEST).hasBundle());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
	}

	@Test
	void theLegacyTreeImportDoesNotDropAnotherPacksEntry() throws Exception {
		Path game = temporaryDirectory.resolve("other-pack-game");
		Path legacy = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(legacy);
		Files.writeString(legacy.resolve(SELECTION_DIGEST + ".json"), legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
		String otherSelection = HashUtils.sha1("other-selection");
		Path other = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(SECOND_PACK).resolve(CONTENT_TOKEN).resolve(otherSelection + ".json");
		Files.createDirectories(other.getParent());
		Files.writeString(other, legacyDocument(SECOND_PACK, otherSelection, HashUtils.sha1("other-nested"), "mods/other.jar", 2), StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("other-pack-data"));
		assertEquals(2, GeneratedCopyState.loadAll(storage).size());
		assertEquals(HashUtils.sha1("other-nested"), GeneratedCopyState.read(storage, SECOND_PACK, CONTENT_TOKEN, otherSelection).bundleSha1());
		assertEquals(2, GeneratedCopyState.read(storage, SECOND_PACK, CONTENT_TOKEN, otherSelection).bundleSize());
	}

	@Test
	void asideLeftoversNeverBlockTheOwnershipSweep() throws Exception {
		Path game = temporaryDirectory.resolve("aside-game");
		Path generation = game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN);
		Files.createDirectories(generation);
		Files.writeString(generation.resolve(HashUtils.sha1("gone") + ".json.corrupt-1757000000000"), "{}", StandardCharsets.UTF_8);
		Files.writeString(generation.resolve(".state.json.leftover.tmp"), "{}", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("aside-data"));
		ClientObjectStore.publishOwnership(storage);
		assertTrue(Files.exists(generation));
	}

	@Test
	void aLostIndexIsRebuiltForTheActiveGenerationAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("rebuild-game"), temporaryDirectory.resolve("rebuild-data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		String appliedDigest = UpdateTransaction.digest(target.selection().intent());
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\":1,\"generatedCopies\":[{\"schemaVersion\":1,\"modpackId\":\"" + target.manifest().modpackId() + "\",\"contentToken\":\""
				+ target.packTarget().contentToken() + "\",\"selectionDigest\":\"" + appliedDigest + "\",\"entries\":[{\"logicalPath\":\"mods/automodpack-generated.jar\",\"sha1\":\""
				+ HashUtils.sha1("stale-bundle") + "\",\"size\":7}]}]}", StandardCharsets.UTF_8);
		GeneratedCopyState.rebuildActive(storage);
		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), appliedDigest);
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
		SelectionIntent applied = new SelectionIntent(Set.of("main"), Set.of(), ClientPlatform.LINUX);
		assertEquals(rebuilt, GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(applied)));
	}

	@Test
	void aRecordUnderASupersededSelectionDigestIsRebuiltAtBoot() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("superseded-game"), temporaryDirectory.resolve("superseded-data"));
		SelectedModpackTarget target = UpdateTestFixtures.target(storage, "mods/managed.jar", "mod", false, HashUtils.sha1("managed"), 1);
		Path bundle = storage.gamePath(ModpackPathPolicy.generatedBundlePath());
		Files.createDirectories(bundle.getParent());
		byte[] bundleBytes = "generated-bundle".getBytes(StandardCharsets.UTF_8);
		Files.write(bundle, bundleBytes);
		storage.writeActiveState(target.document(), target.selection().intent());
		GeneratedCopyState.fromCopies(target.manifest().modpackId(), target.packTarget().contentToken(), HashUtils.sha1("rc7-selection"), List.of()).write(storage);
		GeneratedCopyState.rebuildActive(storage);
		GeneratedCopyState rebuilt = GeneratedCopyState.read(storage, target.manifest().modpackId(), target.packTarget().contentToken(), UpdateTransaction.digest(target.selection().intent()));
		assertEquals(HashUtils.sha1(bundleBytes), rebuilt.bundleSha1());
		assertEquals(bundleBytes.length, rebuilt.bundleSize());
		assertEquals(1, GeneratedCopyState.loadAll(storage).size());
	}

	private void seedLegacyTree() throws IOException {
		Path legacy = temporaryDirectory.resolve("legacy-game").resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(FIRST_PACK).resolve(CONTENT_TOKEN).resolve(SELECTION_DIGEST + ".json");
		Files.createDirectories(legacy.getParent());
		Files.writeString(legacy, legacyDocument(FIRST_PACK, SELECTION_DIGEST, HashUtils.sha1("nested"), "mods/nested.jar", 1), StandardCharsets.UTF_8);
	}

	private static String legacyDocument(String modpackId, String selectionDigest, String nestedHash, String logicalPath, long size) {
		return "{\"schemaVersion\":1,\"modpackId\":\"" + modpackId + "\",\"contentToken\":\"" + CONTENT_TOKEN + "\",\"selectionDigest\":\"" + selectionDigest
				+ "\",\"entries\":[{\"logicalPath\":\"" + logicalPath + "\",\"sha1\":\"" + nestedHash + "\",\"size\":" + size + "}]}";
	}

	// ---- head and journal mirrors ----

	@Test
	void firstSwapCreatesTheHistoryPackDirectoryAndConsumesTheFetchedFile() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		Path fetched = fetchedHead(storage, "first-pack");
		assertFalse(Files.exists(storage.historyHeadFile(FIRST_PACK).getParent()));
		mirror.replaceHeadFrom(fetched);
		assertEquals(headJson("first-pack"), Files.readString(storage.historyHeadFile(FIRST_PACK), StandardCharsets.UTF_8));
		assertFalse(Files.exists(fetched));
	}

	@Test
	void installedSha1VouchesForTheMirrorBytesWhileTheUpdateIsStillPending() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		assertNull(mirror.installedHeadSha1(FIRST_PACK));
		Path fetched = fetchedHead(storage, "not-yet-applied");
		mirror.replaceHeadFrom(fetched);
		assertNull(storage.readActiveState());
		assertEquals(HashUtils.getHash(storage.historyHeadFile(FIRST_PACK)), mirror.installedHeadSha1(FIRST_PACK));
	}

	@Test
	void unreadableMirrorReadsAsAbsentAndIsSetAside() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		mirror.replaceHeadFrom(fetchedHead(storage, "soon-corrupt"));
		Files.writeString(storage.historyHeadFile(FIRST_PACK), "{not a head document", StandardCharsets.UTF_8);
		assertNull(mirror.headDocument(FIRST_PACK));
		assertTrue(Files.exists(asideEvidence(storage)));
	}

	@Test
	void missingMirrorReadsEmptyAndReplaceFromInstallsTheFetchedReplica() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		String headToken = sha1("head-content");
		Path fetched = fetchedJournal(storage, headToken, sha1("older-content"));
		assertTrue(mirror.lastJournalToken(FIRST_PACK).isEmpty());
		assertTrue(mirror.journalEntries(FIRST_PACK).isEmpty());
		mirror.replaceJournalFrom(FIRST_PACK, fetched);
		assertEquals(headToken, mirror.lastJournalToken(FIRST_PACK).orElseThrow());
		assertEquals(2, mirror.journalEntries(FIRST_PACK).size());
		assertFalse(Files.exists(fetched));
	}

	@Test
	void unreadableJournalMirrorIsSetAsideAndReadsEmpty() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		Path fetched = fetchedJournal(storage, sha1("new-head"), sha1("older-content"));
		mirror.replaceJournalFrom(FIRST_PACK, fetched);
		Files.writeString(storage.historyJournalFile(FIRST_PACK), "{not a journal", StandardCharsets.UTF_8);
		assertTrue(mirror.journalEntries(FIRST_PACK).isEmpty());
		Path journal = storage.historyJournalFile(FIRST_PACK);
		assertFalse(Files.exists(journal));
		try (var siblings = Files.list(journal.getParent())) {
			assertTrue(siblings.anyMatch(path -> path.getFileName().toString().contains(DurableFiles.CORRUPT_ASIDE_MARKER)));
		}
	}

	@Test
	void replaceFromRefusesAFetchedFileThatIsNotAJournal() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		Path garbage = Files.createTempFile(storage.gameDirectory(), "journal-", ".temp");
		Files.writeString(garbage, "definitely not jsonl", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> mirror.replaceJournalFrom(FIRST_PACK, garbage));
		assertFalse(Files.exists(storage.historyJournalFile(FIRST_PACK)));
		assertTrue(mirror.journalEntries(FIRST_PACK).isEmpty());
	}

	@Test
	void journalMemoDetectsAReplacementThatKeepsTheSizeAndModificationTime() throws Exception {
		ClientStorage storage = storage();
		ClientGenerationStore mirror = new ClientGenerationStore(storage);
		String firstHead = sha1("head-first");
		String secondHead = sha1("head-second");
		String older = sha1("older-content");
		mirror.replaceJournalFrom(FIRST_PACK, fetchedJournal(storage, firstHead, older));
		Path journal = storage.historyJournalFile(FIRST_PACK);
		BasicFileAttributes before = Files.getFileAttributeView(journal, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS).readAttributes();
		Assumptions.assumeTrue(before.fileKey() != null, "This filesystem reports no file key; the Windows fallback keys on size and modification time");
		assertEquals(firstHead, mirror.lastJournalToken(FIRST_PACK).orElseThrow());

		Path replacement = fetchedJournal(storage, secondHead, older);
		assertEquals(before.size(), Files.size(replacement), "the replacement must keep the exact byte length");
		Files.setLastModifiedTime(replacement, before.lastModifiedTime());
		Files.move(replacement, journal, StandardCopyOption.REPLACE_EXISTING);
		assertEquals(before.lastModifiedTime(), Files.getLastModifiedTime(journal));

		assertEquals(secondHead, mirror.lastJournalToken(FIRST_PACK).orElseThrow(), "a replaced mirror with the old size and modification time must be parsed again");
	}

	// ---- helpers ----

	private ClientStorage storage() throws Exception {
		return storage("game", temporaryDirectory.resolve("data"));
	}

	private ClientStorage storage(String gameName, Path dataDirectory) throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve(gameName), dataDirectory);
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	private static String store(ClientStorage storage, String content) throws Exception {
		return store(storage, content.getBytes(StandardCharsets.UTF_8));
	}

	private static String store(ClientStorage storage, byte[] bytes) throws Exception {
		Path temporary = Files.createTempFile(storage.stagingDirectory(), "object-", ".tmp");
		Files.write(temporary, bytes);
		String hash = HashUtils.getHash(temporary);
		Path destination = storage.objectFile(hash);
		Files.createDirectories(destination.getParent());
		if (Files.exists(destination)) Files.delete(temporary);
		else Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
		return hash;
	}

	private static GroupManifest withOptionalGroup(String modpackId, Map<String, String> main, Map<String, String> extra) {
		TreeMap<String, GroupManifest.Group> groups = new TreeMap<>();
		groups.put("main", group(GroupSelectionMode.REQUIRED, main));
		if (!extra.isEmpty()) groups.put("extra", group(GroupSelectionMode.OPTIONAL, extra));
		return new GroupManifest(modpackId, "Test optional groups", "", "", "", "", Map.of(), groups);
	}

	private static GroupManifest.Group group(GroupSelectionMode mode, Map<String, String> contents) {
		TreeMap<String, GroupManifest.GroupFile> files = new TreeMap<>();
		contents.forEach((path, content) -> files.put(path, new GroupManifest.GroupFile(content.length(), false, sha1(content), null)));
		return new GroupManifest.Group("", "", "", mode, new TreeSet<>(), Set.of(), files);
	}

	private static PackDocument republished(String modpackId, String hash, long size, Instant createdAt) {
		return republished(modpackId, "mods/test.jar", hash, size, createdAt);
	}

	private static PackDocument republished(String modpackId, String path, String hash, long size, Instant createdAt) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of(path, file)));
		GroupManifest manifest = new GroupManifest(modpackId, "Test republished", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		return PackDocument.create(manifest, TestPacks.policySha1(manifest), createdAt, null);
	}

	private static void appendEntry(ClientStorage storage, PackDocument document) throws IOException {
		Journal journal = Journal.open(storage.historyJournalFile(document.manifest().modpackId()));
		journal.append(new JournalEntry(journal.isEmpty() ? 1 : journal.head().seq() + 1, document.contentToken(), document.policySha1(), document.createdAt(), "",
				JournalEntry.NO_RESTORE, List.of()));
	}

	private static void writeHead(ClientStorage storage, String modpackId, PackDocument document) throws IOException {
		GenerationJsons.HeadDocumentFields head = new GenerationJsons.HeadDocumentFields();
		head.contentToken = document.contentToken();
		head.policySha1 = document.policySha1();
		head.journalHead = 1;
		ConfigTools.writeAtomic(storage.historyHeadFile(modpackId), head);
	}

	private static PackDocument document(String modpackId, String hash, long size, Instant createdAt) {
		return document(modpackId, hash, size, createdAt, null);
	}

	private static PackDocument document(String modpackId, String hash, long size, Instant createdAt, PackDocument parent) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/test.jar", file)));
		GroupManifest manifest = new GroupManifest(modpackId, "Test", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		return PackDocument.create(manifest, TestPacks.policySha1(manifest), createdAt, parent == null ? null : parent.ownershipLedger());
	}

	private static GroupManifest manifest(String hash, long size) {
		return manifest(FIRST_PACK, hash, size);
	}

	private static GroupManifest manifest(String modpackId, String hash, long size) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/test.jar", file)));
		return new GroupManifest(modpackId, "", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
	}

	private static void writeMirror(ClientStorage storage, JournalEntry.Change... changes) throws Exception {
		Path fetched = Files.createTempFile(storage.gameDirectory(), "fetched-journal-", ".jsonl");
		Journal journal = Journal.open(fetched);
		journal.append(new JournalEntry(1, HashUtils.sha1("test-token".getBytes(StandardCharsets.UTF_8)), HashUtils.sha1("test-policy".getBytes(StandardCharsets.UTF_8)), TestPacks.CREATED, "Crafted",
				JournalEntry.NO_RESTORE, List.of(changes)));
		new ClientGenerationStore(storage).replaceJournalFrom(FIRST_PACK, fetched);
	}

	private Path fetchedHead(ClientStorage storage, String contentTokenSeed) throws IOException {
		Files.createDirectories(storage.modsDirectory());
		return Files.writeString(storage.modsDirectory().resolve("fetched-head.json"), headJson(contentTokenSeed), StandardCharsets.UTF_8);
	}

	private static String headJson(String contentTokenSeed) {
		GroupManifest manifest = TestPacks.manifest("head mirror test", "config/example.txt", contentTokenSeed);
		return ConfigTools.GSON.toJson(TestPacks.head(manifest));
	}

	private static Path asideEvidence(ClientStorage storage) throws IOException {
		try (var files = Files.list(storage.historyHeadFile(FIRST_PACK).getParent())) {
			return files.filter(path -> path.getFileName().toString().contains(".corrupt-")).findFirst().orElseThrow();
		}
	}

	private static Path fetchedJournal(ClientStorage storage, String headToken, String olderToken) throws IOException {
		Path file = Files.createTempFile(storage.gameDirectory(), "fetched-journal-", ".jsonl");
		Journal journal = Journal.open(file);
		journal.append(new JournalEntry(1, olderToken, sha1("policy-one"), TestPacks.CREATED, "First", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("mods/test.jar", null, 0, olderToken, 1))));
		journal.append(new JournalEntry(2, headToken, sha1("policy-two"), TestPacks.CREATED, "Second", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("mods/test.jar", olderToken, 1, headToken, 1))));
		return file;
	}

	private static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}
}
