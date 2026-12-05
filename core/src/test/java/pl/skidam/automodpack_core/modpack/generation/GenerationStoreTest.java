package pl.skidam.automodpack_core.modpack.generation;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.SelectedTreeComposer;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;

class GenerationStoreTest {
	@TempDir
	Path tempDir;

	@Test
	void publishesRestoresAndCollectsHeadUnreachableObjects() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		assertTrue(store.loadCurrent().isEmpty());

		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		GenerationStore.Current current = store.loadCurrent().orElseThrow();
		assertEquals(root.entry().seq(), current.seq());
		assertEquals("First", root.entry().notes());
		assertEquals("one", current.manifest().toFields().groups.get("main").description);
		assertEquals(1, current.seq());

		GenerationStore.Publication second = store.publish(candidate("two", "content-two"), "Second", null);
		assertEquals(2, second.entry().seq());
		assertEquals(1, second.entry().summary().added() + second.entry().summary().changed());
		assertTrue(second.entry().changes().stream().anyMatch(change -> change.path().equals("config/example.txt") && change.toSha1().equals(sha1("content-two"))));

		// Restoring generation 1 brings back the old content and points at the restored entry.
		GenerationStore.Publication restored = store.publishRestore(1, "Back to first");
		assertEquals(3, restored.entry().seq());
		assertEquals(root.entry().contentToken(), restored.entry().contentToken());
		assertEquals(1, restored.entry().restoreOf());
		assertTrue(restored.entry().changes().stream().anyMatch(change -> change.path().equals("config/example.txt")
				&& sha1("content-two").equals(change.fromSha1()) && sha1("content-one").equals(change.toSha1())));
		assertEquals(root.entry().contentToken(), store.loadCurrent().orElseThrow().contentToken());

		// Only the head generation's content objects stay reachable; every other content object is collectable.
		// Policy documents are never collected: the journal's metadata shadow keeps every generation foldable.
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
		GenerationStore.CollectionSummary collection = store.collectUnreachable();
		assertEquals(2, collection.deletedObjects());
		assertFalse(Files.exists(orphan));
		assertFalse(Files.exists(DataRootResolver.objectFile(objects, sha1("content-two"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("content-one"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, second.entry().policySha1())));

		// The head hosting map carries only the head document, the journal, the head policy, and the head tree.
		TreeMap<String, Path> hosted = new TreeMap<>(store.hosting().asMap());
		assertEquals(Set.of(GenerationHosting.HEAD_DOCUMENT_KEY, GenerationHosting.JOURNAL_KEY, sha1("content-one"), current.policySha1()), hosted.keySet());
		for (Path hostedFile : hosted.values()) assertTrue(Files.isRegularFile(hostedFile));
		assertEquals(3, Journal.open(tempDir.resolve("state").resolve("journal.jsonl")).length());
	}

	@Test
	void publishesMutuallyExclusiveVariantsAtTheSamePath() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		String performanceText = "performance-rrls";
		String fantasyText = "fantasy-rrls";
		GenerationStore.Publication publication = store.publish(exclusiveCandidate(performanceText, fantasyText), "Exclusive variants", null);
		String performanceHash = sha1(performanceText);
		String fantasyHash = sha1(fantasyText);
		assertTrue(publication.hostingPaths().asMap().containsKey(performanceHash));
		assertTrue(publication.hostingPaths().asMap().containsKey(fantasyHash));
		ContentTree tree = ContentTree.fromManifest(publication.manifest());
		assertEquals(2, tree.size());
		assertEquals(Set.of(performanceHash, fantasyHash), tree.objectHashes());
		var performance = SelectedTreeComposer.compose(publication.manifest(), GroupSelectionResolver.resolve(publication.manifest(), SelectionIntent.ofEnabled(Set.of("performance")), ClientPlatform.LINUX));
		var fantasy = SelectedTreeComposer.compose(publication.manifest(), GroupSelectionResolver.resolve(publication.manifest(), SelectionIntent.ofEnabled(Set.of("fantasy")), ClientPlatform.LINUX));
		assertEquals(performanceHash, performance.list.iterator().next().sha1);
		assertEquals(fantasyHash, fantasy.list.iterator().next().sha1);
		assertNotEquals(ContentTree.tokenOf(TestPacks.manifest("only", "config/example.txt", performanceText)), publication.entry().contentToken());
		ContentTree replayed = Journal.open(tempDir.resolve("state").resolve("journal.jsonl")).treeAt(publication.entry().seq());
		assertEquals(publication.entry().contentToken(), replayed.token());
		assertEquals(2, replayed.size());
	}

	@Test
	void addingAnExclusiveVariantAtAnExistingPathIsAddedNotChanged() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		store.publish(candidate("one", "content-one"), "First", null);
		GenerationStore.Publication second = store.publish(exclusiveCandidate("content-one", "content-two"), "Add fantasy", null);
		assertEquals(1, second.entry().summary().added());
		assertEquals(0, second.entry().summary().changed());
		assertTrue(second.entry().changes().stream().anyMatch(change -> change.kind() == JournalEntry.Change.Kind.ADDED && sha1("content-two").equals(change.toSha1())));
	}

	/** A restore that drops one of two variants at the same path is one removal: the surviving group keeps its file. */
	@Test
	void aRestoreThatDropsOneOfTwoVariantsRecordsOneRemovalAndKeepsTheSurvivor() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		store.publish(exclusiveCandidate("content-one", "content-two"), "Add fantasy", null);
		assertEquals(2, store.loadCurrent().orElseThrow().tree().filesAt("config/example.txt").size());

		GenerationStore.RevertPreview preview = store.revertPreview(root.entry().seq());
		assertEquals(root.entry().seq(), preview.target().seq());
		assertEquals(List.of(JournalEntry.Change.removed("config/example.txt", sha1("content-two"), "content-two".length())), preview.changes());
		assertEquals(0, preview.summary().added());
		assertEquals(0, preview.summary().changed());
		assertEquals(1, preview.summary().removed());

		GenerationStore.Publication restored = store.publishRestore(root.entry().seq(), "Back to one variant");
		assertEquals(preview.changes(), restored.entry().changes(), "the confirmed diff is the published diff");
		assertEquals(Set.of(sha1("content-one")), store.loadCurrent().orElseThrow().tree().objectHashes());
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("content-one"))));
	}

	@Test
	void aRevertPreviewRefusesTheHeadAndAnUnknownGeneration() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		store.publish(candidate("one", "content-one"), "First", null);

		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(1));
		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(99));
	}

	@Test
	void replaceHeadNotesKeepsIdentityAndResizesTheHostedJournal() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		long seq = store.loadCurrent().orElseThrow().seq();
		String token = store.loadCurrent().orElseThrow().contentToken();
		long before = Files.size(state.resolve("journal.jsonl"));

		JournalEntry updated = store.replaceHeadNotes("Captioned later");
		assertEquals(seq, updated.seq());
		assertEquals(token, updated.contentToken());
		assertEquals("Captioned later", updated.notes());
		assertEquals("First", store.history(10).get(0).notes());
		assertEquals(token, store.loadCurrent().orElseThrow().contentToken());
		long after = Files.size(state.resolve("journal.jsonl"));
		assertTrue(after > before);
		assertEquals(after, store.hosting().hosted(GenerationHosting.JOURNAL_KEY).orElseThrow().size());
	}

	@Test
	void twoStoresOnOneRootNeverPublishOverEachOther() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		int perWriter = 8;
		List<List<ModpackCandidate>> batches = new ArrayList<>();
		for (String writer : List.of("world", "menu")) {
			List<ModpackCandidate> batch = new ArrayList<>();
			for (int i = 0; i < perWriter; i++) batch.add(candidate(writer + i, "content-" + writer + i));
			batches.add(batch);
		}
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<?>> writers = new ArrayList<>();
			for (List<ModpackCandidate> batch : batches) {
				GenerationStore store = new GenerationStore(state, objects);
				writers.add(pool.submit(() -> {
					start.await();
					for (ModpackCandidate candidate : batch) store.publish(candidate, "", null);
					return null;
				}));
			}
			start.countDown();
			for (Future<?> writer : writers) writer.get(60, TimeUnit.SECONDS);
		} finally {
			pool.shutdownNow();
		}

		List<JournalEntry> history = new GenerationStore(state, objects).history(100);
		assertEquals(2 * perWriter, history.size());
		for (int i = 0; i < history.size(); i++) assertEquals(i + 1, history.get(i).seq());
	}

	@Test
	void readsDuringPublishesNeverFailNorUnpinTheNewHead() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("seed", "content-seed"), "", null);
		List<ModpackCandidate> batch = new ArrayList<>();
		for (int i = 0; i < 40; i++) batch.add(candidate("w" + i, "content-w" + i));
		AtomicBoolean done = new AtomicBoolean();
		ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
		ExecutorService pool = Executors.newFixedThreadPool(3);
		try {
			Future<?> writer = pool.submit(() -> {
				try {
					for (ModpackCandidate candidate : batch) {
						GenerationStore.Publication publication = store.publish(candidate, "", null);
						String receipt = receipt(objects);
						for (String sha1 : ContentTree.fromManifest(publication.manifest()).objectHashes())
							assertTrue(receipt.contains(sha1), "the receipt pins the head a publish just promoted");
					}
				} finally {
					done.set(true);
				}
				return null;
			});
			for (int reader = 0; reader < 2; reader++) {
				pool.submit(() -> {
					while (!done.get()) {
						try {
							store.history(5);
							store.hosting();
							store.measureStorage();
							new GenerationStore(state, objects).loadCurrent();
						} catch (Throwable failure) {
							failures.add(failure);
						}
					}
					return null;
				});
			}
			writer.get(120, TimeUnit.SECONDS);
		} finally {
			done.set(true);
			pool.shutdown();
			assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS), "readers stop before the store is deleted");
		}
		assertEquals(List.of(), List.copyOf(failures));
	}

	private static String receipt(Path objects) throws IOException {
		try (var receipts = Files.list(objects.getParent().resolve("object-owners"))) {
			Path receipt = receipts.filter(path -> path.getFileName().toString().endsWith(".server.json")).findFirst().orElseThrow();
			return Files.readString(receipt);
		}
	}

	@Test
	void aReadLeavesATornJournalTailAsItIsAndTheNextLockedWriteRepairsIt() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		GenerationStore writer = new GenerationStore(state, objects);
		writer.publish(candidate("one", "content-one"), "First", null);
		writer.publish(candidate("two", "content-two"), "Second", null);
		Path journal = state.resolve("journal.jsonl");
		Files.writeString(journal, "{\"seq\":3,\"conte", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
		byte[] torn = Files.readAllBytes(journal);

		GenerationStore reader = new GenerationStore(state, objects);
		assertEquals(2, reader.loadCurrent().orElseThrow().seq());
		assertEquals(List.of(1L, 2L), reader.history(10).stream().map(JournalEntry::seq).toList());
		reader.hosting();
		reader.measureStorage();
		assertArrayEquals(torn, Files.readAllBytes(journal), "a read never truncates what may be another process's append");

		new GenerationStore(state, objects).publish(candidate("three", "content-three"), "Third", null);
		assertEquals(List.of(1L, 2L, 3L), Journal.openComplete(journal).entries().stream().map(JournalEntry::seq).toList());
	}

	@Test
	void aReadCreatesAndRewritesNothing() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		assertTrue(new GenerationStore(state, objects).loadCurrent().isEmpty());
		assertFalse(Files.exists(state));

		new GenerationStore(state, objects).publish(candidate("one", "content-one"), "First", null);
		Files.delete(state.resolve("generation.lock"));
		GenerationStore reader = new GenerationStore(state, objects);
		reader.loadCurrent();
		reader.history(5);
		reader.hosting();
		assertFalse(Files.exists(state.resolve("generation.lock")), "a read of intact state never takes the write path");
		Files.delete(state.resolve("current-projection.json"));
		assertEquals(1, new GenerationStore(state, objects).loadCurrent().orElseThrow().seq());
		assertFalse(Files.exists(state.resolve("current-projection.json")), "a read rebuilds a missing projection in memory only");
	}

	@Test
	void aRootUnderALinkedAncestorKeysOneLockBeforeAndAfterItExists() throws Exception {
		Path real = Files.createDirectories(tempDir.resolve("real"));
		Path link = tempDir.resolve("link");
		try {
			Files.createSymbolicLink(link, real);
		} catch (UnsupportedOperationException | IOException unsupported) {
			assumeTrue(false, "this filesystem cannot create symbolic links");
		}
		Path root = link.resolve("instance/automodpack/server");
		Path before = GenerationStore.lockKey(root);
		Files.createDirectories(root);

		assertEquals(root.toRealPath(), before);
		assertEquals(before, GenerationStore.lockKey(root));
	}

	@Test
	void collectThenRestoreFailsLoudlyAboutTheCollectedObjects() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		store.publishRestore(1, "Back to first");
		store.publish(candidate("two", "content-two"), "Second again", null);
		store.collectUnreachable();

		IOException failure = assertThrows(IOException.class, () -> store.publishRestore(1, "No bytes left"));
		assertTrue(failure.getMessage().contains("no longer stored"));
	}

	@Test
	void journalReplayFromRootKeepsRemovedPathHistoryWithoutProjection() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate(Map.of("config/a.txt", "A", "config/b.txt", "B")), "First", null);
		store.publish(candidate(Map.of("config/a.txt", "A2")), "Second", null);
		Files.delete(state.resolve("current-projection.json"));

		// The projection is gone: the slow path replays the journal from the root and the folded
		// ledger must still remember b.txt as a pack tombstone, not as a foreign file.
		GenerationStore.Current current = new GenerationStore(state, objects).loadCurrent().orElseThrow();
		OwnershipLedger.Entry removed = current.ledger().entries().get("config/b.txt");
		assertNotNull(removed);
		assertEquals(OwnershipLedger.Status.TOMBSTONE, removed.currentStatus());
		assertTrue(removed.historicalHashes().stream().anyMatch(content -> content.size() == 1));
	}

	@Test
	void contentTokenIgnoresPolicyOnlyChanges() throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), tempDir.resolve("objects"));
		store.publish(candidate("one", "content-one"), "First", null);
		String before = store.loadCurrent().orElseThrow().contentToken();

		// Same bytes, different group policy: the content token must not move.
		ModpackCandidate renamed = candidate("renamed", "content-one");
		assertEquals(before, ContentTree.tokenOf(renamed.manifest()));
	}

	@Test
	void waitingTrackPublishesThroughTheObjectStoreAndAChangedFileLandsAtTheNextPublish() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path track = tempDir.resolve("waiting-music.ogg");
		Files.write(track, "track-bytes".getBytes(StandardCharsets.UTF_8));
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects, location(objects), track);
		store.publish(candidate("one", "content-one"), "First", null);

		Path object = DataRootResolver.objectFile(objects, sha1("track-bytes"));
		assertEquals("track-bytes", Files.readString(object, StandardCharsets.UTF_8));
		assertTrue(store.hosting().asMap().containsKey(sha1("track-bytes")));

		// A corrupted store object is never a fact to cache: republishing the same track judges the
		// object against its hash and replaces it instead of advertising bytes the server can never serve.
		ImmutableFiles.unprotect(object);
		Files.write(object, "truncated".getBytes(StandardCharsets.UTF_8));
		store.publish(candidate("two", "content-two"), "Second", null);
		assertEquals("track-bytes", Files.readString(object, StandardCharsets.UTF_8));

		// A changed track file lands under its own hash at the next publish.
		Files.write(track, "new-track-bytes".getBytes(StandardCharsets.UTF_8));
		store.publish(candidate("three", "content-three"), "Third", null);
		assertEquals("new-track-bytes", Files.readString(DataRootResolver.objectFile(objects, sha1("new-track-bytes")), StandardCharsets.UTF_8));
		assertTrue(store.hosting().asMap().containsKey(sha1("new-track-bytes")));
	}

	@Test
	void collectKeepsTheAdvertisedWaitingTrack() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path track = tempDir.resolve("waiting-music.ogg");
		Files.write(track, "track-bytes".getBytes(StandardCharsets.UTF_8));
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects, location(objects), track);
		store.publish(candidate("one", "content-one"), "First", null);
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));

		store.collectUnreachable();

		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("track-bytes"))));
		assertFalse(Files.exists(orphan));
	}

	@Test
	void policyOnlyRepublishLandsInTheJournalAndSurvivesAStoreReload() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("one", "content-one"), "First", null);
		String beforeToken = store.loadCurrent().orElseThrow().contentToken();

		// Same bytes, renamed group: the republish appends an empty-changes entry instead of reporting no changes,
		// because the journal is the only truth a policy change can survive a reload through.
		GenerationStore.Publication republished = store.publish(candidate("renamed", "content-one"), "Rename", null);
		assertEquals(2, republished.entry().seq());
		assertEquals(beforeToken, republished.entry().contentToken());
		assertEquals(0, republished.entry().summary().added() + republished.entry().summary().changed() + republished.entry().summary().removed());

		// The projection and the journal head agree: the reload folds the renamed policy, not a stale one.
		GenerationStore reopened = new GenerationStore(state, objects);
		GenerationStore.Current current = reopened.loadCurrent().orElseThrow();
		assertEquals(2, current.seq());
		assertEquals("renamed", current.manifest().toFields().groups.get("main").description);

		// Republishing the very same policy again changes nothing at all: the head stays where it is.
		GenerationStore.Publication unchanged = reopened.publish(candidate("renamed", "content-one"), "Nothing", null);
		assertEquals(2, unchanged.entry().seq());
	}

	@Test
	void journalReplayCorruptionIsArchivedAsideAndTheNextPublishStartsFresh() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		String first = sha1("content-one");
		String second = sha1("content-two");
		GroupManifest manifestOne = manifest("one", "content-one");
		GroupManifest manifestTwo = manifest("two", "content-two");
		String policyOne = storePolicyObject(objects, manifestOne);
		String policyTwo = storePolicyObject(objects, manifestTwo);
		JournalEntry firstEntry = new JournalEntry(1, ContentTree.tokenOf(manifestOne), policyOne, TestPacks.CREATED, "First", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", sha1("previous"), "previous".length(), first, "content-one".length())));
		JournalEntry secondEntry = new JournalEntry(2, ContentTree.tokenOf(manifestTwo), policyTwo, TestPacks.CREATED, "Second", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", first, "content-one".length(), second, "content-two".length())));
		Files.createDirectories(state);
		Files.writeString(state.resolve("journal.jsonl"),
				ConfigTools.COMPACT.toJson(firstEntry.toFields()) + "\n" + ConfigTools.COMPACT.toJson(secondEntry.toFields()) + "\n", StandardCharsets.UTF_8);
		Path journal = state.resolve("journal.jsonl");
		Files.writeString(journal, Files.readString(journal, StandardCharsets.UTF_8).replace(second, sha1("tampered")), StandardCharsets.UTF_8);

		// The replay no longer matches the recorded token: the store is archived aside and restarts empty instead of failing forever.
		GenerationStore reopened = new GenerationStore(state, objects);
		assertTrue(reopened.loadCurrent().isEmpty());
		assertFalse(Files.exists(journal));
		try (var leftovers = Files.list(state)) {
			assertTrue(leftovers.anyMatch(path -> path.getFileName().toString().startsWith("journal.jsonl.corrupt-")));
		}

		GenerationStore.Publication fresh = reopened.publish(candidate("two", "content-two"), "After heal", null);
		assertEquals(1, fresh.entry().seq());
	}

	@Test
	void aStoreMissingItsPolicyDocumentsRestartsEmptyInsteadOfFailingForever() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(state, objects);
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);

		// No projection view and no policy object to rebuild it from: the state an interrupted publish can leave behind.
		Files.delete(state.resolve("current-projection.json"));
		Files.delete(DataRootResolver.objectFile(objects, root.entry().policySha1()));

		GenerationStore reopened = new GenerationStore(state, objects);
		assertTrue(reopened.loadCurrent().isEmpty());

		GenerationStore.Publication fresh = reopened.publish(candidate("one", "content-one"), "After heal", null);
		assertEquals(1, fresh.entry().seq());
		assertEquals(root.entry().contentToken(), fresh.entry().contentToken());
	}

	/** Policy objects are the only store content nothing else reads back, so their address is their verification: divergent bytes under an unchanged name must never become hosting truth. */
	@Test
	void tamperedPolicyBytesAreRejectedByRestoreAndArchivedAsideByTheRebuild() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(state, objects);
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);

		// A same-privilege tamper: a validator-passing document of different bytes under the unchanged address.
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "one";
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("8", false, sha1("tampered"), null));
		fields.groups = Map.of("main", group);
		Path policyObject = DataRootResolver.objectFile(objects, root.entry().policySha1());
		Files.write(policyObject, ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));

		// The restore path fails loudly instead of serving the forged document as a new generation.
		GenerationStore restoring = new GenerationStore(state, objects);
		assertThrows(IOException.class, () -> restoring.publishRestore(1, "Restore the tampered generation"));

		// The rebuild path archives the store aside and restarts empty, exactly like any other unusable journal content.
		Files.delete(state.resolve("current-projection.json"));
		GenerationStore reopened = new GenerationStore(state, objects);
		assertTrue(reopened.loadCurrent().isEmpty());
		try (var leftovers = Files.list(state)) {
			assertTrue(leftovers.anyMatch(path -> path.getFileName().toString().startsWith("journal.jsonl.corrupt-")));
		}
	}

	@Test
	void headDocumentCarriesIdentityPolicyAndLedger() throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), tempDir.resolve("objects"));
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);

		Path projection = tempDir.resolve("state").resolve("current-projection.json");
		GenerationJsons.HeadDocumentFields fields = ConfigToolsRead.read(projection);
		assertEquals(2, fields.journalHead);
		assertEquals(sha1("content-two"), fileEntry(fields).sha1);
		assertEquals("abc1234", fields.policy.modpackId);
		assertNotNull(fields.ownershipLedger.digest);
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields fileEntry(GenerationJsons.HeadDocumentFields fields) {
		return fields.policy.groups.get("main").files.get("config/example.txt");
	}

	private static GroupManifest manifest(String description, String content) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length()), false, sha1(content), null));
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	private static String storePolicyObject(Path objects, GroupManifest manifest) throws IOException {
		byte[] bytes = ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8);
		String policySha1 = HashUtils.sha1(bytes);
		Path object = DataRootResolver.objectFile(objects, policySha1);
		Files.createDirectories(object.getParent());
		Files.write(object, bytes);
		return policySha1;
	}

	private ModpackCandidate candidate(Map<String, String> files) throws IOException {
		Path staging = Files.createDirectories(tempDir.resolve("state").resolve("staging"));
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> entries = new TreeMap<>();
		TreeMap<String, StagedObject> staged = new TreeMap<>();
		for (var entry : files.entrySet()) {
			Path stagedPath = Files.createTempFile(staging, "candidate-", ".staged");
			Files.writeString(stagedPath, entry.getValue(), StandardCharsets.UTF_8);
			String hash = sha1(entry.getValue());
			entries.put(entry.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(entry.getValue().length()), false, hash, null));
			staged.put(hash, new StagedObject(hash, entry.getValue().length(), stagedPath));
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "multi";
		group.files = entries;
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
	}

	private ModpackCandidate exclusiveCandidate(String performanceContent, String fantasyContent) throws IOException {
		Path staging = Files.createDirectories(tempDir.resolve("state").resolve("staging"));
		Path performanceFile = Files.createTempFile(staging, "performance-", ".staged");
		Path fantasyFile = Files.createTempFile(staging, "fantasy-", ".staged");
		Files.writeString(performanceFile, performanceContent, StandardCharsets.UTF_8);
		Files.writeString(fantasyFile, fantasyContent, StandardCharsets.UTF_8);
		String performanceHash = sha1(performanceContent);
		String fantasyHash = sha1(fantasyContent);
		var variant = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		variant.name = "Variant";
		variant.pick = CategoryPickMode.AT_MOST_ONE;
		var performance = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		performance.category = "variant";
		performance.selection = GroupSelectionMode.OPTIONAL;
		performance.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(performanceContent.length()), false, performanceHash, null));
		var fantasy = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		fantasy.category = "variant";
		fantasy.selection = GroupSelectionMode.OPTIONAL;
		fantasy.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(fantasyContent.length()), false, fantasyHash, null));
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.categories = Map.of("variant", variant);
		fields.groups = Map.of("performance", performance, "fantasy", fantasy);
		TreeMap<String, StagedObject> staged = new TreeMap<>();
		staged.put(performanceHash, stagedObject(performanceFile, performanceHash, performanceContent.length()));
		staged.put(fantasyHash, stagedObject(fantasyFile, fantasyHash, fantasyContent.length()));
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
	}

	private ModpackCandidate candidate(String description, String content) throws IOException {
		Path staging = Files.createDirectories(tempDir.resolve("state").resolve("staging"));
		Path staged = Files.createTempFile(staging, "candidate-", ".staged");
		Files.writeString(staged, content, StandardCharsets.UTF_8);
		String hash = sha1(content);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length()), false, hash, null));
		fields.groups = Map.of("main", group);
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		return new ModpackCandidate(manifest, new TreeMap<>(Map.of(hash, stagedObject(staged, hash, content.length()))), List.of());
	}

	private StagedObject stagedObject(Path staged, String hash, long size) throws IOException {
		return new StagedObject(hash, size, staged);
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	private static final class ConfigToolsRead {
		static GenerationJsons.HeadDocumentFields read(Path path) throws IOException {
			return ConfigTools.read(path, GenerationJsons.HeadDocumentFields.class).orElseThrow();
		}
	}

	private static DataRootResolver.Location location(Path objects) {
		return new DataRootResolver.Location(objects.getParent(), HashUtils.sha1("test:" + objects), objects.getParent());
	}
}
