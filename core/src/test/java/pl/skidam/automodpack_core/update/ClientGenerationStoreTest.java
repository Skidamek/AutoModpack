package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.FIRST_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.SECOND_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.sha1;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.fs.VerifiedFileTransfer;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.StateHistory.CleanUpChoice;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/**
 * The per-pack generation mirror: active state, rollback targets and their journal lineage, detachment, compaction, and
 * hosting the installed generation.
 */
class ClientGenerationStoreTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aMutatedReadCannotCorruptTheNextRead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(new ActivePointer(document, SelectionIntent.ofEnabled(Set.of("main"))));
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
		assertEquals(
				document.contentToken(),
				new ClientGenerationStore(storage).activeDocument().orElseThrow().contentToken());
	}

	@Test
	void reconstructsTheActiveTargetFromMirrorCasAndActiveState() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		assertTrue(new ClientGenerationStore(storage).activeDocument().isEmpty());
		storage.writeActiveState(new ActivePointer(document, null));
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
		assertEquals(document, target.document());
		assertEquals(SelectionIntent.ofEnabled(Set.of("main")), target.selection().intent());
		assertEquals(document.contentToken(), target.flatTarget().contentToken);
		assertEquals(document.ownershipLedger(), target.document().ownershipLedger());
	}

	@Test
	void aDeactivatedPackOwnsOnlyItsOwnBytes() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		PackDocument document = republished(
				FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		String fetched = store(storage, "fetched-only");
		TestPacks
				.stageGeneration(storage, republished(SECOND_PACK, "mods/fetched.jar", fetched, 12, TestPacks.CREATED));
		var owned = new ClientGenerationStore(storage).packOwnedFiles();
		assertTrue(owned.owns("mods/test.jar", hash));
		assertFalse(
				owned.owns("mods/test.jar", HashUtils.sha1("edited by the player".getBytes(StandardCharsets.UTF_8))));
		assertFalse(owned.owns("mods/fetched.jar", fetched));
	}

	@Test
	void anInstanceRunningAPackHasNoOwnedFiles() throws Exception {
		ClientStorage storage = storage();
		PackDocument applied = TestPacks
				.document(withOptionalGroup(FIRST_PACK, Map.of("mods/test.jar", "pack-jar"), Map.of()));
		TestPacks.stageGeneration(storage, applied);
		storage.writeActiveState(new ActivePointer(applied, null));
		assertThrows(IOException.class, () -> new ClientGenerationStore(storage).packOwnedFiles());
	}

	@Test
	void aRemovedPacksHeldFilesStayOwnedButThePlayersFilesItKeptDoNot() throws Exception {
		ClientStorage storage = storage();
		String packBytes = HashUtils.sha1("written by the pack".getBytes(StandardCharsets.UTF_8));
		String playerBytes = HashUtils.sha1("the player's own".getBytes(StandardCharsets.UTF_8));
		InstanceTree.TrackedFile player = new InstanceTree.TrackedFile(
				UpdatePlan.Root.GAME_DIR, "", "config/player.txt", playerBytes, 16);
		InstanceTree before = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(player));
		InstanceTree installed = InstanceTree.of(
				InstanceTree.LiveIdentity.empty(),
				List.of(
						player, new InstanceTree.TrackedFile(
								UpdatePlan.Root.PROJECTION, "", "config/pack.txt", packBytes, 19)));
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
		storage.writeActiveState(new ActivePointer(document, applied));
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main", "extra")));
		assertEquals(applied, new ClientGenerationStore(storage).appliedSelection(FIRST_PACK).orElseThrow());
		assertEquals(
				applied,
				new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
						.orElseThrow()
						.selection()
						.intent());
		storage.writeActiveState(new ActivePointer(document, null));
		assertEquals(
				SelectionIntent.ofEnabled(Set.of("main", "extra")),
				new ClientGenerationStore(storage).appliedSelection(FIRST_PACK).orElseThrow());
	}

	@Test
	void reconstructsTheActiveDefaultTargetWithoutStoredSelection() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "default-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(new ActivePointer(document, null));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
		assertEquals(document, target.document());
		assertNull(target.expectedPriorIntent());
		assertEquals(Set.of("main"), target.selection().selectedGroups());
	}

	@Test
	void declaringDetachmentDoesNotUnprotectAFileBehindAJunction() throws Exception {
		Assumptions.assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		ClientStorage storage = storage();
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path kept = Files.writeString(outside.resolve("kept.txt"), "outside", StandardCharsets.UTF_8);
		ImmutableFiles.protect(kept);
		assertTrue(ImmutableFiles.isProtected(kept));
		Files.createDirectories(storage.activeDirectory());
		assertEquals(0, mklinkJunction(storage.activeDirectory().resolve("escape"), outside));
		new ProjectionOwnership(storage).declareDetached(FIRST_PACK);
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
		storage.writeActiveState(new ActivePointer(document, null));
		Path activeFile = storage.activePath("config/kept.txt");
		Files.createDirectories(activeFile.getParent());
		VerifiedFileTransfer.publish(
				VerifiedFileTransfer.Request.of(
						object, activeFile, bytes.length, hash, VerifiedFileTransfer.How.LINK,
						VerifiedFileTransfer.Collision.REPLACE, VerifiedFileTransfer.Protection.IMMUTABLE));
		assertTrue(ImmutableFiles.isProtected(object));
		assertTrue(ImmutableFiles.isProtected(activeFile));
		new ProjectionOwnership(storage).declareDetached(FIRST_PACK);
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
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)),
				Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(new ActivePointer(first, null));
		PackDocument newest = new ClientGenerationStore(storage).newestDocument(FIRST_PACK);
		assertEquals(second.contentToken(), newest.contentToken());
		assertEquals(second.ownershipLedger(), newest.ownershipLedger());
	}

	@Test
	void rebuildsARollbackTargetDocumentFromItsMirrorEntry() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)),
				Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(new ActivePointer(second, null));
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackMirror mirror = new PackMirror(storage);
		List<JournalEntry> entries = mirror.journalEntries(FIRST_PACK);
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
		ClientObjectStore.storeObject(
				storage, second.policySha1(),
				ConfigTools.GSON.toJson(second.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		appendEntry(storage, first);
		appendEntry(storage, second);
		storage.writeActiveState(new ActivePointer(second, null));
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
		assertEquals(second.policySha1(), target.document().policySha1());
		assertEquals(second.createdAt(), target.document().createdAt());
	}

	@Test
	void aPlayersEditOfAFileAnUncommittedUpdateWroteStaysOut() throws Exception {
		ClientStorage storage = storage();
		String config = "config/new.toml";
		String pack = store(storage, "pack-config");
		GroupManifest manifest = GroupManifestValidator
				.validate(UpdateTestFixtures.fields(config, "config", true, pack, 11));
		PackDocument next = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, next);
		SelectedModpackTarget target = SelectedModpackTarget.prepare(
				next, SelectionIntent.ofEnabled(Set.of("main")), SelectionIntent.ofEnabled(Set.of("main")),
				ClientPlatform.LINUX);
		UpdatePlan plan = UpdateTestFixtures.plan(
				target, List
						.of(
								PlanRows.operation(
										UpdatePlan.Root.GAME_DIR, config, UpdatePlan.OperationType.INSTALL_OBJECT, pack,
										11, null),
								PlanRows.operation(
										UpdatePlan.Root.PROJECTION, config, UpdatePlan.OperationType.INSTALL_OBJECT,
										pack, 11, null))
						.stream()
						.sorted(UpdatePlan.FileEdit.ORDER)
						.toList(),
				List.of(
						PlanRows.projected(UpdatePlan.Root.PROJECTION, config, true, pack, 11),
						PlanRows.projected(UpdatePlan.Root.GAME_DIR, config, true, pack, 11)));
		UpdateTransaction transaction = UpdateTestFixtures.createTransaction(storage, plan, target);
		new UpdateJournal(storage).write(transaction, UpdateTransaction.Phase.PREPARING);
		Files.createDirectories(storage.gamePath(config).getParent());
		Files.writeString(storage.gamePath(config), "edited by the player", StandardCharsets.UTF_8);
		assertTrue(new ClientGenerationStore(storage).packOwnedFiles().owns(config, sha1("edited by the player")));

		assertInstanceOf(UpdateCommit.Applied.class, new UpdateCommit(storage).run(new UpdateCommit.Recover()));
		assertThrows(
				IOException.class, () -> new ClientGenerationStore(storage).packOwnedFiles(),
				"an instance running a pack generates none");
	}

	@Test
	void anUnreadablePendingUpdateLeavesOutEveryPathAMirroredPackShipsAndStaysInPlace() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		TestPacks.stageGeneration(
				storage, republished(
						FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED));
		assertFalse(
				new ClientGenerationStore(storage).packOwnedFiles().owns("mods/test.jar", sha1("the player's own")));
		Files.writeString(storage.transactionFile(), "{", StandardCharsets.UTF_8);
		assertTrue(new ClientGenerationStore(storage).packOwnedFiles().owns("mods/test.jar", sha1("the player's own")));
		assertEquals("{", Files.readString(storage.transactionFile(), StandardCharsets.UTF_8));
	}

	@Test
	void aMirrorWithoutItsDocumentsIsSkippedWhenThePendingUpdateCannotBeRead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "pack-jar");
		TestPacks.stageGeneration(
				storage, republished(
						FIRST_PACK, "mods/test.jar", hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED));
		PackDocument fetched = republished(
				SECOND_PACK, "mods/fetched.jar", store(storage, "fetched-only"), 12, TestPacks.CREATED);
		TestPacks.stageGeneration(storage, fetched);
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(fetched.policySha1())));
		assertTrue(Files.deleteIfExists(storage.generationRecordFile(SECOND_PACK, fetched.policySha1())));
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
		new UpdateJournal(journal).write(
				UpdateTestFixtures.createTransaction(
						storage,
						UpdateTestFixtures.plan(
								target,
								List.of(
										PlanRows.operation(
												UpdatePlan.Root.PROJECTION, "mods/old.jar",
												UpdatePlan.OperationType.INSTALL_OBJECT, old, 7, null)),
								List.of(PlanRows.projected(UpdatePlan.Root.PROJECTION, "mods/old.jar", true, old, 7))),
						target),
				UpdateTransaction.Phase.PREPARING);
		byte[] pending = Files.readAllBytes(journal);
		assertNotNull(new UpdateJournal(journal).observe());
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
			new UpdateJournal(journal).observe();
			retire.join();
		}
		assertNull(new UpdateJournal(journal).observe());
	}

	@Test
	void aWaitingTrackBelongsOnlyToThePolicyGenerationNamedByTheHead() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "shared-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument first = document(FIRST_PACK, hash, size, Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = republished(FIRST_PACK, hash, size, Instant.parse("2026-01-02T00:00:00Z"));
		ClientObjectStore.storeObject(
				storage, first.policySha1(),
				ConfigTools.GSON.toJson(first.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		ClientObjectStore.storeObject(
				storage, second.policySha1(),
				ConfigTools.GSON.toJson(second.manifest().toFields()).getBytes(StandardCharsets.UTF_8));
		appendEntry(storage, first);
		appendEntry(storage, second);
		String trackSha1 = store(storage, "waiting-track");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(second.manifest());
		head.policySha1 = second.policySha1();
		head.waitingMusicSha1 = trackSha1;
		Durable.unique(
				storage.historyHeadFile(FIRST_PACK), GenerationJsons.HeadDocumentFields.class,
				"Server generation projection").write(head);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackMirror mirror = new PackMirror(storage);
		List<JournalEntry> entries = mirror.journalEntries(FIRST_PACK);
		assertEquals("", generations.document(FIRST_PACK, entries.get(0)).waitingMusicSha1());
		assertEquals(trackSha1, generations.document(FIRST_PACK, entries.get(1)).waitingMusicSha1());
	}

	@Test
	void marksARollbackTargetRestorableOnlyWhenEveryTreeObjectIsAvailableLocally() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)),
				Instant.parse("2026-01-02T00:00:00Z"), first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(new ActivePointer(second, null));
		PackMirror mirror = new PackMirror(storage);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = mirror.journalEntries(FIRST_PACK);
		assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(0)));
		assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(1)));
		Files.delete(storage.objectFile(firstHash));
		assertFalse(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(0)));
		Files.createDirectories(storage.gamePath("mods/test.jar").getParent());
		Files.writeString(storage.gamePath("mods/test.jar"), "first-object", StandardCharsets.UTF_8);
		assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(0)));
		assertTrue(Files.deleteIfExists(storage.generationRecordFile(FIRST_PACK, first.policySha1())));
		assertFalse(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(0)));
	}

	@Test
	void theInstalledGenerationSurvivesLosingItsContentAddressedPolicyCopy() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(new ActivePointer(document, null));
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(document.policySha1())));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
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
		storage.writeActiveState(new ActivePointer(second, null));
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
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
		storage.writeActiveState(new ActivePointer(document, null));
		Path pointer = storage.stateFile();
		ClientStorageJsons.ClientStateFields schema1 = new ClientStorageJsons.ClientStateFields();
		schema1.active = new ClientStorageJsons.ClientGenerationStateFields();
		schema1.active.modpackId = document.manifest().modpackId();
		schema1.active.contentToken = document.contentToken();
		schema1.active.ownershipLedger = document.ownershipLedger().toFields();
		schema1.active.createdAt = document.createdAt().toString();
		Files.writeString(pointer, ConfigTools.GSON.toJson(schema1), StandardCharsets.UTF_8);
		SelectedModpackTarget target = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.LINUX)
				.orElseThrow();
		assertEquals(document.manifest(), target.document().manifest());
	}

	@Test
	void rejectsAPointerWhoseCarriedManifestIsNotItsOwnGeneration() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		long size = Files.size(storage.objectFile(hash));
		PackDocument document = document(FIRST_PACK, hash, size, TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		storage.writeActiveState(new ActivePointer(document, null));
		Path pointer = storage.stateFile();
		GroupManifest.GroupFile other = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/other.jar", other)));
		GroupManifest wrong = new GroupManifest(
				FIRST_PACK, "Test", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		ClientStorageJsons.ClientStateFields schema1 = new ClientStorageJsons.ClientStateFields();
		schema1.active = new ClientStorageJsons.ClientGenerationStateFields();
		schema1.active.modpackId = document.manifest().modpackId();
		schema1.active.contentToken = document.contentToken();
		schema1.active.ownershipLedger = document.ownershipLedger().toFields();
		schema1.active.manifest = wrong.toFields();
		schema1.active.createdAt = document.createdAt().toString();
		Files.writeString(pointer, ConfigTools.GSON.toJson(schema1), StandardCharsets.UTF_8);
		assertThrows(IOException.class, storage::readActiveState);
	}

	@Test
	void forgetModpackDeletesOnlyTheInactivePacksRetainedState() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(
				SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		PackLifecycle lifecycle = new PackLifecycle(storage);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		storage.writeActiveState(new ActivePointer(second, null));
		String overlayHash = store(storage, "edit");
		OverlayRows.putLegacy(
				storage, FIRST_PACK, "config/options.txt", overlayHash, "edit".getBytes(StandardCharsets.UTF_8).length);
		Files.createDirectories(storage.connectionFile(FIRST_PACK).getParent());
		Files.writeString(
				storage.connectionFile(FIRST_PACK).getParent().resolve("connection.json"), "{}",
				StandardCharsets.UTF_8);
		lifecycle.forgetModpack(FIRST_PACK);
		assertEquals(List.of(SECOND_PACK), generations.installedPackIds());
		assertTrue(storage.readOverlayRows(FIRST_PACK).isEmpty());
		assertFalse(Files.exists(storage.connectionFile(FIRST_PACK).getParent()));
		assertTrue(storage.selections().get(FIRST_PACK).isEmpty());
		assertFalse(Files.exists(storage.objectFile(firstHash)));
		assertTrue(Files.exists(storage.objectFile(secondHash)));
		assertNotNull(generations.newestDocument(SECOND_PACK));
		assertEquals(second.contentToken(), storage.readActiveState().contentToken);
		assertThrows(IOException.class, () -> lifecycle.forgetModpack(SECOND_PACK));
	}

	@Test
	void listingListsOnlyConsentedPacksAndStillFailsLoudlyOnCorruptGenerations() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(
				SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		assertTrue(generations.installedPackIds().isEmpty());
		Files.writeString(
				storage.generationRecordFile(FIRST_PACK, first.policySha1()), "{not a record", StandardCharsets.UTF_8);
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
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(document.policySha1())));
		assertTrue(Files.deleteIfExists(storage.generationRecordFile(FIRST_PACK, document.policySha1())));
		MissingGenerationContentException failure = assertThrows(
				MissingGenerationContentException.class,
				() -> new ClientGenerationStore(storage).newestDocument(FIRST_PACK));
		assertTrue(failure.getMessage().contains(document.contentToken()));
		assertTrue(failure.getMessage().contains("not retained"));
		assertFalse(failure.getMessage().contains("never reaches"));
	}

	@Test
	void newestDocumentSkipsAnUnwitnessedMiddlePolicy() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		String secondHash = store(storage, "second-object");
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)),
				Instant.parse("2026-01-02T00:00:00Z"), first);
		String thirdHash = store(storage, "third-object");
		PackDocument third = document(
				FIRST_PACK, thirdHash, Files.size(storage.objectFile(thirdHash)), Instant.parse("2026-01-03T00:00:00Z"),
				second);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		TestPacks.stageGeneration(storage, third);
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(second.policySha1())));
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
	void cleanUpReclaimsNeverConsentedFetchesWhole() throws Exception {
		ClientStorage storage = storage();
		String keptHash = store(storage, "kept-object");
		String fetchedHash = store(storage, "fetched-object");
		PackDocument kept = document(FIRST_PACK, keptHash, Files.size(storage.objectFile(keptHash)), TestPacks.CREATED);
		PackDocument fetched = document(
				SECOND_PACK, fetchedHash, Files.size(storage.objectFile(fetchedHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, kept);
		TestPacks.stageGeneration(storage, fetched);
		storage.writeActiveState(new ActivePointer(kept, null));
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		ClientObjectStore.PruneResult result = StateHistory.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		assertEquals(List.of(FIRST_PACK), generations.installedPackIds());
		assertFalse(Files.exists(storage.historyPackDirectory(SECOND_PACK)));
		assertTrue(Files.exists(storage.objectFile(keptHash)));
		assertFalse(Files.exists(storage.objectFile(fetchedHash)));
		assertFalse(Files.exists(storage.objectFile(fetched.policySha1())));
		assertEquals(2, result.deletedObjectCount());
	}

	@Test
	void decliningAnAdvanceDetachesUntilAnExplicitAttach() throws Exception {
		ClientStorage storage = storage();
		String activeHash = store(storage, "active-object");
		String newerHash = store(storage, "newer-object");
		PackDocument active = document(
				FIRST_PACK, activeHash, Files.size(storage.objectFile(activeHash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, active);
		storage.writeActiveState(new ActivePointer(active, null));
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		ProjectionOwnership ownership = new ProjectionOwnership(storage);
		ownership.detachOnDeclinedAdvance(FIRST_PACK, active.contentToken());
		assertFalse(storage.isDetached(FIRST_PACK));
		ownership.detachOnDeclinedAdvance(FIRST_PACK, newerHash);
		assertTrue(storage.isDetached(FIRST_PACK));
		assertTrue(generations.headMatchesActive(FIRST_PACK, active.contentToken()));
		assertTrue(storage.isDetached(FIRST_PACK));
		assertFalse(generations.headMatchesActive(FIRST_PACK, newerHash));
		storage.setDetached(FIRST_PACK, false);
		assertFalse(storage.isDetached(FIRST_PACK));
	}

	@Test
	void detachmentSurvivesRepublishingTheSamePackAndNeverLeavesTheActiveState() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(
				SECOND_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED);
		ProjectionOwnership ownership = new ProjectionOwnership(storage);
		ownership.detachOnDeclinedAdvance(FIRST_PACK, firstHash);
		assertFalse(storage.isDetached(FIRST_PACK));
		TestPacks.stageGeneration(storage, first);
		storage.writeActiveState(new ActivePointer(first, null));
		ownership.detachOnDeclinedAdvance(FIRST_PACK, secondHash);
		assertTrue(storage.isDetached(FIRST_PACK));
		storage.writeActiveState(new ActivePointer(first, null));
		assertTrue(storage.isDetached(FIRST_PACK));
		ownership.detachOnDeclinedAdvance(SECOND_PACK, firstHash);
		assertFalse(storage.isDetached(SECOND_PACK));
		storage.writeActiveState(new ActivePointer(second, null));
		assertFalse(storage.isDetached(FIRST_PACK));
		assertFalse(storage.isDetached(SECOND_PACK));
	}

	@Test
	void cleanUpKeepsActiveNewestAndPoliciesAndTrimsOnlyOlderGenerations() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		String thirdHash = store(storage, "third-object");
		String orphanHash = store(storage, "orphan");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)),
				Instant.parse("2026-01-02T00:00:00Z"), first);
		PackDocument third = document(
				FIRST_PACK, thirdHash, Files.size(storage.objectFile(thirdHash)), Instant.parse("2026-01-03T00:00:00Z"),
				second);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		TestPacks.stageGeneration(storage, third);
		storage.writeActiveState(new ActivePointer(first, null));
		String overlayHash = store(storage, "overlay-object");
		OverlayRows.putLegacy(
				storage, FIRST_PACK, "config/options.txt", overlayHash,
				"overlay-object".getBytes(StandardCharsets.UTF_8).length);
		PackMirror mirror = new PackMirror(storage);
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		List<JournalEntry> entries = mirror.journalEntries(FIRST_PACK);
		byte[] mirrorBefore = Files.readAllBytes(storage.historyJournalFile(FIRST_PACK));
		long deletedBytes = Files.size(storage.objectFile(secondHash)) + Files.size(storage.objectFile(orphanHash))
				+ Files.size(storage.objectFile(second.policySha1()));
		for (JournalEntry entry : entries) assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entry));
		ClientObjectStore.PruneResult result = StateHistory.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		assertTrue(Files.exists(storage.objectFile(firstHash)));
		assertTrue(Files.exists(storage.objectFile(thirdHash)));
		assertTrue(
				Files.exists(storage.objectFile(first.policySha1()))
						&& Files.exists(storage.objectFile(third.policySha1())));
		assertFalse(Files.exists(storage.objectFile(second.policySha1())));
		assertTrue(Files.exists(storage.objectFile(overlayHash)));
		assertFalse(Files.exists(storage.objectFile(secondHash)));
		assertFalse(Files.exists(storage.objectFile(orphanHash)));
		assertEquals(3, result.deletedObjectCount());
		assertEquals(deletedBytes, result.deletedObjectBytes());
		assertArrayEquals(mirrorBefore, Files.readAllBytes(storage.historyJournalFile(FIRST_PACK)));
		assertEquals(first.contentToken(), storage.readActiveState().contentToken);
		assertEquals(overlayHash, OverlayRows.edits(storage, FIRST_PACK).get("config/options.txt").sha1());
		assertEquals(
				ClientGenerationCatalog.LookupStatus.NOT_RETAINED,
				new ClientGenerationCatalog(storage)
						.lookupPolicy(FIRST_PACK, entries.get(1).contentToken(), entries.get(1).policySha1())
						.status());
		assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(0)));
		assertFalse(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(1)));
		assertTrue(GenerationHistory.load(storage, FIRST_PACK).rollbackKept(entries.get(2)));
	}

	@Test
	void cleanUpDoesNotReportNeverFetchedPoliciesAsMissing() throws Exception {
		ClientStorage storage = storage();
		String firstHash = store(storage, "first-object");
		String secondHash = store(storage, "second-object");
		PackDocument first = document(
				FIRST_PACK, firstHash, Files.size(storage.objectFile(firstHash)), TestPacks.CREATED);
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED.plusSeconds(1),
				first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(new ActivePointer(second, null));
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(first.policySha1())));
		StateHistory.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		assertEquals(0, ClientObjectStore.measure(storage).missingReferencedObjectCount());
		assertTrue(Files.exists(storage.objectFile(second.policySha1())));
		assertFalse(Files.exists(storage.objectFile(first.policySha1())));
	}

	@Test
	void cleanUpRefusesWhileAnUpdateTransactionIsActive() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "first-object");
		PackDocument first = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		String secondHash = store(storage, "second-object");
		PackDocument second = document(
				FIRST_PACK, secondHash, Files.size(storage.objectFile(secondHash)), TestPacks.CREATED.plusSeconds(1),
				first);
		TestPacks.stageGeneration(storage, first);
		TestPacks.stageGeneration(storage, second);
		storage.writeActiveState(new ActivePointer(second, null));
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> StateHistory.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED));
		assertTrue(Files.exists(storage.objectFile(hash)));
	}

	@Test
	void activePointerSurvivesMirrorLineageReplacementAcrossReadsCollectionAndCleanUp() throws Exception {
		ClientStorage storage = storage();
		String installedHash = store(storage, "installed-object");
		PackDocument installed = document(
				FIRST_PACK, installedHash, Files.size(storage.objectFile(installedHash)),
				Instant.parse("2026-01-01T00:00:00Z"));
		TestPacks.stageGeneration(storage, installed);
		writeHead(storage, FIRST_PACK, installed);
		storage.writeActiveState(new ActivePointer(installed, SelectionIntent.ofEnabled(Set.of("main"))));
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		assertNotNull(RelayHosting.of(storage, FIRST_PACK));
		FileTrees.delete(storage.historyPackDirectory(FIRST_PACK));
		String newLineageHash = store(storage, "new-lineage-object");
		PackDocument newLineage = document(
				FIRST_PACK, newLineageHash, Files.size(storage.objectFile(newLineageHash)),
				Instant.parse("2026-02-01T00:00:00Z"));
		TestPacks.stageGeneration(storage, newLineage);
		writeHead(storage, FIRST_PACK, newLineage);
		assertEquals(installed.contentToken(), generations.activeDocument().orElseThrow().contentToken());
		assertEquals(installed, generations.activeDocument().orElseThrow());
		SelectedModpackTarget target = generations.readActiveTarget().orElseThrow();
		assertEquals(installed.manifest(), target.document().manifest());
		assertEquals(installed.policySha1(), target.document().policySha1());
		IOException refused = assertThrows(IOException.class, () -> RelayHosting.of(storage, FIRST_PACK));
		assertTrue(refused.getMessage().contains("different generation"));
		ClientObjectStore.pruneUnreachableObjects(storage);
		assertTrue(Files.exists(storage.objectFile(installed.policySha1())));
		assertTrue(Files.exists(storage.objectFile(installedHash)));
		StateHistory.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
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
		storage.writeActiveState(new ActivePointer(document, null));
		GenerationHosting hosting = RelayHosting.of(storage, FIRST_PACK).hosting();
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
		storage.writeActiveState(new ActivePointer(document, null));
		IOException refused = assertThrows(IOException.class, () -> RelayHosting.of(storage, SECOND_PACK));
		assertTrue(refused.getMessage().contains(SECOND_PACK));
		IOException refusedDocument = assertThrows(
				IOException.class, () -> new ClientGenerationStore(storage).activeDocument(SECOND_PACK));
		assertTrue(refusedDocument.getMessage().contains(SECOND_PACK));
		assertEquals(
				document.contentToken(), new ClientGenerationStore(storage).activeDocument(FIRST_PACK).contentToken());
	}

	@Test
	void hostingFailsLoudlyWhenAContentObjectIsMissing() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "projection-object");
		PackDocument document = document(FIRST_PACK, hash, Files.size(storage.objectFile(hash)), TestPacks.CREATED);
		TestPacks.stageGeneration(storage, document);
		writeHead(storage, FIRST_PACK, document);
		storage.writeActiveState(new ActivePointer(document, null));
		Files.delete(storage.objectFile(hash));
		assertThrows(IOException.class, () -> RelayHosting.of(storage, FIRST_PACK));
	}

	@Test
	void hostingLeavesOutGroupsTheHostCannotProvideAndKeepsItsOwnRecords() throws Exception {
		ClientStorage storage = storage();
		String stored = store(storage, "main");
		GroupManifest.GroupFile here = new GroupManifest.GroupFile(4, false, stored, null);
		GroupManifest.GroupFile absent = new GroupManifest.GroupFile(6, false, sha1("absent"), null);
		Map<String, GroupManifest.Group> groups = new TreeMap<>();
		groups.put(
				"main", new GroupManifest.Group(
						"", "", "", GroupSelectionMode.REQUIRED, Set.of(), Set.of(), Map.of("config/a.txt", here)));
		groups.put(
				"vanilla",
				new GroupManifest.Group(
						"", "", "", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(), Map.of("config/c.txt", here),
						Set.of("shader")));
		groups.put(
				"shader",
				new GroupManifest.Group(
						"", "", "looks", GroupSelectionMode.OPTIONAL, Set.of(), Set.of(),
						Map.of("config/shader.txt", absent)));
		groups.put(
				"tuned",
				new GroupManifest.Group(
						"", "", "", GroupSelectionMode.OPTIONAL, Set.of("shader"), Set.of(),
						Map.of("config/b.txt", here)));
		GroupManifest manifest = new GroupManifest(
				FIRST_PACK, "Test", "", "", "", "",
				Map.of("looks", new GroupManifest.Category("Looks", "", CategoryPickMode.ANY)), groups);
		PackDocument document = PackDocument.create(manifest, TestPacks.policySha1(manifest), TestPacks.CREATED, null);
		TestPacks.stageGeneration(storage, document);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		head.journalHead = 1;
		Durable.unique(
				storage.historyHeadFile(FIRST_PACK), GenerationJsons.HeadDocumentFields.class,
				"Server generation projection").write(head);
		storage.writeActiveState(new ActivePointer(document, SelectionIntent.ofEnabled(Set.of("main"))));
		byte[] mirroredHead = Files.readAllBytes(storage.historyHeadFile(FIRST_PACK));
		byte[] mirroredJournal = Files.readAllBytes(storage.historyJournalFile(FIRST_PACK));

		RelayHosting.Relayed relayed = RelayHosting.of(storage, FIRST_PACK);

		Path servedHead = relayed.hosting().get(GenerationHosting.HEAD_DOCUMENT_KEY);
		PackDocument served = PackDocument.fromFields(ModpackContentTools.readHeadDocument(servedHead));
		assertEquals(relayed.trimmed(), served);
		assertEquals(Set.of("main", "vanilla"), served.manifest().groups().keySet());
		for (Path file : relayed.hosting().asMap().values()) assertTrue(Files.isRegularFile(file), file.toString());
		assertEquals(served.policySha1(), HashUtils.getHash(relayed.hosting().get(served.policySha1())));
		Journal journal = Journal.openComplete(relayed.hosting().get(GenerationHosting.JOURNAL_KEY));
		assertEquals(served.contentToken(), journal.treeAt(journal.head().seq()).token());
		byte[] firstHead = Files.readAllBytes(servedHead);
		RelayHosting.of(storage, FIRST_PACK);
		assertArrayEquals(firstHead, Files.readAllBytes(servedHead), "a restart must not look like an update");
		assertArrayEquals(mirroredHead, Files.readAllBytes(storage.historyHeadFile(FIRST_PACK)));
		assertArrayEquals(mirroredJournal, Files.readAllBytes(storage.historyJournalFile(FIRST_PACK)));
	}

	@Test
	void hostingWithoutAnActivePackFails() throws Exception {
		assertThrows(IOException.class, () -> RelayHosting.of(storage(), FIRST_PACK));
	}

	private ClientStorage storage() throws Exception {
		return ClientStoreFixtures.storage(temporaryDirectory);
	}

	private static GroupManifest withOptionalGroup(
			String modpackId,
			Map<String, String> main,
			Map<String, String> extra) {
		TreeMap<String, GroupManifest.Group> groups = new TreeMap<>();
		groups.put("main", group(GroupSelectionMode.REQUIRED, main));
		if (!extra.isEmpty()) groups.put("extra", group(GroupSelectionMode.OPTIONAL, extra));
		return new GroupManifest(modpackId, "Test optional groups", "", "", "", "", Map.of(), groups);
	}

	private static GroupManifest.Group group(GroupSelectionMode mode, Map<String, String> contents) {
		TreeMap<String, GroupManifest.GroupFile> files = new TreeMap<>();
		contents.forEach(
				(path, content) -> files
						.put(path, new GroupManifest.GroupFile(content.length(), false, sha1(content), null)));
		return new GroupManifest.Group("", "", "", mode, new TreeSet<>(), Set.of(), files);
	}

	private static PackDocument republished(String modpackId, String hash, long size, Instant createdAt) {
		return republished(modpackId, "mods/test.jar", hash, size, createdAt);
	}

	private static PackDocument republished(String modpackId, String path, String hash, long size, Instant createdAt) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of(path, file)));
		GroupManifest manifest = new GroupManifest(
				modpackId, "Test republished", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		return PackDocument.create(manifest, TestPacks.policySha1(manifest), createdAt, null);
	}

	private static void appendEntry(ClientStorage storage, PackDocument document) throws IOException {
		Journal journal = Journal.open(storage.historyJournalFile(document.manifest().modpackId()));
		journal.append(
				new JournalEntry(
						journal.isEmpty() ? 1 : journal.head().seq() + 1, document.contentToken(),
						document.policySha1(), document.createdAt(), "", JournalEntry.NO_RESTORE, List.of()));
	}

	private static void writeHead(ClientStorage storage, String modpackId, PackDocument document) throws IOException {
		GenerationJsons.HeadDocumentFields head = new GenerationJsons.HeadDocumentFields();
		head.contentToken = document.contentToken();
		head.policySha1 = document.policySha1();
		head.journalHead = 1;
		Durable.unique(
				storage.historyHeadFile(modpackId), GenerationJsons.HeadDocumentFields.class,
				"Server generation projection").write(head);
	}

	private static PackDocument document(String modpackId, String hash, long size, Instant createdAt) {
		return document(modpackId, hash, size, createdAt, null);
	}

	private static PackDocument document(
			String modpackId,
			String hash,
			long size,
			Instant createdAt,
			PackDocument parent) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/test.jar", file)));
		GroupManifest manifest = new GroupManifest(
				modpackId, "Test", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		return PackDocument.create(
				manifest, TestPacks.policySha1(manifest), createdAt, parent == null ? null : parent.ownershipLedger());
	}

	private static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
				.redirectErrorStream(true)
				.start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}
}
