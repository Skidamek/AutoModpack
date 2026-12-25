package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.RetentionPolicy;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Publication, restore, collection, recovery, and shared-root behaviour of the server generation store. */

class GenerationStoreTest extends ServerGenerationFixtures {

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
		assertTrue(
				second.entry()
						.changes()
						.stream()
						.anyMatch(
								change -> change.path().equals("config/example.txt")
										&& change.toSha1().equals(sha1("content-two"))));
		GenerationStore.Publication restored = store.publishRestore(1, "Back to first");
		assertEquals(3, restored.entry().seq());
		assertEquals(root.entry().contentToken(), restored.entry().contentToken());
		assertEquals(1, restored.entry().restoreOf());
		assertTrue(
				restored.entry()
						.changes()
						.stream()
						.anyMatch(
								change -> change.path().equals("config/example.txt")
										&& sha1("content-two").equals(change.fromSha1())
										&& sha1("content-one").equals(change.toSha1())));
		assertEquals(root.entry().contentToken(), store.loadCurrent().orElseThrow().contentToken());
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
		GenerationStore.CollectionSummary collection = store.collect(RetentionPolicy.newest(1));
		assertEquals(2, collection.deletedObjects());
		assertFalse(Files.exists(orphan));
		assertFalse(Files.exists(DataRootResolver.objectFile(objects, sha1("content-two"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("content-one"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, second.entry().policySha1())));
		TreeMap<String, Path> hosted = new TreeMap<>(store.hosting().asMap());
		assertEquals(
				Set.of(
						GenerationHosting.HEAD_DOCUMENT_KEY, GenerationHosting.JOURNAL_KEY, sha1("content-one"),
						current.policySha1()),
				hosted.keySet());
		for (Path hostedFile : hosted.values()) assertTrue(Files.isRegularFile(hostedFile));
		assertEquals(3, Journal.open(tempDir.resolve("state").resolve("journal.jsonl")).length());
	}

	@Test
	void exclusiveVariantsRevertPreviewAndRestoreKeepTheHeadAndTheSurvivor() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		String performanceText = "performance-rrls";
		String fantasyText = "fantasy-rrls";
		GenerationStore.Publication publication = store
				.publish(exclusiveCandidate(performanceText, fantasyText), "Exclusive variants", null);
		String performanceHash = sha1(performanceText);
		String fantasyHash = sha1(fantasyText);
		assertTrue(publication.hostingPaths().asMap().containsKey(performanceHash));
		assertTrue(publication.hostingPaths().asMap().containsKey(fantasyHash));
		ContentTree tree = ContentTree.fromManifest(publication.manifest());
		assertEquals(2, tree.size());
		assertEquals(Set.of(performanceHash, fantasyHash), tree.objectHashes());
		var performance = SelectedModpackTarget.compose(
				publication.manifest(), SelectionIntent.ofEnabled(Set.of("performance")), ClientPlatform.LINUX);
		assertEquals(performanceHash, performance.list.iterator().next().sha1);
		assertNotEquals(
				ContentTree.tokenOf(TestPacks.manifest("only", "config/example.txt", performanceText)),
				publication.entry().contentToken());
		ContentTree replayed = Journal.open(tempDir.resolve("state").resolve("journal.jsonl"))
				.treeAt(publication.entry().seq());
		assertEquals(publication.entry().contentToken(), replayed.token());
		assertEquals(2, replayed.size());
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		store.publish(exclusiveCandidate("content-one", "content-two"), "Add fantasy", null);
		GenerationStore.RevertPreview preview = store.revertPreview(root.entry().seq());
		assertEquals(root.entry().seq(), preview.target().seq());
		assertEquals(
				List.of(JournalEntry.Change.removed("config/example.txt", sha1("content-two"), "content-two".length())),
				preview.changes());
		assertEquals(0, preview.summary().added());
		assertEquals(0, preview.summary().changed());
		assertEquals(1, preview.summary().removed());
		GenerationStore.Publication restored = store.publishRestore(root.entry().seq(), "Back to one variant");
		assertEquals(preview.changes(), restored.entry().changes(), "the confirmed diff is the published diff");
		assertEquals(Set.of(sha1("content-one")), store.loadCurrent().orElseThrow().tree().objectHashes());
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("content-one"))));
		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(restored.entry().seq()));
		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(99));
	}

	@Test
	void addingAnExclusiveVariantAtAnExistingPathIsAddedNotChanged() throws Exception {
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects);
		store.publish(candidate("one", "content-one"), "First", null);
		GenerationStore.Publication second = store
				.publish(exclusiveCandidate("content-one", "content-two"), "Add fantasy", null);
		assertEquals(1, second.entry().summary().added());
		assertEquals(0, second.entry().summary().changed());
		assertTrue(
				second.entry()
						.changes()
						.stream()
						.anyMatch(
								change -> change.kind() == JournalEntry.Change.Kind.ADDED
										&& sha1("content-two").equals(change.toSha1())));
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
		assertTrue(Files.size(state.resolve("journal.jsonl")) > before);
		assertEquals(
				Files.size(state.resolve("journal.jsonl")),
				store.hosting().hosted(GenerationHosting.JOURNAL_KEY).orElseThrow().size());
	}

	@Test
	void twoStoresOnOneRootNeverPublishOverEachOtherAndReadersNeverFailOrUnpinTheHead() throws Exception {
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
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("seed", "content-seed"), "", null);
		List<ModpackCandidate> batch = new ArrayList<>();
		for (int i = 0; i < 40; i++) batch.add(candidate("r" + i, "content-r" + i));
		AtomicBoolean done = new AtomicBoolean();
		ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
		ExecutorService readers = Executors.newFixedThreadPool(3);
		try {
			Future<?> writer = readers.submit(() -> {
				try {
					for (ModpackCandidate candidate : batch) {
						GenerationStore.Publication publication = store.publish(candidate, "", null);
						String receipt = receipt(objects);
						for (String sha1 : ContentTree.fromManifest(publication.manifest()).objectHashes()) {
							assertTrue(receipt.contains(sha1), "the receipt pins the head a publish just promoted");
						}
					}
				} finally {
					done.set(true);
				}
				return null;
			});
			for (int reader = 0; reader < 2; reader++) {
				readers.submit(() -> {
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
			readers.shutdown();
			assertTrue(readers.awaitTermination(60, TimeUnit.SECONDS), "readers stop before the store is deleted");
		}
		assertEquals(List.of(), List.copyOf(failures));
	}

	@Test
	void tornTailReadsRepairOnTheNextWriteAndReadsCreateNothing() throws Exception {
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
		assertArrayEquals(
				torn, Files.readAllBytes(journal), "a read never truncates what may be another process's append");
		assertFalse(leftovers(state, "journal.jsonl.corrupt-"), "a torn tail is ignored, not archived as corruption");
		new GenerationStore(state, objects).publish(candidate("three", "content-three"), "Third", null);
		assertEquals(
				List.of(1L, 2L, 3L), Journal.openComplete(journal).entries().stream().map(JournalEntry::seq).toList());
		Path emptyState = tempDir.resolve("empty-state");
		assertTrue(new GenerationStore(emptyState, tempDir.resolve("empty-objects")).loadCurrent().isEmpty());
		assertFalse(Files.exists(emptyState));
		new GenerationStore(state, objects).publish(candidate("four", "content-four"), "Fourth", null);
		Files.delete(state.resolve("generation.lock"));
		GenerationStore quiet = new GenerationStore(state, objects);
		quiet.loadCurrent();
		quiet.history(5);
		quiet.hosting();
		assertFalse(
				Files.exists(state.resolve("generation.lock")), "a read of intact state never takes the write path");
		Files.delete(state.resolve("current-projection.json"));
		assertEquals(4, new GenerationStore(state, objects).loadCurrent().orElseThrow().seq());
		assertFalse(
				Files.exists(state.resolve("current-projection.json")),
				"a read rebuilds a missing projection in memory only");
	}

	@Test
	void collectThenRestoreFailsLoudlyAndReplayKeepsRemovedPathHistory() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path state = tempDir.resolve("state");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		store.publishRestore(1, "Back to first");
		store.publish(candidate("two", "content-two"), "Second again", null);
		store.collect(RetentionPolicy.newest(1));
		assertThrows(
				GenerationStore.MissingVersionFilesException.class, () -> store.publishRestore(1, "No bytes left"));
		store.publish(candidate(Map.of("config/a.txt", "A", "config/b.txt", "B")), "First", null);
		store.publish(candidate(Map.of("config/a.txt", "A2")), "Second", null);
		Files.delete(state.resolve("current-projection.json"));
		GenerationStore.Current current = new GenerationStore(state, objects).loadCurrent().orElseThrow();
		OwnershipLedger.Entry removed = current.ledger().entries().get("config/b.txt");
		assertNotNull(removed);
		assertEquals(OwnershipLedger.Status.TOMBSTONE, removed.currentStatus());
		assertTrue(removed.historicalHashes().stream().anyMatch(content -> content.size() == 1));
	}

	@Test
	void contentTokenIgnoresPolicyOnlyChangesWhileTheJournalStillCarriesThem() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("one", "content-one"), "First", null);
		String beforeToken = store.loadCurrent().orElseThrow().contentToken();
		assertEquals(beforeToken, ContentTree.tokenOf(candidate("renamed", "content-one").manifest()));
		GenerationStore.Publication republished = store.publish(candidate("renamed", "content-one"), "Rename", null);
		assertEquals(2, republished.entry().seq());
		assertEquals(beforeToken, republished.entry().contentToken());
		assertEquals(
				0, republished.entry().summary().added() + republished.entry().summary().changed()
						+ republished.entry().summary().removed());
		GenerationStore.Current current = new GenerationStore(state, objects).loadCurrent().orElseThrow();
		assertEquals(2, current.seq());
		assertEquals("renamed", current.manifest().toFields().groups.get("main").description);
		assertEquals(
				2,
				new GenerationStore(state, objects).publish(candidate("renamed", "content-one"), "Nothing", null)
						.entry()
						.seq(),
				"a true no-change leaves the head untouched");
	}

	@Test
	void waitingTrackPublishesThroughTheObjectStoreAndCollectKeepsIt() throws Exception {
		Path objects = tempDir.resolve("objects");
		Path track = tempDir.resolve("waiting-music.ogg");
		Files.write(track, "track-bytes".getBytes(StandardCharsets.UTF_8));
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), objects, location(objects), track);
		store.publish(candidate("one", "content-one"), "First", null);
		Path object = DataRootResolver.objectFile(objects, sha1("track-bytes"));
		assertEquals("track-bytes", Files.readString(object, StandardCharsets.UTF_8));
		assertTrue(store.hosting().asMap().containsKey(sha1("track-bytes")));
		ImmutableFiles.unprotect(object);
		Files.write(object, "truncated".getBytes(StandardCharsets.UTF_8));
		store.publish(candidate("two", "content-two"), "Second", null);
		assertEquals(
				"track-bytes", Files.readString(object, StandardCharsets.UTF_8),
				"a corrupted object is judged against its hash and replaced");
		Files.write(track, "new-track-bytes".getBytes(StandardCharsets.UTF_8));
		store.publish(candidate("three", "content-three"), "Third", null);
		assertEquals(
				"new-track-bytes", Files.readString(
						DataRootResolver.objectFile(objects, sha1("new-track-bytes")), StandardCharsets.UTF_8));
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
		store.collect(RetentionPolicy.newest(1));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("new-track-bytes"))));
		assertFalse(Files.exists(orphan));
	}

	@Test
	void unusableJournalsAndPoliciesAreArchivedAsideAndTheNextPublishStartsFresh() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		String first = sha1("content-one");
		String second = sha1("content-two");
		GroupManifest manifestOne = manifest("one", "content-one");
		GroupManifest manifestTwo = manifest("two", "content-two");
		JournalEntry firstEntry = new JournalEntry(
				1, ContentTree.tokenOf(manifestOne), storePolicyObject(objects, manifestOne), TestPacks.CREATED,
				"First", JournalEntry.NO_RESTORE,
				List.of(
						new JournalEntry.Change(
								"config/example.txt", sha1("previous"), "previous".length(), first,
								"content-one".length())));
		JournalEntry secondEntry = new JournalEntry(
				2, ContentTree.tokenOf(manifestTwo), storePolicyObject(objects, manifestTwo), TestPacks.CREATED,
				"Second", JournalEntry.NO_RESTORE,
				List.of(
						new JournalEntry.Change(
								"config/example.txt", first, "content-one".length(), second, "content-two".length())));
		Files.createDirectories(state);
		Files.writeString(
				state.resolve("journal.jsonl"), ConfigTools.COMPACT.toJson(firstEntry.toFields()) + "\n"
						+ ConfigTools.COMPACT.toJson(secondEntry.toFields()) + "\n",
				StandardCharsets.UTF_8);
		Path journal = state.resolve("journal.jsonl");
		Files.writeString(
				journal, Files.readString(journal, StandardCharsets.UTF_8).replace(second, sha1("tampered")),
				StandardCharsets.UTF_8);
		GenerationStore reopened = new GenerationStore(state, objects);
		assertTrue(reopened.loadCurrent().isEmpty());
		assertFalse(Files.exists(journal));
		assertTrue(leftovers(state, "journal.jsonl.corrupt-"));
		assertEquals(1, reopened.publish(candidate("two", "content-two"), "After heal", null).entry().seq());
		Path missingState = tempDir.resolve("missing-state");
		Path missingObjects = tempDir.resolve("missing-objects");
		GenerationStore store = new GenerationStore(missingState, missingObjects);
		GenerationStore.Publication root = store.publish(candidate(missingState, "one", "content-one"), "First", null);
		Files.delete(missingState.resolve("current-projection.json"));
		Files.delete(DataRootResolver.objectFile(missingObjects, root.entry().policySha1()));
		GenerationStore healed = new GenerationStore(missingState, missingObjects);
		assertTrue(healed.loadCurrent().isEmpty());
		GenerationStore.Publication fresh = healed
				.publish(candidate(missingState, "one", "content-one"), "After heal", null);
		assertEquals(1, fresh.entry().seq());
		assertEquals(root.entry().contentToken(), fresh.entry().contentToken());
		Path tamperedState = tempDir.resolve("tampered-state");
		Path tamperedObjects = tempDir.resolve("tampered-objects");
		GenerationStore tampered = new GenerationStore(tamperedState, tamperedObjects);
		GenerationStore.Publication tamperedRoot = tampered
				.publish(candidate(tamperedState, "one", "content-one"), "First", null);
		tampered.publish(candidate(tamperedState, "two", "content-two"), "Second", null);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "one";
		group.files = Map.of("config/example.txt", new GroupFileFields("8", false, sha1("tampered"), null));
		fields.groups = Map.of("main", group);
		Files.write(
				DataRootResolver.objectFile(tamperedObjects, tamperedRoot.entry().policySha1()),
				ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
		assertThrows(
				IOException.class, () -> new GenerationStore(tamperedState, tamperedObjects)
						.publishRestore(1, "Restore the tampered generation"));
		Files.delete(tamperedState.resolve("current-projection.json"));
		assertTrue(new GenerationStore(tamperedState, tamperedObjects).loadCurrent().isEmpty());
		assertTrue(leftovers(tamperedState, "journal.jsonl.corrupt-"));
	}

	@Test
	void headDocumentCarriesIdentityPolicyAndLedger() throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), tempDir.resolve("objects"));
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		GenerationJsons.HeadDocumentFields fields = ConfigTools.read(
				tempDir.resolve("state").resolve("current-projection.json"), GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals(2, fields.journalHead);
		assertEquals(sha1("content-two"), fields.policy.groups.get("main").files.get("config/example.txt").sha1);
		assertEquals("abc1234", fields.policy.modpackId);
		assertNotNull(fields.ownershipLedger.digest);
	}

	@Test
	void clientHostsOnOneSharedRootNeverCollectEachOtherAndRestoresArePinned() throws Exception {
		Path shared = tempDir.resolve("shared-data");
		Path objects = shared.resolve("objects");
		Path instanceA = tempDir.resolve("instA/automodpack/server");
		Path instanceB = tempDir.resolve("instB/automodpack/server");
		GenerationStore a = new GenerationStore(instanceA, objects, location(shared, "instA"), null);
		GenerationStore b = new GenerationStore(instanceB, objects, location(shared, "instB"), null);
		b.publish(sharedCandidate(instanceB, "aaaaaa1", "bytes-of-B"), "B root", null);
		a.publish(sharedCandidate(instanceA, "bbbbbb2", "bytes-of-A"), "A root", null);
		b.collect(RetentionPolicy.newest(1));
		a.collect(RetentionPolicy.newest(1));
		try (var receipts = Files.list(shared.resolve("object-owners"))) {
			assertEquals(2, receipts.filter(path -> path.getFileName().toString().endsWith(".server.json")).count());
		}
		for (Path served : new GenerationStore(instanceB, objects, location(shared, "instB"), null).hosting()
				.asMap()
				.values()) {
			assertTrue(Files.isRegularFile(served), "B's served file survives A's collect: " + served);
		}
		Path hostState = tempDir.resolve("hostInst/automodpack/server");
		GenerationStore host = new GenerationStore(hostState, objects, location(shared, "hostInst"), null);
		GenerationStore.Publication publication = host
				.publish(sharedCandidate(hostState, "ccccccc", "hosted-bytes"), "root", null);
		ClientStorage other = TestDataRoot.open(tempDir.resolve("otherInst"), shared);
		ClientObjectStore.pruneUnreachableObjects(other);
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("hosted-bytes"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, publication.entry().policySha1())));
		host.publish(sharedCandidate(hostState, "ccccccc", "second-bytes"), "second", null);
		new GenerationStore(hostState, objects, location(shared, "hostInst"), null).publishRestore(1, "back");
		ClientObjectStore.pruneUnreachableObjects(TestDataRoot.open(tempDir.resolve("otherInst2"), shared));
		assertTrue(
				Files.exists(DataRootResolver.objectFile(objects, sha1("hosted-bytes"))),
				"a restored generation is pinned before it becomes the head");
	}

	@Test
	void anotherInstanceNeverDeletesAVersionThisHostCanStillRevertTo() throws Exception {
		Path shared = tempDir.resolve("shared-data");
		Path objects = shared.resolve("objects");
		Path state = tempDir.resolve("host/automodpack/server");
		GenerationStore host = new GenerationStore(state, objects, location(shared, "host"), null);
		host.publish(sharedCandidate(state, "ccccccc", "first-bytes"), "first", null);
		host.publish(sharedCandidate(state, "ccccccc", "second-bytes"), "second", null);

		StorageCleanUp.cleanUp(TestDataRoot.open(tempDir.resolve("client"), shared), CleanUpChoice.ONLY_UNNEEDED);

		assertEquals(Set.of(1L, 2L), host.restorableVersions());
		host.publishRestore(1, "back");
		assertEquals(sha1("first-bytes"), host.loadCurrent().orElseThrow().tree().objectHashes().iterator().next());
	}

	@Test
	void pruneKeepsTheRetainedVersionsAndHistoryNamesTheOnesThatLostTheirFiles() throws Exception {
		Path objects = tempDir.resolve("objects");
		AtomicReference<RetentionPolicy> retention = new AtomicReference<>();
		GenerationStore store = new GenerationStore(
				tempDir.resolve("state"), objects, location(objects), null, retention::get);
		for (String version : List.of("one", "two", "three", "four")) {
			store.publish(candidate(version, "content-" + version), version, null);
		}
		assertEquals(0, store.prune().deletedObjects(), "without a policy every version stays");

		GenerationStore.CollectionSummary preview = store.previewCollect(RetentionPolicy.newest(2));
		assertEquals(Set.of(1L, 2L, 3L, 4L), store.restorableVersions(), "a preview deletes nothing");
		retention.set(RetentionPolicy.newest(2));
		assertEquals(preview, store.prune());
		assertEquals(2, preview.lostVersions());
		assertEquals(2, preview.deletedObjects());

		assertEquals(Set.of(3L, 4L), store.restorableVersions());
		assertEquals(4, store.history(10).size());
		assertThrows(GenerationStore.MissingVersionFilesException.class, () -> store.revertPreview(1));
		assertEquals(3, store.revertPreview(3).target().seq());

		store.publish(candidate("one", "content-one"), "one again", null);
		assertEquals(Set.of(1L, 3L, 4L, 5L), store.restorableVersions(), "the same files make the version whole again");
	}

	@Test
	void warmCacheReusesUnchangedStampsAndInvalidatesAfterExternalJournalOrProjectionChanges() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		Path journal = state.resolve("journal.jsonl");
		Path projection = state.resolve("current-projection.json");
		GenerationStore store = new GenerationStore(state, objects);
		store.publish(candidate("one", "content-one"), "First", null);
		GenerationStore.Current warm = store.loadCurrent().orElseThrow();
		assertSame(warm, store.loadPinned().orElseThrow(), "unchanged stamps reuse the warm current in a locked path");

		GenerationStore other = new GenerationStore(state, objects);
		other.publish(candidate("two", "content-two"), "Second", null);
		GenerationStore.Current second = store.loadCurrent().orElseThrow();
		assertNotSame(warm, second, "an external journal append invalidates the cached head");
		assertEquals(2, second.seq());
		assertSame(second, store.loadPinned().orElseThrow());

		byte[] secondProjection = Files.readAllBytes(projection);
		other.publish(candidate("three", "content-three"), "Third", null);
		GenerationStore.Current third = store.loadPinned().orElseThrow();
		assertNotSame(second, third, "an external locked write invalidates the cached head");
		assertEquals(3, third.seq());
		assertSame(third, store.loadPinned().orElseThrow());
		assertFalse(Arrays.equals(secondProjection, Files.readAllBytes(projection)));

		Files.write(projection, secondProjection);
		GenerationStore.Current healed = store.loadPinned().orElseThrow();
		assertNotSame(third, healed, "an external projection rewrite invalidates the cached head");
		assertEquals(3, healed.seq());
		GenerationJsons.HeadDocumentFields restored = ConfigTools
				.read(projection, GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals(3, restored.journalHead, "the locked load rewrites the stale projection from the journal");

		GenerationStore.Current beforeNotes = store.loadCurrent().orElseThrow();
		other.replaceHeadNotes("Captioned later");
		assertTrue(Files.size(journal) > 0);
		GenerationStore.Current afterNotes = store.loadPinned().orElseThrow();
		assertNotSame(beforeNotes, afterNotes, "an external journal rewrite invalidates the cached head");
		assertEquals(3, afterNotes.seq());
		assertEquals("Captioned later", store.history(10).get(2).notes());
	}

	@Test
	void sameSizeJournalNotesAndProjectionRewritesInvalidateWarmStateEvenWithPreservedMtime() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		Path track = tempDir.resolve("waiting-music.ogg");
		Files.writeString(track, "track-one", StandardCharsets.UTF_8);
		GenerationStore store = new GenerationStore(state, objects, location(objects), track);
		store.publish(candidate("one", "content-one"), "First", null);
		GenerationStore.Current warm = store.loadCurrent().orElseThrow();
		Path journal = state.resolve("journal.jsonl");
		Path projection = state.resolve("current-projection.json");
		long journalSize = Files.size(journal);
		FileTime journalMtime = Files.getLastModifiedTime(journal);

		GenerationStore other = new GenerationStore(state, objects, location(objects), track);
		other.replaceHeadNotes("Fifth");
		assertEquals(journalSize, Files.size(journal), "the journal notes rewrite must keep the byte length");
		Files.setLastModifiedTime(journal, journalMtime);
		assertEquals(
				"Fifth", store.history(10).get(0).notes(), "a same-size journal rewrite invalidates the warm view");
		assertNotSame(warm, store.loadPinned().orElseThrow());

		GenerationStore.Current beforeProjection = store.loadCurrent().orElseThrow();
		long projectionSize = Files.size(projection);
		FileTime projectionMtime = Files.getLastModifiedTime(projection);
		Files.writeString(track, "track-two", StandardCharsets.UTF_8);
		other.publish(candidate("one", "content-one"), "First", null);
		assertEquals(
				projectionSize, Files.size(projection), "the waiting track rewrite must keep the projection length");
		Files.setLastModifiedTime(projection, projectionMtime);
		GenerationStore.Current afterProjection = store.loadPinned().orElseThrow();
		assertNotSame(beforeProjection, afterProjection, "a same-size projection rewrite invalidates the warm view");
		assertEquals(sha1("track-two"), afterProjection.waitingMusicSha1());
		assertTrue(store.hosting().asMap().containsKey(sha1("track-two")));
	}

	@Test
	void fingerprintKeyedPolicyCacheInvalidatesWhenAPolicyObjectChanges() throws Exception {
		Path state = tempDir.resolve("state");
		Path objects = tempDir.resolve("objects");
		GenerationStore store = new GenerationStore(state, objects);
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		Files.delete(state.resolve("current-projection.json"));
		GenerationStore.Current rebuilt = store.loadCurrent().orElseThrow();
		assertEquals(2, rebuilt.seq());
		Path policy = DataRootResolver.objectFile(objects, root.entry().policySha1());
		byte[] original = Files.readAllBytes(policy);
		byte[] tampered = ConfigTools.GSON.toJson(candidate("two", "content-one").manifest().toFields())
				.getBytes(StandardCharsets.UTF_8);
		assertEquals(original.length, tampered.length, "the tampered policy must keep the exact byte length");
		Files.write(policy, tampered);
		assertThrows(IOException.class, () -> store.publishRestore(1, "Restore the tampered policy"));
	}

	@Test
	void upgradedStorePinsItselfAtBootAndRetiresItsOldReceiptOnlyOnItsOwnRoot() throws Exception {
		Path instance = tempDir.resolve("server");
		Path ownRoot = instance.resolve("automodpack/server/data");
		Path objects = ownRoot.resolve("objects");
		Path state = instance.resolve("automodpack/server");
		new GenerationStore(state, objects).publish(sharedCandidate(state, "ddddddd", "legacy-bytes"), "root", null);
		new GenerationStore(state, objects).collect(RetentionPolicy.newest(1));
		assertEquals(List.of(legacyReceipt(objects)), receipts(ownRoot));
		DataRootResolver.Location own = new DataRootResolver.Location(ownRoot, HashUtils.sha1("server"), instance);
		new GenerationStore(state, objects, own, null).loadPinned();
		assertEquals(List.of(own.ownerId() + ".server.json"), receipts(ownRoot));
		Path shared = tempDir.resolve("shared-data");
		Path sharedObjects = shared.resolve("objects");
		Path clientState = tempDir.resolve("client/automodpack/server");
		new GenerationStore(clientState, sharedObjects)
				.publish(sharedCandidate(clientState, "eeeeeee", "client-bytes"), "root", null);
		new GenerationStore(clientState, sharedObjects).collect(RetentionPolicy.newest(1));
		new GenerationStore(clientState, sharedObjects, location(shared, "client"), null).loadPinned();
		assertTrue(
				receipts(shared).contains(legacyReceipt(sharedObjects)),
				"a shared root keeps the receipt another instance may still rely on");
	}
}
