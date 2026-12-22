package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.FIRST_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.sha1;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.ObjectStoreMaintenance.ExpectedSizes;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.SharedObjectOwnership;
import pl.skidam.automodpack_core.storage.StorageJsons;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The content-addressed object store: measurement, orphan collection across packs and instances, and verified
 * acquisition.
 */
class ClientObjectStoreTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void reportsCasReferencesAndAdjacentStateWithoutDeleting() throws Exception {
		ClientStorage storage = storage();
		String referenced = store(storage, "referenced");
		String orphan = store(storage, "orphan");
		OverlayRows.putLegacy(
				storage, FIRST_PACK, "config/options.txt", referenced,
				"referenced".getBytes(StandardCharsets.UTF_8).length);
		Files.writeString(storage.fileCacheFile(), "metadata", StandardCharsets.UTF_8);
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(2, report.objectCount());
		assertEquals(1, report.referencedObjectCount());
		assertEquals(1, report.validReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		assertEquals(0, report.invalidReferencedObjectCount());
		assertEquals(
				Files.size(storage.objectFile(referenced)) + Files.size(storage.objectFile(orphan)),
				report.objectBytes());
		assertTrue(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void collectionKeepsTheAdvertisedWaitingTrack() throws Exception {
		ClientStorage storage = storage();
		String track = store(storage, "waiting-track");
		String orphan = store(storage, "orphan");
		GenerationJsons.HeadDocumentFields head = TestPacks
				.head(TestPacks.manifest("waiting music pin", "config/example.txt", "body"));
		head.waitingMusicSha1 = track;
		Files.createDirectories(storage.modsDirectory());
		Path fetched = Files.writeString(
				storage.modsDirectory().resolve("fetched-head.json"), ConfigTools.GSON.toJson(head),
				StandardCharsets.UTF_8);
		new PackMirror(storage).replaceHeadFrom(fetched);
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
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
		storage.writeActiveState(new ActivePointer(record, null));
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(1, result.deletedObjectCount());
		assertEquals("orphan".getBytes(StandardCharsets.UTF_8).length, result.deletedObjectBytes());
		assertTrue(Files.exists(storage.objectFile(referenced)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void sharedStoreCollectionRetainsObjectsOwnedByAnotherInstance() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = ClientStoreFixtures.storage(temporaryDirectory, "first-game", sharedData);
		ClientStorage second = ClientStoreFixtures.storage(temporaryDirectory, "second-game", sharedData);
		byte[] bytes = "second-instance-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(second, bytes);
		String orphan = store(first, "shared-orphan");
		TestPacks.stageGeneration(second, TestPacks.document(manifest(hash, bytes.length)));
		ClientObjectStore.publishOwnership(second);
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(first, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(first.objectFile(hash)));
		assertFalse(Files.exists(first.objectFile(orphan)));
	}

	@Test
	void collectionRetainsReceiptWhileItsInstallationIsUnavailable() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = ClientStoreFixtures.storage(temporaryDirectory, "first-game", sharedData);
		ClientStorage removed = ClientStoreFixtures.storage(temporaryDirectory, "removed-game", sharedData);
		String hash = store(removed, "removed-instance-object");
		SharedObjectOwnership.publish(removed.dataLocation(), "client", Set.of(hash));
		FileTrees.delete(removed.gameDirectory());
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(first, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(0, result.deletedObjectCount());
		assertTrue(Files.exists(first.objectFile(hash)));
	}

	@Test
	void collectionStopsWhenAnotherInstancesOwnershipReceiptIsCorruptUntilItIsRefreshed() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		ClientStorage first = ClientStoreFixtures.storage(temporaryDirectory, "first-game", sharedData);
		ClientStorage second = ClientStoreFixtures.storage(temporaryDirectory, "second-game", sharedData);
		String referenced = store(second, "second-instance-object");
		String orphan = store(first, "shared-orphan");
		SharedObjectOwnership.publish(second.dataLocation(), "client", Set.of(referenced));
		Path receipt = sharedData.resolve("object-owners").resolve(second.dataLocation().ownerId() + ".client.json");
		Files.writeString(receipt, "{not a receipt", StandardCharsets.UTF_8);
		assertThrows(
				IOException.class, () -> ClientObjectStore
						.pruneUnreachableObjects(first, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS)));
		assertTrue(Files.exists(first.objectFile(referenced)));
		assertTrue(Files.exists(first.objectFile(orphan)));
		assertThrows(
				IOException.class, () -> ClientObjectStore
						.pruneUnreachableObjects(first, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS)));
		try (var receipts = Files.list(receipt.getParent())) {
			assertTrue(
					receipts.anyMatch(
							path -> path.getFileName().toString().startsWith(receipt.getFileName() + ".corrupt-")));
		}
		SharedObjectOwnership.publish(second.dataLocation(), "client", Set.of(referenced));
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(first, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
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
		try (var cache = new FileCache(storage.fileCacheFile())) {
			acquisition = ClientObjectStore.acquireVerified(
					object, hash, expected.length, List.of(), cache, ClientObjectStore.CorruptObjectPolicy.KEEP);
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
		PackDocument active = TestPacks.document(
				manifest(FIRST_PACK, activeHash, activeBytes.length), historical.ownershipLedger(),
				TestPacks.CREATED.plusSeconds(1));
		TestPacks.stageGeneration(storage, historical);
		TestPacks.stageGeneration(storage, active);
		storage.writeActiveState(new ActivePointer(active, null));
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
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
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(1, result.deletedObjectCount());
		assertFalse(Files.exists(storage.objectFile(orphan)));
		assertTrue(Files.notExists(storage.historyJournalFile(FIRST_PACK)));
		try (var leftovers = Files.list(storage.historyJournalFile(FIRST_PACK).getParent())) {
			assertTrue(
					leftovers.anyMatch(
							path -> path.getFileName()
									.toString()
									.startsWith(storage.historyJournalFile(FIRST_PACK).getFileName() + ".corrupt-")));
		}
	}

	@Test
	void contradictoryServerGenerationClaimsCannotFailTheSweep() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "contested-object".getBytes(StandardCharsets.UTF_8);
		String contested = store(storage, bytes);
		String orphan = store(storage, "orphan");
		stageContradictoryServerClaims(storage, contested, bytes.length);
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(1, result.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(contested)));
		assertFalse(Files.exists(storage.objectFile(orphan)));
	}

	@Test
	void aContestedGenerationSizeStaysUnvouchedSoTheObjectMeasuresValid() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "contested-object".getBytes(StandardCharsets.UTF_8);
		String contested = store(storage, bytes);
		stageContradictoryServerClaims(storage, contested, bytes.length);
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(3, report.referencedObjectCount());
		assertEquals(3, report.validReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		assertEquals(0, report.invalidReferencedObjectCount());
	}

	@Test
	void unretainedMirrorHistoryIsNotAMissingObject() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "current-object".getBytes(StandardCharsets.UTF_8);
		String current = store(storage, bytes);
		writeMirror(storage, new JournalEntry.Change("mods/one.jar", null, 0, current, bytes.length));
		assertEquals(
				ClientGenerationCatalog.LookupStatus.NOT_RETAINED,
				new ClientGenerationCatalog(storage).lookup(FIRST_PACK, sha1("test-token")).status());
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(0, report.referencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
		ClientObjectStore.PruneResult pruned = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(1, pruned.deletedObjectCount());
		assertEquals(0, ClientObjectStore.measure(storage).missingReferencedObjectCount());
		assertFalse(Files.exists(storage.objectFile(current)));
	}

	@Test
	void damagedEvidenceBytesDoNotAbortCollectionAndStillPinTheirHashes() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "only-in-damaged-evidence");
		Path evidence = storage.stateHistoryJournalFile()
				.getParent()
				.resolve("journal.jsonl" + DurableFiles.CORRUPT_ASIDE_MARKER + "invalid-utf8");
		Files.createDirectories(evidence.getParent());
		byte[] bytes = new byte[2 + hash.length()];
		bytes[0] = (byte) 0xC3;
		bytes[1] = 0x28;
		System.arraycopy(hash.getBytes(StandardCharsets.US_ASCII), 0, bytes, 2, hash.length());
		Files.write(evidence, bytes);
		ClientObjectStore.PruneResult result = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertEquals(0, result.deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(hash)));
	}

	@Test
	void timelineSizeConflictStillFailsTheSweep() throws Exception {
		ClientStorage storage = storage();
		String hash = store(storage, "timeline-object");
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(
				InstanceTree.of(
						InstanceTree.LiveIdentity.empty(),
						List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/one.jar", hash, 4))),
				ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-1");
		journal.append(
				InstanceTree.of(
						InstanceTree.LiveIdentity.empty(),
						List.of(new InstanceTree.TrackedFile(UpdatePlan.Root.PROJECTION, "", "mods/one.jar", hash, 5))),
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
		assertThrows(
				IOException.class, () -> ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS)));
		assertTrue(Files.exists(target));
	}

	@Test
	void normalizesObjectHashesAndRejectsInvalidPins() throws Exception {
		assertEquals(
				"0123456789abcdef0123456789abcdef01234567",
				ClientObjectStore.normalizeHash("0123456789ABCDEF0123456789ABCDEF01234567"));
		assertThrows(IllegalArgumentException.class, () -> ClientObjectStore.normalizeHash("not-a-sha1"));
		ClientStorage storage = storage();
		assertThrows(IOException.class, () -> ClientObjectStore.acquireLease(storage, Set.of("not-a-sha1")));
	}

	@Test
	void aTimelineSnapshotOwnsItsBlobsWhenItSettles() throws Exception {
		ClientStorage storage = storage();
		ClientObjectStore.publishOwnership(storage);
		byte[] bytes = "player-edit".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		Path live = storage.gamePath("config/player-edit.toml");
		Files.createDirectories(live.getParent());
		Files.write(live, bytes);
		StateHistory.snapshotIfDirty(
				storage, Set.of(new InstanceTree.Key(UpdatePlan.Root.GAME_DIR, "", "config/player-edit.toml")),
				ClientStateJournal.Kind.LIVE, "", "dirty");
		assertTrue(Files.exists(storage.objectFile(hash)));
		assertTrue(
				publishedReceiptHashes(storage).contains(hash), "the receipt that settles the snapshot names its blob");
		assertEquals(Set.of(), leasedHashes(storage), "the durable receipt releases the planning lease it superseded");
		assertEquals(
				0,
				ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS))
						.deletedObjectCount(),
				"the settled receipt keeps the blob through a same-instance collection");
		assertTrue(Files.exists(storage.objectFile(hash)));
	}

	@Test
	void aCorruptOwnerRefusesCollectionAndDeletesNothing() throws Exception {
		assertCorruptOwnerRefusesCollection(
				"state", storage -> Files.writeString(storage.stateFile(), "{not state", StandardCharsets.UTF_8));
		assertCorruptOwnerRefusesCollection("timeline", storage -> {
			Files.createDirectories(storage.stateHistoryJournalFile().getParent());
			Files.writeString(storage.stateHistoryJournalFile(), "{not timeline\n", StandardCharsets.UTF_8);
		});
		assertCorruptOwnerRefusesCollection(
				"transaction",
				storage -> Files.writeString(storage.transactionFile(), "{not transaction\n", StandardCharsets.UTF_8));
		assertCorruptOwnerRefusesCollection("waiting-head", storage -> {
			Files.createDirectories(storage.historyPackDirectory(FIRST_PACK));
			Files.writeString(storage.historyHeadFile(FIRST_PACK), "{not head", StandardCharsets.UTF_8);
		});
		assertCorruptOwnerRefusesCollection("evidence", storage -> {
			Path evidence = storage.stateHistoryJournalFile()
					.getParent()
					.resolve("journal.jsonl" + DurableFiles.CORRUPT_ASIDE_MARKER + "not-a-file");
			Files.createDirectories(evidence.getParent());
			Files.createSymbolicLink(evidence, temporaryDirectory.resolve("nowhere"));
		});
		assertCorruptOwnerRefusesCollection(
				"overlay",
				storage -> Files.writeString(
						storage.stateFile(),
						"{\"schemaVersion\":1,\"overlays\":{\"abc1234\":[{\"path\":\"config/linked.txt\",\"sha1\":\"not-a-sha1\",\"size\":1}]}}",
						StandardCharsets.UTF_8));
	}

	@Test
	void aPlanningLeasePinsAPlannedObjectUntilTheNextReceiptNamesIt() throws Exception {
		ClientStorage storage = storage();
		String planned = store(storage, "planned-object");
		ClientObjectStore.leaseForPlan(storage, Set.of(planned));

		assertEquals(
				0,
				ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS))
						.deletedObjectCount(),
				"a planning lease is a collection pin");
		assertTrue(Files.exists(storage.objectFile(planned)));

		ClientObjectStore.publishOwnership(storage);
		long leases;
		try (var entries = Files.list(storage.dataLocation().layout().objectOwnersDirectory())) {
			leases = entries.filter(path -> path.getFileName().toString().endsWith(".lease")).count();
		}
		assertEquals(0, leases, "the receipt closes the planning lease it superseded");
		assertEquals(
				1,
				ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS))
						.deletedObjectCount(),
				"once released, an unreferenced planned object is collectable");
	}

	@Test
	void compactionFoldsContradictoryArchivedMirrorClaimsForgivingly() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "overlay-owned-object".getBytes(StandardCharsets.UTF_8);
		String hash = store(storage, bytes);
		OverlayRows.putLegacy(storage, FIRST_PACK, "config/options.txt", hash, bytes.length);
		writeMirror(storage, new JournalEntry.Change("mods/archived.jar", null, 0, hash, bytes.length + 3));
		// A timeline snapshot keeps the mirror as an archived, restorable pack without making it an installed one.
		ClientStateJournal.open(storage)
				.append(
						InstanceTree.of(
								new InstanceTree.LiveIdentity(FIRST_PACK, "1".repeat(40), false, null, List.of()),
								List.of(
										new InstanceTree.TrackedFile(
												UpdatePlan.Root.PROJECTION, "", "mods/archived.jar", hash,
												bytes.length))),
						ClientStateJournal.Kind.UPDATE, FIRST_PACK, "txn-archive");

		PackLifecycle.CompactionResult result = new PackLifecycle(storage).compact();

		assertEquals(
				0, result.collection().deletedObjectCount(),
				"a contradictory server mirror size must not fail compaction");
		assertTrue(Files.exists(storage.objectFile(hash)), "the locally verified receipt still pins the object");
		ClientObjectStore.StorageReport report = ClientObjectStore.measure(storage);
		assertEquals(0, report.invalidReferencedObjectCount());
		assertEquals(0, report.missingReferencedObjectCount());
	}

	@Test
	void referenceSweepStaysCheapOnATwoHundredEntryJournal() throws Exception {
		ClientStorage storage = storage();
		for (int generation = 0; generation < 200; generation++) {
			byte[] content = ("generation-" + generation).getBytes(StandardCharsets.UTF_8);
			String hash = store(storage, content);
			TestPacks.stageGeneration(
					storage,
					TestPacks.document(
							TestPacks.manifest(
									"generation " + generation, "config/gen-" + generation + ".txt",
									new String(content, StandardCharsets.UTF_8))));
			assertTrue(Files.exists(storage.objectFile(hash)));
		}
		List<InstanceTree.TrackedFile> files = new ArrayList<>();
		for (int index = 0; index < 50; index++) {
			byte[] bytes = ("pack-file-" + index).getBytes(StandardCharsets.UTF_8);
			files.add(
					new InstanceTree.TrackedFile(
							UpdatePlan.Root.PROJECTION, "", "mods/file-" + index + ".jar", store(storage, bytes),
							bytes.length));
		}
		ClientStateJournal journal = ClientStateJournal.open(storage);
		journal.append(
				InstanceTree.of(InstanceTree.LiveIdentity.empty(), files), ClientStateJournal.Kind.UPDATE, FIRST_PACK,
				"txn-base");
		for (int snapshot = 0; snapshot < 200; snapshot++) {
			byte[] changed = ("changed-" + snapshot).getBytes(StandardCharsets.UTF_8);
			int slot = snapshot % 50;
			files.set(
					slot,
					new InstanceTree.TrackedFile(
							UpdatePlan.Root.PROJECTION, "", "mods/file-" + slot + ".jar", store(storage, changed),
							changed.length));
			journal.append(
					InstanceTree.of(InstanceTree.LiveIdentity.empty(), files), ClientStateJournal.Kind.UPDATE,
					FIRST_PACK, "txn-" + snapshot);
		}
		long start = System.nanoTime();
		ClientObjectStore.publishOwnership(storage);
		long sweepMillis = (System.nanoTime() - start) / 1_000_000;
		ClientObjectStore.PruneResult pruned = ClientObjectStore
				.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
		assertTrue(
				sweepMillis < 5_000,
				"The reference sweep took " + sweepMillis + "ms for a 200-entry journal and 201-snapshot timeline");
		int droppedGenerations = 200 - RetentionPolicy.PACK_VERSIONS;
		assertEquals(
				droppedGenerations * 2L, pruned.deletedObjectCount(),
				"automatic retention keeps only the newest rollback window and its policy documents");
		for (int generation = 0; generation < 200; generation++) {
			String hash = HashUtils.sha1(("generation-" + generation).getBytes(StandardCharsets.UTF_8));
			boolean retained = generation >= droppedGenerations;
			assertEquals(retained, Files.exists(storage.objectFile(hash)), "generation " + generation);
		}
	}

	private ClientStorage storage() throws Exception {
		return ClientStoreFixtures.storage(temporaryDirectory);
	}

	private static Set<String> publishedReceiptHashes(ClientStorage storage) throws Exception {
		Path receipt = storage.dataLocation()
				.layout()
				.objectOwnersDirectory()
				.resolve(storage.dataLocation().ownerId() + ".client.json");
		return Set
				.copyOf(ConfigTools.read(receipt, StorageJsons.ObjectOwnershipFields.class).orElseThrow().objectHashes);
	}

	private static Set<String> leasedHashes(ClientStorage storage) throws Exception {
		Path owners = storage.dataLocation().layout().objectOwnersDirectory();
		Set<String> hashes = new TreeSet<>();
		try (var entries = Files.list(owners)) {
			for (Path lease : entries.filter(path -> path.getFileName().toString().endsWith(".lease")).toList()) {
				hashes.addAll(Files.readAllLines(lease, StandardCharsets.UTF_8));
			}
		}
		return hashes;
	}

	private void assertCorruptOwnerRefusesCollection(String name, CorruptOwner corrupt) throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(
				temporaryDirectory.resolve("corrupt-" + name), "game",
				temporaryDirectory.resolve("corrupt-data-" + name));
		String referenced = store(storage, name + "-referenced-object");
		String orphan = store(storage, name + "-orphan-object");
		corrupt.corrupt(storage);
		assertThrows(
				IOException.class,
				() -> ClientObjectStore
						.pruneUnreachableObjects(storage, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS)),
				"Collection must refuse when the " + name + " owner is unreadable");
		assertTrue(
				Files.exists(storage.objectFile(referenced)), name + " owner bytes must survive a refused collection");
		assertTrue(Files.exists(storage.objectFile(orphan)), name + " orphan must survive a refused collection");
	}

	@FunctionalInterface
	private interface CorruptOwner {
		void corrupt(ClientStorage storage) throws Exception;
	}

	private static GroupManifest manifest(String hash, long size) {
		return manifest(FIRST_PACK, hash, size);
	}

	private static GroupManifest manifest(String modpackId, String hash, long size) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/test.jar", file)));
		return new GroupManifest(modpackId, "", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
	}

	private static void stageContradictoryServerClaims(ClientStorage storage, String hash, long size) throws Exception {
		TestPacks.stageGeneration(storage, contradictoryDocument(hash, size, "mods/one.jar"));
		TestPacks.stageGeneration(storage, contradictoryDocument(hash, size + 5, "mods/two.jar"));
	}

	private static PackDocument contradictoryDocument(String hash, long size, String path) {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(size, false, hash, null);
		GroupManifest.Group group = new GroupManifest.Group(
				"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of(path, file)));
		GroupManifest manifest = new GroupManifest(
				FIRST_PACK, "", "", "", "", "", Map.of(), new TreeMap<>(Map.of("main", group)));
		return TestPacks.document(manifest);
	}

	private static void writeMirror(ClientStorage storage, JournalEntry.Change... changes) throws Exception {
		Path fetched = Files.createTempFile(storage.gameDirectory(), "fetched-journal-", ".jsonl");
		Journal journal = Journal.open(fetched);
		journal.append(
				new JournalEntry(
						1, HashUtils.sha1("test-token".getBytes(StandardCharsets.UTF_8)),
						HashUtils.sha1("test-policy".getBytes(StandardCharsets.UTF_8)), TestPacks.CREATED, "Crafted",
						JournalEntry.NO_RESTORE, List.of(changes)));
		new PackMirror(storage).replaceJournalFrom(FIRST_PACK, fetched);
	}
}
