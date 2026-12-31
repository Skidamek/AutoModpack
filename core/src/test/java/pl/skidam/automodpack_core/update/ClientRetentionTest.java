package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.FIRST_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.ModpackContentTools;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Unified client retention, fetched head pinning, and staging protection. */
class ClientRetentionTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void pinFetchedHeadPreventsAConcurrentCollectorFromDeletingTheNewPolicyAndWaitingTrack() throws Exception {
		Path dataRoot = temporaryDirectory.resolve("shared-data");
		ClientStorage fetcher = TestDataRoot.open(temporaryDirectory.resolve("fetcher-game"), dataRoot);
		ClientStorage collector = TestDataRoot.open(temporaryDirectory.resolve("collector-game"), dataRoot);

		Path game = fetcher.modsDirectory();
		Files.createDirectories(game);
		GenerationJsons.HeadDocumentFields head = TestPacks
				.head(TestPacks.manifest("fetched head race", "config/race.txt", "race-content"));
		byte[] track = "waiting-track".getBytes(StandardCharsets.UTF_8);
		String trackSha1 = HashUtils.sha1(track);
		ClientObjectStore.storeObject(fetcher, trackSha1, track);
		head.waitingMusicSha1 = trackSha1;
		byte[] headBytes = ConfigTools.GSON.toJson(head).getBytes(StandardCharsets.UTF_8);
		Path fetched = Files.writeString(
				game.resolve("fetched-head.json"), new String(headBytes, StandardCharsets.UTF_8),
				StandardCharsets.UTF_8);
		String policySha1 = HashUtils.normalizeSha1(head.policySha1);
		assertFalse(Files.exists(fetcher.objectFile(policySha1)));

		ClientGenerationCatalog.FetchedHeadPin pin = new ClientGenerationCatalog(fetcher)
				.pinFetchedHead(ModpackContentTools.readFetchedHead(fetched));
		try {
			assertTrue(Files.exists(fetcher.objectFile(policySha1)), "the fetched policy enters the CAS");
			new PackMirror(fetcher).replaceHeadFrom(fetched);
			ClientObjectStore.PruneResult racing = ClientObjectStore.pruneUnreachableObjects(collector);
			assertEquals(0, racing.deletedObjectCount(), "another instance's live lease keeps the fetched head bytes");
			assertTrue(
					Files.exists(fetcher.objectFile(policySha1)),
					"the newly fetched policy survives the concurrent GC");
			assertTrue(Files.exists(fetcher.objectFile(trackSha1)), "the waiting track survives the concurrent GC");
		} finally {
			pin.close();
		}

		ClientObjectStore.pruneUnreachableObjects(collector);
		assertTrue(
				Files.exists(fetcher.objectFile(policySha1)),
				"the published receipt keeps the policy after the lease closes");
		assertTrue(Files.exists(fetcher.objectFile(trackSha1)), "the published receipt keeps the waiting track");
		assertEquals(
				ClientGenerationCatalog.LookupStatus.FOUND,
				new ClientGenerationCatalog(fetcher).lookup(FIRST_PACK, head.contentToken).status());
	}

	@Test
	void aFieldOnlyANewerServerKnowsIsKeptInTheStoredPolicy() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory);
		JsonObject head = ConfigTools.GSON
				.toJsonTree(TestPacks.head(TestPacks.manifest("newer server", "config/new.txt", "content")))
				.getAsJsonObject();
		JsonObject policy = head.getAsJsonObject("policy");
		policy.addProperty("newerField", 1.50);
		for (var group : policy.getAsJsonObject("groups").entrySet()) {
			JsonObject files = group.getValue().getAsJsonObject().getAsJsonObject("files");
			for (var file : files.entrySet()) file.getValue().getAsJsonObject().addProperty("newerHash", "abc");
		}
		byte[] served = ConfigTools.GSON.toJson(policy).getBytes(StandardCharsets.UTF_8);
		String policySha1 = HashUtils.sha1(served);
		head.addProperty("policySha1", policySha1);
		Path fetched = Files
				.writeString(temporaryDirectory.resolve("newer-head.json"), ConfigTools.COMPACT.toJson(head));

		new ClientGenerationCatalog(storage).pinFetchedHead(ModpackContentTools.readFetchedHead(fetched)).close();

		assertArrayEquals(served, Files.readAllBytes(storage.objectFile(policySha1)));
		assertEquals(FIRST_PACK, new PackMirror(storage).policyDocument(policySha1).modpackId());
	}

	@Test
	void anActiveDownloadSliceSurvivesACollectorSweepWhileStaleSlicesAreWiped() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory);
		String active = HashUtils.sha1("active-download".getBytes(StandardCharsets.UTF_8));
		String stale = HashUtils.sha1("stale-download".getBytes(StandardCharsets.UTF_8));
		Path activeSlice = PartialResume.directory(storage.stagingDirectory(), active);
		Path staleSlice = PartialResume.directory(storage.stagingDirectory(), stale);
		Files.createDirectories(activeSlice);
		Files.createDirectories(staleSlice);
		Files.write(PartialResume.dataFile(activeSlice), "partial".getBytes(StandardCharsets.UTF_8));
		Files.write(PartialResume.dataFile(staleSlice), "stale".getBytes(StandardCharsets.UTF_8));

		try (PartialResume.SliceGuard guard = PartialResume.acquireSlice(activeSlice)) {
			ClientObjectStore.PruneResult result = ClientObjectStore.pruneUnreachableObjects(storage);
			assertEquals(1, result.deletedStagingCount(), "only the stale slice directory is wiped");
			assertTrue(Files.isDirectory(activeSlice), "the active download slice stays in place");
			assertArrayEquals(
					"partial".getBytes(StandardCharsets.UTF_8),
					Files.readAllBytes(PartialResume.dataFile(activeSlice)));
			assertFalse(Files.exists(staleSlice), "the stale slice directory is gone");
		}
		ClientObjectStore.pruneUnreachableObjects(storage);
		assertFalse(Files.exists(activeSlice), "after the acquisition guard closes the slice is collectable");
	}

	@Test
	void autoPruneAndCleanUpKeepExactlyTheirGenerations() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory.resolve("retention"));
		List<PackDocument> documents = new ArrayList<>();
		PackDocument parent = null;
		Path generationDir = storage.modsDirectory();
		for (int index = 0; index < 12; index++) {
			String content = "generation-" + index + "-payload";
			String hash = store(storage, content);
			GroupManifest.GroupFile file = new GroupManifest.GroupFile(content.length(), false, hash, null);
			GroupManifest.Group group = new GroupManifest.Group(
					"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
					new TreeMap<>(Map.of("config/gen.txt", file)));
			GroupManifest manifest = new GroupManifest(
					FIRST_PACK, "retention", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
			Instant createdAt = TestPacks.CREATED.plusSeconds(index);
			PackDocument document = TestPacks
					.document(manifest, parent == null ? null : parent.ownershipLedger(), createdAt);
			TestPacks.stageGeneration(storage, document);
			parent = document;
			documents.add(document);
		}
		PackDocument active = documents.get(0);
		PackDocument newest = documents.get(11);
		writeHead(storage, newest);
		storage.writeActiveState(new ActivePointer(active, null));
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		String snapshotHash = store(storage, "timeline-snapshot-object");
		ClientStateJournal.open(storage)
				.append(
						InstanceTree.of(
								InstanceTree.LiveIdentity.empty(),
								List.of(
										new InstanceTree.TrackedFile(
												UpdatePlan.Root.GAME_DIR, "", "config/timeline.txt", snapshotHash,
												"timeline-snapshot-object".length()))),
						ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-retention");
		byte[] headBefore = Files.readAllBytes(storage.historyHeadFile(FIRST_PACK));
		byte[] journalBefore = Files.readAllBytes(storage.historyJournalFile(FIRST_PACK));

		StorageCleanUp.AutoPruneResult automatic = StorageCleanUp
				.autoPrune(storage, Instant.now().plus(StorageCleanUp.AUTO_PRUNE_MAX_AGE).plusSeconds(3600));
		assertEquals(0, automatic.prunedSnapshots());
		int keptAutomatic = RetentionPolicy.PACK_VERSIONS;
		List<PackDocument> unretainedAutomatic = documents.subList(1, documents.size() - keptAutomatic);
		for (int index = 0; index < documents.size(); index++) {
			PackDocument document = documents.get(index);
			boolean retained = index == 0 || index >= documents.size() - keptAutomatic;
			ClientGenerationCatalog.GenerationLookup lookup = new ClientGenerationCatalog(storage)
					.lookupPolicy(FIRST_PACK, document.contentToken(), document.policySha1());
			if (retained) {
				assertEquals(ClientGenerationCatalog.LookupStatus.FOUND, lookup.status(), "generation " + index);
				assertEquals(document.manifest(), lookup.generation().manifest());
				assertEquals(document.ownershipLedger(), lookup.generation().ownershipLedger());
				for (var ref : lookup.generation().contentRefs()) {
					assertTrue(
							Files.isRegularFile(storage.objectFile(ref.sha1())),
							"retained bytes for generation " + index);
				}
				assertTrue(Files.isRegularFile(storage.objectFile(document.policySha1())));
			} else {
				assertEquals(ClientGenerationCatalog.LookupStatus.NOT_RETAINED, lookup.status(), "generation " + index);
			}
		}
		for (PackDocument dropped : unretainedAutomatic) {
			assertFalse(Files.exists(storage.objectFile(dropped.policySha1())), "unretained policy is reclaimed");
			for (String hash : dropped.manifest()
					.groups()
					.get("main")
					.files()
					.values()
					.stream()
					.map(GroupManifest.GroupFile::sha1)
					.toList()) {
				assertFalse(Files.exists(storage.objectFile(hash)), "unretained content is reclaimed");
			}
		}
		assertTrue(Files.exists(storage.objectFile(snapshotHash)), "a kept timeline snapshot keeps its object");
		assertArrayEquals(headBefore, Files.readAllBytes(storage.historyHeadFile(FIRST_PACK)));
		assertArrayEquals(journalBefore, Files.readAllBytes(storage.historyJournalFile(FIRST_PACK)));
		assertEquals(2 * unretainedAutomatic.size(), automatic.collection().deletedObjectCount());

		ClientObjectStore.PruneResult cleaned = StorageCleanUp.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		for (int index = 0; index < documents.size(); index++) {
			PackDocument document = documents.get(index);
			boolean retained = index == 0 || index == 11;
			ClientGenerationCatalog.GenerationLookup lookup = new ClientGenerationCatalog(storage)
					.lookupPolicy(FIRST_PACK, document.contentToken(), document.policySha1());
			assertEquals(
					retained ? ClientGenerationCatalog.LookupStatus.FOUND
							: ClientGenerationCatalog.LookupStatus.NOT_RETAINED,
					lookup.status(), "cleaned up generation " + index);
			if (retained) {
				assertEquals(document.manifest(), lookup.generation().manifest());
				assertEquals(document.ownershipLedger(), lookup.generation().ownershipLedger());
			}
		}
		assertEquals(2 * (keptAutomatic - 1), cleaned.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(snapshotHash)), "Clean up keeps what the newest snapshot names");
		assertTrue(Files.exists(storage.objectFile(documents.get(0).policySha1())));
		assertTrue(Files.exists(storage.objectFile(documents.get(11).policySha1())));
		assertArrayEquals(headBefore, Files.readAllBytes(storage.historyHeadFile(FIRST_PACK)));
		assertArrayEquals(journalBefore, Files.readAllBytes(storage.historyJournalFile(FIRST_PACK)));
		assertTrue(generationDir.toAbsolutePath().normalize().startsWith(storage.gameDirectory()));
	}

	@Test
	void forgettingAPackWithAutoPruneDisabledKeepsTheOtherPacksGenerations() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory.resolve("disabled-removal"));
		disableAutoPrune(storage);
		List<PackDocument> remaining = stageGenerations(storage, "def5678", 7, "remaining");
		PackDocument forgotten = stageGenerations(storage, FIRST_PACK, 1, "forgotten").get(0);

		new PackLifecycle(storage).forgetModpack(FIRST_PACK);

		for (PackDocument document : remaining) {
			assertEquals(
					ClientGenerationCatalog.LookupStatus.FOUND,
					new ClientGenerationCatalog(storage)
							.lookupPolicy("def5678", document.contentToken(), document.policySha1())
							.status(),
					"auto-prune disabled removal must not trim another pack's generations");
			assertTrue(Files.exists(storage.objectFile(document.policySha1())));
			for (String hash : document.manifest()
					.groups()
					.get("main")
					.files()
					.values()
					.stream()
					.map(GroupManifest.GroupFile::sha1)
					.toList()) {
				assertTrue(Files.exists(storage.objectFile(hash)), "retained content survives removal");
			}
		}
		assertEquals(
				ClientGenerationCatalog.LookupStatus.NOT_RETAINED,
				new ClientGenerationCatalog(storage)
						.lookupPolicy(FIRST_PACK, forgotten.contentToken(), forgotten.policySha1())
						.status());
		assertFalse(Files.exists(storage.objectFile(forgotten.policySha1())));
	}

	@Test
	void withoutAutoPruneCleanUpKeepsWhatSnapshotsNeedAndForgetOlderFreesIt() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory.resolve("disabled-forget-older"));
		disableAutoPrune(storage);
		List<PackDocument> documents = stageGenerations(storage, FIRST_PACK, 6, "version");
		storage.selections().put(FIRST_PACK, SelectionIntent.ofEnabled(Set.of("main")));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		for (int index = 0; index < 4; index++) {
			journal.append(
					InstanceTree.of(
							new InstanceTree.LiveIdentity(
									FIRST_PACK, documents.get(index).contentToken(), false, null, List.of()),
							List.of()),
					ClientStateJournal.Kind.UPDATE, FIRST_PACK, "update-" + index);
		}

		StorageCleanUp.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED);
		// The four snapshots stay with the versions they name, and version 5 is the pack's newest.
		assertEquals(4, ClientStateJournal.open(storage).entries().size());
		assertKept(storage, documents, Set.of(0, 1, 2, 3, 5));

		StorageCleanUp
				.cleanUp(storage, new CleanUpChoice(ClientStateJournal.open(storage).entries().get(2).seq(), Set.of()));
		assertEquals(2, ClientStateJournal.open(storage).entries().size());
		assertKept(storage, documents, Set.of(2, 3, 5));
	}

	private static void assertKept(ClientStorage storage, List<PackDocument> documents, Set<Integer> expected)
			throws Exception {
		for (int index = 0; index < documents.size(); index++) {
			PackDocument document = documents.get(index);
			boolean kept = expected.contains(index);
			assertEquals(
					kept ? ClientGenerationCatalog.LookupStatus.FOUND
							: ClientGenerationCatalog.LookupStatus.NOT_RETAINED,
					new ClientGenerationCatalog(storage)
							.lookupPolicy(FIRST_PACK, document.contentToken(), document.policySha1())
							.status(),
					"version " + index);
			assertEquals(kept, Files.exists(storage.objectFile(document.policySha1())), "version " + index);
		}
	}

	@Test
	void restoringAContainedTimelineSnapshotAfterTrimmingKeepsItsPackActive() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory.resolve("timeline-restore"));
		SelectedModpackTarget first = TestPacks.generation(
				storage, FIRST_PACK, Map.of("config/gen.txt", "v1-content"), Set.of(), null, TestPacks.CREATED);
		String firstHash = HashUtils.sha1("v1-content".getBytes(StandardCharsets.UTF_8));
		InstanceTree firstTree = InstanceTree.of(
				new InstanceTree.LiveIdentity(
						FIRST_PACK, first.document().contentToken(), false, first.selection().intent(), List.of()),
				List.of(
						new InstanceTree.TrackedFile(
								UpdatePlan.Root.PROJECTION, "", "config/gen.txt", firstHash, "v1-content".length())));
		ClientStateJournal.open(storage).append(firstTree, ClientStateJournal.Kind.INSTALL, FIRST_PACK, "install-v1");
		SelectedModpackTarget previous = first;
		for (int version = 2; version <= 8; version++) {
			previous = TestPacks.generation(
					storage, FIRST_PACK, Map.of("config/gen.txt", "v" + version + "-content"), Set.of(), previous,
					TestPacks.CREATED.plusSeconds(version));
		}
		storage.writeActiveState(new ActivePointer(previous.document(), first.selection().intent()));
		storage.selections().put(FIRST_PACK, first.selection().intent());

		StorageCleanUp.autoPrune(storage, Instant.now().plus(StorageCleanUp.AUTO_PRUNE_MAX_AGE).plusSeconds(3600));

		assertEquals(
				ClientGenerationCatalog.LookupStatus.FOUND,
				new ClientGenerationCatalog(storage)
						.lookupPolicy(FIRST_PACK, first.document().contentToken(), first.document().policySha1())
						.status(),
				"a generation named by a kept timeline snapshot is never trimmed");
		UpdateTestFixtures.restore(storage, 1);
		assertEquals(
				first.document().contentToken(), storage.activePointer().contentToken(),
				"restoring the kept snapshot must keep its pack active");
		assertTrue(storage.activePointer().detached());
	}

	private static void disableAutoPrune(ClientStorage storage) {
		storage.clientConfig().commit(current -> new ClientConfigFieldsV3(current).withAutoPruneStorage(false));
	}

	private static List<PackDocument> stageGenerations(
			ClientStorage storage,
			String modpackId,
			int count,
			String prefix) throws Exception {
		List<PackDocument> documents = new ArrayList<>();
		PackDocument parent = null;
		for (int index = 0; index < count; index++) {
			String content = prefix + "-" + index + "-payload";
			String hash = store(storage, content);
			GroupManifest.GroupFile file = new GroupManifest.GroupFile(content.length(), false, hash, null);
			GroupManifest.Group group = new GroupManifest.Group(
					"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
					new TreeMap<>(Map.of("config/gen.txt", file)));
			GroupManifest manifest = new GroupManifest(
					modpackId, prefix, "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
			PackDocument document = TestPacks.document(
					manifest, parent == null ? null : parent.ownershipLedger(), TestPacks.CREATED.plusSeconds(index));
			TestPacks.stageGeneration(storage, document);
			parent = document;
			documents.add(document);
		}
		return documents;
	}

	private static void writeHead(ClientStorage storage, PackDocument document) throws IOException {
		GenerationJsons.HeadDocumentFields fields = TestPacks.head(document.manifest());
		Path fetched = Files.createTempFile(storage.modsDirectory(), "fetched-head-", ".json");
		Files.writeString(fetched, ConfigTools.GSON.toJson(fields), StandardCharsets.UTF_8);
		new PackMirror(storage).replaceHeadFrom(fetched);
	}
}
