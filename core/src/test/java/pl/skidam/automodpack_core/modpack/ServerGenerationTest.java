package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Environment;
import pl.skidam.automodpack_core.Hosting;
import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.loader.LoaderManagerService.ModPlatform;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidateScanner;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.generation.ContentRef;
import pl.skidam.automodpack_core.modpack.generation.ContentTree;
import pl.skidam.automodpack_core.modpack.generation.GenerationDiff;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.ClientPlatform;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionResolver;
import pl.skidam.automodpack_core.modpack.group.SelectedTreeComposer;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.modpack.group.ServerSideModExclusion;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;

/** The server generation store, its journal and diff, the ownership ledger, patch notes, and the executor around them. */

class ServerGenerationTest {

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
		GenerationStore.Publication restored = store.publishRestore(1, "Back to first");
		assertEquals(3, restored.entry().seq());
		assertEquals(root.entry().contentToken(), restored.entry().contentToken());
		assertEquals(1, restored.entry().restoreOf());
		assertTrue(restored.entry().changes().stream().anyMatch(change -> change.path().equals("config/example.txt") && sha1("content-two").equals(change.fromSha1())
				&& sha1("content-one").equals(change.toSha1())));
		assertEquals(root.entry().contentToken(), store.loadCurrent().orElseThrow().contentToken());
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
		GenerationStore.CollectionSummary collection = store.collectUnreachable();
		assertEquals(2, collection.deletedObjects());
		assertFalse(Files.exists(orphan));
		assertFalse(Files.exists(DataRootResolver.objectFile(objects, sha1("content-two"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("content-one"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, second.entry().policySha1())));
		TreeMap<String, Path> hosted = new TreeMap<>(store.hosting().asMap());
		assertEquals(Set.of(GenerationHosting.HEAD_DOCUMENT_KEY, GenerationHosting.JOURNAL_KEY, sha1("content-one"), current.policySha1()), hosted.keySet());
		for (Path hostedFile : hosted.values()) assertTrue(Files.isRegularFile(hostedFile));
		assertEquals(3, Journal.open(tempDir.resolve("state").resolve("journal.jsonl")).length());
	}

	@Test
	void exclusiveVariantsRevertPreviewAndRestoreKeepTheHeadAndTheSurvivor() throws Exception {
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
		var performance = SelectedTreeComposer.compose(publication.manifest(),
				GroupSelectionResolver.resolve(publication.manifest(), SelectionIntent.ofEnabled(Set.of("performance")), ClientPlatform.LINUX));
		assertEquals(performanceHash, performance.list.iterator().next().sha1);
		assertNotEquals(ContentTree.tokenOf(TestPacks.manifest("only", "config/example.txt", performanceText)), publication.entry().contentToken());
		ContentTree replayed = Journal.open(tempDir.resolve("state").resolve("journal.jsonl")).treeAt(publication.entry().seq());
		assertEquals(publication.entry().contentToken(), replayed.token());
		assertEquals(2, replayed.size());
		GenerationStore.Publication root = store.publish(candidate("one", "content-one"), "First", null);
		store.publish(exclusiveCandidate("content-one", "content-two"), "Add fantasy", null);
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
		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(restored.entry().seq()));
		assertThrows(IllegalArgumentException.class, () -> store.revertPreview(99));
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
		assertEquals(Files.size(state.resolve("journal.jsonl")), store.hosting().hosted(GenerationHosting.JOURNAL_KEY).orElseThrow().size());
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
						for (String sha1 : ContentTree.fromManifest(publication.manifest()).objectHashes()) assertTrue(receipt.contains(sha1), "the receipt pins the head a publish just promoted");
					}
				} finally {
					done.set(true);
				}
				return null;
			});
			for (int reader = 0; reader < 2; reader++) readers.submit(() -> {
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
		assertArrayEquals(torn, Files.readAllBytes(journal), "a read never truncates what may be another process's append");
		new GenerationStore(state, objects).publish(candidate("three", "content-three"), "Third", null);
		assertEquals(List.of(1L, 2L, 3L), Journal.openComplete(journal).entries().stream().map(JournalEntry::seq).toList());
		Path emptyState = tempDir.resolve("empty-state");
		assertTrue(new GenerationStore(emptyState, tempDir.resolve("empty-objects")).loadCurrent().isEmpty());
		assertFalse(Files.exists(emptyState));
		new GenerationStore(state, objects).publish(candidate("four", "content-four"), "Fourth", null);
		Files.delete(state.resolve("generation.lock"));
		GenerationStore quiet = new GenerationStore(state, objects);
		quiet.loadCurrent();
		quiet.history(5);
		quiet.hosting();
		assertFalse(Files.exists(state.resolve("generation.lock")), "a read of intact state never takes the write path");
		Files.delete(state.resolve("current-projection.json"));
		assertEquals(4, new GenerationStore(state, objects).loadCurrent().orElseThrow().seq());
		assertFalse(Files.exists(state.resolve("current-projection.json")), "a read rebuilds a missing projection in memory only");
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
		store.collectUnreachable();
		IOException failure = assertThrows(IOException.class, () -> store.publishRestore(1, "No bytes left"));
		assertTrue(failure.getMessage().contains("no longer stored"));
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
		assertEquals(0, republished.entry().summary().added() + republished.entry().summary().changed() + republished.entry().summary().removed());
		GenerationStore.Current current = new GenerationStore(state, objects).loadCurrent().orElseThrow();
		assertEquals(2, current.seq());
		assertEquals("renamed", current.manifest().toFields().groups.get("main").description);
		assertEquals(2, new GenerationStore(state, objects).publish(candidate("renamed", "content-one"), "Nothing", null).entry().seq(), "a true no-change leaves the head untouched");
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
		assertEquals("track-bytes", Files.readString(object, StandardCharsets.UTF_8), "a corrupted object is judged against its hash and replaced");
		Files.write(track, "new-track-bytes".getBytes(StandardCharsets.UTF_8));
		store.publish(candidate("three", "content-three"), "Third", null);
		assertEquals("new-track-bytes", Files.readString(DataRootResolver.objectFile(objects, sha1("new-track-bytes")), StandardCharsets.UTF_8));
		Files.createDirectories(objects.resolve("ff"));
		Path orphan = objects.resolve("ff").resolve(sha1("orphan").substring(2));
		Files.write(orphan, "orphan".getBytes(StandardCharsets.UTF_8));
		store.collectUnreachable();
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
		JournalEntry firstEntry = new JournalEntry(1, ContentTree.tokenOf(manifestOne), storePolicyObject(objects, manifestOne), TestPacks.CREATED, "First", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", sha1("previous"), "previous".length(), first, "content-one".length())));
		JournalEntry secondEntry = new JournalEntry(2, ContentTree.tokenOf(manifestTwo), storePolicyObject(objects, manifestTwo), TestPacks.CREATED, "Second", JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", first, "content-one".length(), second, "content-two".length())));
		Files.createDirectories(state);
		Files.writeString(state.resolve("journal.jsonl"), ConfigTools.COMPACT.toJson(firstEntry.toFields()) + "\n" + ConfigTools.COMPACT.toJson(secondEntry.toFields()) + "\n",
				StandardCharsets.UTF_8);
		Path journal = state.resolve("journal.jsonl");
		Files.writeString(journal, Files.readString(journal, StandardCharsets.UTF_8).replace(second, sha1("tampered")), StandardCharsets.UTF_8);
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
		GenerationStore.Publication fresh = healed.publish(candidate(missingState, "one", "content-one"), "After heal", null);
		assertEquals(1, fresh.entry().seq());
		assertEquals(root.entry().contentToken(), fresh.entry().contentToken());
		Path tamperedState = tempDir.resolve("tampered-state");
		Path tamperedObjects = tempDir.resolve("tampered-objects");
		GenerationStore tampered = new GenerationStore(tamperedState, tamperedObjects);
		GenerationStore.Publication tamperedRoot = tampered.publish(candidate(tamperedState, "one", "content-one"), "First", null);
		tampered.publish(candidate(tamperedState, "two", "content-two"), "Second", null);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "one";
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("8", false, sha1("tampered"), null));
		fields.groups = Map.of("main", group);
		Files.write(DataRootResolver.objectFile(tamperedObjects, tamperedRoot.entry().policySha1()), ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
		assertThrows(IOException.class, () -> new GenerationStore(tamperedState, tamperedObjects).publishRestore(1, "Restore the tampered generation"));
		Files.delete(tamperedState.resolve("current-projection.json"));
		assertTrue(new GenerationStore(tamperedState, tamperedObjects).loadCurrent().isEmpty());
		assertTrue(leftovers(tamperedState, "journal.jsonl.corrupt-"));
	}

	@Test
	void headDocumentCarriesIdentityPolicyAndLedger() throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("state"), tempDir.resolve("objects"));
		store.publish(candidate("one", "content-one"), "First", null);
		store.publish(candidate("two", "content-two"), "Second", null);
		GenerationJsons.HeadDocumentFields fields = ConfigTools.read(tempDir.resolve("state").resolve("current-projection.json"), GenerationJsons.HeadDocumentFields.class).orElseThrow();
		assertEquals(2, fields.journalHead);
		assertEquals(sha1("content-two"), fields.policy.groups.get("main").files.get("config/example.txt").sha1);
		assertEquals("abc1234", fields.policy.modpackId);
		assertNotNull(fields.ownershipLedger.digest);
	}

	@Test
	void journalTornTailsAreDroppedOrRepairedAndMalformedLinesAreCorruption() throws Exception {
		Path file = tempDir.resolve("journal.jsonl");
		Journal journal = Journal.open(file);
		journal.append(entry(1, "one"));
		journal.append(entry(2, "two"));
		String intact = Files.readString(file, StandardCharsets.UTF_8);
		Files.writeString(file, intact + "{\"seq\":3,\"cont", StandardCharsets.UTF_8);
		Journal reopened = Journal.open(file);
		assertEquals(2, reopened.length());
		assertEquals(2, reopened.head().seq());
		assertEquals(intact, Files.readString(file, StandardCharsets.UTF_8));
		reopened.append(entry(3, "three"));
		assertEquals(3, Journal.open(file).length());
		Path newline = tempDir.resolve("newline.jsonl");
		Journal tornNewline = Journal.open(newline);
		tornNewline.append(entry(1, "one"));
		Files.writeString(newline, Files.readString(newline, StandardCharsets.UTF_8).stripTrailing(), StandardCharsets.UTF_8);
		Journal repaired = Journal.open(newline);
		assertEquals(1, repaired.length());
		repaired.append(entry(2, "two"));
		assertEquals(2, Journal.open(newline).head().seq());
		Path malformed = tempDir.resolve("malformed.jsonl");
		Journal malformedJournal = Journal.open(malformed);
		malformedJournal.append(entry(1, "one"));
		malformedJournal.append(entry(2, "two"));
		String[] lines = Files.readString(malformed, StandardCharsets.UTF_8).split("\n");
		Files.writeString(malformed, lines[0] + "\nthis is not json\n" + lines[1] + "\n", StandardCharsets.UTF_8);
		IOException failure = assertThrows(IOException.class, () -> Journal.open(malformed));
		assertTrue(failure.getMessage().contains("Malformed journal line 2"));
		Files.writeString(malformed, lines[0].replace("\"seq\":1", "\"seq\":0").stripTrailing(), StandardCharsets.UTF_8);
		assertThrows(Journal.UnusableContentException.class, () -> Journal.open(malformed));
	}

	@Test
	void replaceHeadNotesRewritesOnlyTheLiveEntryAndCompleteOpenRefusesATornTail() throws Exception {
		Path file = tempDir.resolve("journal.jsonl");
		Journal journal = Journal.open(file);
		journal.append(entry(1, "one"));
		journal.append(entry(2, "two"));
		String firstLine = Files.readString(file, StandardCharsets.UTF_8).split("\n", 2)[0];
		JournalEntry updated = journal.replaceHeadNotes("Captioned");
		assertEquals(2, updated.seq());
		assertEquals("Captioned", updated.notes());
		assertEquals(journal.head().contentToken(), updated.contentToken());
		assertEquals(1, journal.entryAt(1).summary().added());
		assertEquals("Entry 1", journal.entryAt(1).notes());
		Journal reopened = Journal.open(file);
		assertEquals("Captioned", reopened.head().notes());
		assertEquals(2, reopened.length());
		assertEquals(firstLine, Files.readString(file, StandardCharsets.UTF_8).split("\n", 2)[0]);
		assertEquals("Captioned", journal.replaceHeadNotes("Captioned").notes());
		Files.writeString(file, Files.readString(file, StandardCharsets.UTF_8) + "{\"seq\":3,\"con", StandardCharsets.UTF_8);
		assertThrows(IOException.class, () -> Journal.openComplete(file));
	}

	@Test
	void removalsCarryTheirFreedSizeAndOldJournalLinesStillParse() {
		String sha1 = HashUtils.sha1("gone".getBytes(StandardCharsets.UTF_8));
		JournalEntry.Change parsed = JournalEntry.Change.fromFields(JournalEntry.Change.removed("mods/custom.jar", sha1, 54321).toFields());
		assertEquals(JournalEntry.Change.Kind.REMOVED, parsed.kind());
		assertEquals(sha1, parsed.fromSha1());
		assertEquals(54321, parsed.fromSize());
		assertEquals(0, parsed.toSize());
		assertEquals(0, JournalEntry.Change.fromFields(JournalEntry.Change.added("mods/new.jar", sha1, 7).toFields()).fromSize());
		assertThrows(IllegalArgumentException.class, () -> new JournalEntry.Change("mods/custom.jar", null, 5, sha1, 0));
		String line = "{\"path\":\"mods/custom.jar\",\"fromSha1\":\"" + sha1 + "\",\"toSha1\":\"\",\"toSize\":0}";
		JournalEntry.Change legacy = JournalEntry.Change.fromFields(ConfigTools.COMPACT.fromJson(line, GenerationJsons.JournalChangeFields.class));
		assertEquals(JournalEntry.Change.Kind.REMOVED, legacy.kind());
		assertEquals(0, legacy.fromSize());
		assertThrows(IllegalArgumentException.class, () -> new JournalEntry.Change("mods/custom.jar", sha1, -1, null, 0));
	}

	@Test
	void diffReportsAllFileClassesMetadataAndCanonicalOrder() {
		GroupManifest parent = manifestWithFiles("parent", Map.of("z-removed", file("1", HASH_A, null), "b-modified", file("1", HASH_A, null), "a-metadata", file("1", HASH_A, "old")),
				"old description", "", HASH_A);
		GroupManifest child = manifestWithFiles("child", Map.of("a-added", file("1", HASH_B, null), "b-modified", file("1", HASH_B, null), "a-metadata", file("1", HASH_A, "new")),
				"new description", "", HASH_B);
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(List.of("a-added", "a-metadata", "b-modified", "z-removed"), diff.files().stream().map(GenerationDiff.FileChange::logicalPath).toList());
		assertEquals(List.of(GenerationDiff.FileClassification.ADDED, GenerationDiff.FileClassification.METADATA_ONLY, GenerationDiff.FileClassification.MODIFIED,
				GenerationDiff.FileClassification.REMOVED), diff.files().stream().map(GenerationDiff.FileChange::classification).toList());
		assertEquals(List.of("main"), diff.groupMetadata().modified());
		assertEquals(new GenerationDiff.Summary(1, 1, 1, 1, 2), diff.summary());
		assertEquals(List.of("modpackName"), diff.packMetadata().modified());
		assertEquals(List.of("Changed pack metadata 'modpackName'", "Changed group 'main'", "Added file 'main/a-added'", "Changed metadata for file 'main/a-metadata'", "Changed file 'main/b-modified'",
				"Removed file 'main/z-removed'"), diff.humanReadableChanges());
		assertEquals(4, diff.changeSet().changes().size());
		assertEquals(List.of("catalogue"), diff.changeSet().changes().get(0).occurrences().stream().map(occurrence -> occurrence.location()).toList());
		assertEquals(List.of("main"), diff.changeSet().changes().get(0).occurrences().stream().flatMap(occurrence -> occurrence.featureIds().stream()).toList());
		assertEquals(2, diff.changeSet().effects().size());
	}

	@Test
	void diffReportsCategoryMetadataMovesAndEmptyManifests() {
		GroupManifest parent = categorizedManifest("cat-a", "Old Category");
		GroupManifest child = categorizedManifest("cat-b", "New Category");
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(List.of("cat-a"), diff.categoryMetadata().removed());
		assertEquals(List.of("cat-b"), diff.categoryMetadata().added());
		assertEquals(List.of("main"), diff.groupMetadata().modified());
		assertNotEquals(new GenerationDiff.Summary(0, 0, 0, 0, 0), diff.summary());
		GroupManifest same = manifestWithFiles("same", Map.of("moved.txt", file("1", HASH_A, null)), "", "", "");
		GroupManifest moved = manifestWithGroups("same", Map.of("main", Map.of(), "optional", Map.of("moved.txt", file("1", HASH_A, null))));
		GenerationDiff move = GenerationDiff.between(same, moved);
		assertEquals(2, move.files().size());
		assertTrue(move.files().stream().allMatch(change -> change.classification() == GenerationDiff.FileClassification.ADDED || change.classification() == GenerationDiff.FileClassification.REMOVED));
		assertEquals(new GenerationDiff.Summary(0, 0, 0, 0, 0), GenerationDiff.between(same, same).summary());
	}

	@Test
	void diffSummaryCountsOneEffectivePathWhenGroupsRepeatIt() {
		GroupManifest parent = manifestWithGroups("same", Map.of("main", Map.of("shared.txt", file("1", HASH_A, null)), "optional", Map.of("shared.txt", file("1", HASH_A, null))));
		GroupManifest child = manifestWithGroups("same", Map.of("main", Map.of("shared.txt", file("1", HASH_B, null)), "optional", Map.of("shared.txt", file("1", HASH_B, null))));
		GenerationDiff diff = GenerationDiff.between(parent, child);
		assertEquals(2, diff.files().size());
		assertEquals(new GenerationDiff.Summary(0, 1, 0, 0, 0), diff.summary());
	}

	@Test
	void computingConstructorOwnsItsSnapshotAndKeepsCanonicalOrder() {
		TreeMap<String, OwnershipLedger.Entry> source = ledgerSource();
		TreeMap<String, OwnershipLedger.Entry> reversed = new TreeMap<>(Comparator.reverseOrder());
		reversed.putAll(source);
		OwnershipLedger ledger = new OwnershipLedger("abc1234", reversed);
		assertEquals(OwnershipLedger.digest("abc1234", source), ledger.digest());
		assertEquals(List.of("mods/a.jar", "mods/z.jar"), new ArrayList<>(ledger.entries().keySet()));
		reversed.clear();
		assertEquals(2, ledger.entries().size());
		assertThrows(UnsupportedOperationException.class, () -> ledger.entries().clear());
		assertThrows(UnsupportedOperationException.class, () -> ledger.entries().firstEntry().setValue(ledgerEntry("mods/a.jar", "c")));
	}

	@Test
	void suppliedDigestMustMatchAndWireDeserializationNeverComputesOne() {
		TreeMap<String, OwnershipLedger.Entry> source = ledgerSource();
		String digest = OwnershipLedger.digest("abc1234", source);
		OwnershipLedger ledger = new OwnershipLedger("abc1234", source, digest);
		source.clear();
		assertEquals(2, ledger.entries().size());
		assertEquals(digest, ledger.digest());
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", ledgerSource(), null));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", ledgerSource(), "0".repeat(40)));
		GenerationJsons.OwnershipLedgerFields fields = ledger.toFields();
		assertEquals(ledger, OwnershipLedger.fromFields(fields));
		fields.digest = null;
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
		fields.digest = "0".repeat(40);
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
	}

	@Test
	void ledgerValidationKeepsKeysModpackIdsAndPublishedDigest() {
		TreeMap<String, OwnershipLedger.Entry> wrongKey = ledgerSource();
		wrongKey.put("mods/wrong.jar", ledgerEntry("mods/a.jar", "a"));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", wrongKey));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("bad!", ledgerSource()));
		assertEquals(OwnershipLedger.empty("abc1234"), new OwnershipLedger("abc1234", (Map<String, OwnershipLedger.Entry>) null));
		assertThrows(IllegalArgumentException.class, () -> new OwnershipLedger("abc1234", null, null));
		OwnershipLedger ledger = new OwnershipLedger("abc1234", ledgerSource());
		GenerationJsons.OwnershipLedgerFields fields = ledger.toFields();
		fields.entries.get(0).historicalHashes.get(0).size++;
		assertThrows(IllegalArgumentException.class, () -> OwnershipLedger.fromFields(fields));
		TreeMap<String, OwnershipLedger.Entry> many = new TreeMap<>();
		for (int i = 0; i < 300; i++) {
			String path = "mods/file-" + i + ".jar";
			many.put(path, ledgerEntry(path, "a"));
		}
		OwnershipLedger large = new OwnershipLedger("abc1234", many);
		assertEquals("419f98b7903e297bd4c695acdc8453a7cc550ea9", large.digest());
		assertEquals(large, OwnershipLedger.fromFields(large.toFields()));
	}

	@Test
	void inlineNotesWinAndFileNotesRequireStrictUtf8() throws Exception {
		Path file = tempDir.resolve("host-patch-notes.md");
		Files.writeString(file, "file notes", StandardCharsets.UTF_8);
		GenerationPatchNotes.Resolution notes = GenerationPatchNotes.resolve("inline\r\nnotes", file);
		assertEquals(GenerationPatchNotes.Source.INLINE, notes.source());
		assertEquals("inline\nnotes", notes.text());
		assertTrue(Files.exists(file));
		Files.write(file, new byte[]{(byte) 0xc3, (byte) 0x28});
		assertThrows(IOException.class, () -> GenerationPatchNotes.resolve(null, file));
		assertThrows(IllegalArgumentException.class, () -> new JournalEntry(1, "a".repeat(40), "b".repeat(40), Instant.now(), String.valueOf((char) 0xD800), JournalEntry.NO_RESTORE,
				List.of(JournalEntry.Change.added("config/example.txt", "c".repeat(40), 1))));
	}

	@Test
	void consumedNotesAreClearedOnlyWhenUnchangedAndAChangedFileIsPreserved() throws Exception {
		Path unchanged = tempDir.resolve("unchanged.md");
		Files.writeString(unchanged, "notes\r\n", StandardCharsets.UTF_8);
		GenerationPatchNotes.Resolution first = GenerationPatchNotes.resolve(null, unchanged);
		assertEquals("notes\n", first.text());
		assertEquals("", first.consumeIfUnchanged());
		assertEquals("", Files.readString(unchanged, StandardCharsets.UTF_8));
		Path changed = tempDir.resolve("changed.md");
		Files.writeString(changed, "before", StandardCharsets.UTF_8);
		GenerationPatchNotes.Resolution second = GenerationPatchNotes.resolve(null, changed);
		Files.writeString(changed, "after", StandardCharsets.UTF_8);
		assertEquals("Patch notes file changed during publication and was preserved", second.consumeIfUnchanged());
		assertEquals("after", Files.readString(changed, StandardCharsets.UTF_8));
		Path absent = tempDir.resolve("absent.md");
		Files.writeString(absent, "notes", StandardCharsets.UTF_8);
		GenerationPatchNotes.Resolution absentResolution = GenerationPatchNotes.resolve(null, absent);
		Files.delete(absent);
		assertEquals("", absentResolution.consumeIfUnchanged());
		assertEquals("", Files.readString(absent, StandardCharsets.UTF_8));
		Path empty = tempDir.resolve("empty.md");
		GenerationPatchNotes.ensurePresent(empty);
		assertEquals(GenerationPatchNotes.Source.EMPTY, GenerationPatchNotes.resolve(null, empty).source());
		Files.writeString(empty, "keep", StandardCharsets.UTF_8);
		GenerationPatchNotes.ensurePresent(empty);
		assertEquals("keep", Files.readString(empty, StandardCharsets.UTF_8));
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
		b.collectUnreachable();
		a.collectUnreachable();
		try (var receipts = Files.list(shared.resolve("object-owners"))) {
			assertEquals(2, receipts.filter(path -> path.getFileName().toString().endsWith(".server.json")).count());
		}
		for (Path served : new GenerationStore(instanceB, objects, location(shared, "instB"), null).hosting().asMap().values())
			assertTrue(Files.isRegularFile(served), "B's served file survives A's collect: " + served);
		Path hostState = tempDir.resolve("hostInst/automodpack/server");
		GenerationStore host = new GenerationStore(hostState, objects, location(shared, "hostInst"), null);
		GenerationStore.Publication publication = host.publish(sharedCandidate(hostState, "ccccccc", "hosted-bytes"), "root", null);
		ClientStorage other = TestDataRoot.open(tempDir.resolve("otherInst"), shared);
		ClientObjectStore.pruneUnreachableObjects(other);
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("hosted-bytes"))));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, publication.entry().policySha1())));
		host.publish(sharedCandidate(hostState, "ccccccc", "second-bytes"), "second", null);
		new GenerationStore(hostState, objects, location(shared, "hostInst"), null).publishRestore(1, "back");
		ClientObjectStore.pruneUnreachableObjects(TestDataRoot.open(tempDir.resolve("otherInst2"), shared));
		assertTrue(Files.exists(DataRootResolver.objectFile(objects, sha1("hosted-bytes"))), "a restored generation is pinned before it becomes the head");
	}

	@Test
	void upgradedStorePinsItselfAtBootAndRetiresItsOldReceiptOnlyOnItsOwnRoot() throws Exception {
		Path instance = tempDir.resolve("server");
		Path ownRoot = instance.resolve("automodpack/server/data");
		Path objects = ownRoot.resolve("objects");
		Path state = instance.resolve("automodpack/server");
		new GenerationStore(state, objects).publish(sharedCandidate(state, "ddddddd", "legacy-bytes"), "root", null);
		new GenerationStore(state, objects).collectUnreachable();
		assertEquals(List.of(legacyReceipt(objects)), receipts(ownRoot));
		DataRootResolver.Location own = new DataRootResolver.Location(ownRoot, HashUtils.sha1("server"), instance);
		new GenerationStore(state, objects, own, null).loadPinned();
		assertEquals(List.of(own.ownerId() + ".server.json"), receipts(ownRoot));
		Path shared = tempDir.resolve("shared-data");
		Path sharedObjects = shared.resolve("objects");
		Path clientState = tempDir.resolve("client/automodpack/server");
		new GenerationStore(clientState, sharedObjects).publish(sharedCandidate(clientState, "eeeeeee", "client-bytes"), "root", null);
		new GenerationStore(clientState, sharedObjects).collectUnreachable();
		new GenerationStore(clientState, sharedObjects, location(shared, "client"), null).loadPinned();
		assertTrue(receipts(shared).contains(legacyReceipt(sharedObjects)), "a shared root keeps the receipt another instance may still rely on");
	}

	@Test
	void previewGuardPatchNotesAndRevertKeepCommitBoundaries() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "one", StandardCharsets.UTF_8);
			Path notes = groups.resolve("patch-notes.md");
			ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
			try {
				assertEquals("A state guard is unavailable before the root generation is published",
						assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, executor.publishIfContent("0".repeat(40), null)).detail());
				ModpackExecutor.PreviewReady ready = assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
				assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));
				assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_STAGING_DIR.getFileName().toString())));
				assertTrue(executor.currentDocument().isEmpty());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				ModpackExecutor.Published publishedRoot = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				assertTrue(publishedRoot.state().parent().isEmpty());
				String rootToken = publishedRoot.current().contentToken();
				assertEquals(rootToken, ready.state().contentToken());
				var rootDocument = executor.currentDocument().orElseThrow();
				assertEquals(rootDocument, assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish()).current());
				assertTrue(Files.exists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				assertTrue(Files.exists(generationRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName().toString())));
				Files.writeString(notes, "pending", StandardCharsets.UTF_8);
				assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish());
				Files.writeString(source, "two", StandardCharsets.UTF_8);
				ModpackExecutor.PublishResult.Rejected mismatch = assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, executor.publishIfContent(rootToken, null));
				assertEquals("Fresh candidate content does not match the requested guard", mismatch.detail());
				assertNull(mismatch.cause());
				String nextToken = assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview()).state().contentToken();
				ModpackExecutor.Published changed = assertInstanceOf(ModpackExecutor.Published.class, executor.publishIfContent(nextToken, null));
				assertEquals(nextToken, changed.state().contentToken());
				assertEquals(rootToken, changed.state().parent().orElseThrow().contentToken());
				assertEquals(nextToken, executor.currentDocument().orElseThrow().contentToken());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				ModpackExecutor.Reverted reverted = assertInstanceOf(ModpackExecutor.Reverted.class, executor.revert(1, "back to first"));
				assertEquals(rootToken, reverted.current().contentToken());
				assertEquals(1, reverted.targetSeq());
				assertEquals(3, executor.technicalHistory(10).size());
				assertEquals(rootToken, executor.currentDocument().orElseThrow().contentToken());
				assertEquals(3, executor.storageReport().journalEntries());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void replaceNotesAmendsTheHeadAndEmptyNotesRefuse() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
			Path notes = groups.resolve("patch-notes.md");
			ModpackExecutor executor = new ModpackExecutor(tempDir.resolve("server"), groups, tempDir.resolve("host-generations"));
			try {
				assertEquals("No modpack has been published yet. Run /automodpack generate, or leave generate-modpack-on-start enabled to publish one at startup.",
						assertInstanceOf(ModpackExecutor.ReplaceNotesResult.Rejected.class, executor.replaceNotes("too early")).detail());
				ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				assertEquals("", executor.technicalHistory(10).get(0).notes());
				Files.writeString(notes, "   \n", StandardCharsets.UTF_8);
				assertEquals("Patch notes are empty", assertInstanceOf(ModpackExecutor.ReplaceNotesResult.Rejected.class, executor.replaceNotes(null)).detail());
				assertEquals("", executor.technicalHistory(10).get(0).notes());
				Files.writeString(notes, "pending for next gen", StandardCharsets.UTF_8);
				assertInstanceOf(ModpackExecutor.NoChanges.class, executor.publish());
				ModpackExecutor.NotesReplaced replaced = assertInstanceOf(ModpackExecutor.NotesReplaced.class, executor.replaceNotes(null));
				assertEquals(published.current().contentToken(), replaced.current().contentToken());
				assertEquals("pending for next gen", replaced.entry().notes());
				assertEquals("", Files.readString(notes, StandardCharsets.UTF_8));
				ModpackExecutor.NotesReplaced again = assertInstanceOf(ModpackExecutor.NotesReplaced.class, executor.replaceNotes("inline caption"));
				assertEquals("inline caption", again.entry().notes());
				assertEquals(1, executor.technicalHistory(10).size());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void previewAndPublishAdmissionDoesNotQueue() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);
			CountDownLatch entered = new CountDownLatch(1);
			CountDownLatch release = new CountDownLatch(1);
			ModpackCandidateScanner scanner = new ModpackCandidateScanner();
			ModpackExecutor.CandidateScan scan = request -> {
				entered.countDown();
				try {
					release.await();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new CandidateBuildException("Interrupted", e);
				}
				return scanner.scan(request);
			};
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
					new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects")), scan, creation));
			ExecutorService operations = Executors.newSingleThreadExecutor();
			try {
				Future<ModpackExecutor.PublishResult> first = operations.submit(() -> executor.publish());
				assertTrue(entered.await(5, TimeUnit.SECONDS));
				assertEquals(OperationLocks.BUSY, assertInstanceOf(ModpackExecutor.PreviewResult.Rejected.class, executor.preview()).detail());
				release.countDown();
				assertInstanceOf(ModpackExecutor.Published.class, first.get());
			} finally {
				release.countDown();
				operations.shutdownNow();
				executor.stop();
			}
		}
	}

	@Test
	void repeatedPreviewsReuseInjectedDataLayoutWithoutResolvingServerRoot() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path groups = tempDir.resolve("host-modpack");
			Path dataRoot = tempDir.resolve("selected-data");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "content", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(tempDir.resolve("server"), groups, tempDir.resolve("host-generations"),
					new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("host-generations"), dataRoot.resolve("objects")), new ModpackCandidateScanner()::scan, creation));
			try {
				assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
				assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
				assertTrue(Files.isRegularFile(dataRoot.resolve("file-cache.bin")));
				assertFalse(Files.exists(dataRoot.resolve("file-cache")));
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void restartWithoutChangesKeepsModpackHostingPreparedAndSwapFailuresAreReportedAfterCommit() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "content", StandardCharsets.UTF_8);
			ModpackExecutor first = new ModpackExecutor(server, groups, generationRoot);
			try {
				Hosting.installServer(new NettyServer());
				assertInstanceOf(ModpackExecutor.Published.class, first.publish());
				assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
				Hosting.installServer(new NettyServer());
				ModpackExecutor restarted = new ModpackExecutor(server, groups, generationRoot);
				try {
					assertInstanceOf(ModpackExecutor.NoChanges.class, restarted.publish());
					assertTrue(Hosting.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
				} finally {
					restarted.stop();
				}
			} finally {
				first.stop();
			}
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			Path failureRoot = tempDir.resolve("failure-generations");
			ModpackExecutor failing = new ModpackExecutor(server, groups, failureRoot,
					new ModpackExecutor.Deps(new GenerationStore(failureRoot, tempDir.resolve("fail-objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {
						throw new IllegalStateException("swap boom");
					}, () -> ServerConfigStore.current(), PlatformSourceLookup.none()));
			try {
				ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, failing.publish());
				assertEquals("swap boom", published.hostingFailure().orElseThrow().getMessage());
				assertEquals(published.current().contentToken(), failing.currentDocument().orElseThrow().contentToken());
				Files.writeString(source, "changed", StandardCharsets.UTF_8);
				assertEquals("swap boom", assertInstanceOf(ModpackExecutor.Published.class, failing.publish()).hostingFailure().orElseThrow().getMessage());
				assertEquals("swap boom", assertInstanceOf(ModpackExecutor.NoChanges.class, failing.publish()).hostingFailure().orElseThrow().getMessage());
				assertEquals("swap boom", assertInstanceOf(ModpackExecutor.Reverted.class, failing.revert(1, null)).hostingFailure().orElseThrow().getMessage());
			} finally {
				failing.stop();
			}
		}
	}

	@Test
	void cleanHostingSwapAndGuardFailuresKeepTheirPlainShapes() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "content", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			List<GenerationHosting> bound = new ArrayList<>();
			ModpackExecutor clean = new ModpackExecutor(server, groups, generationRoot,
					new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects-clean")), new ModpackCandidateScanner()::scan, creation, bound::add, () -> ServerConfigStore.current(),
							PlatformSourceLookup.none()));
			ModpackExecutor guarded = new ModpackExecutor(tempDir.resolve("server-guarded"), tempDir.resolve("guarded-groups"), tempDir.resolve("guarded-generations"),
					new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("guarded-generations"), tempDir.resolve("guarded-objects")), request -> {
						throw new CandidateBuildException("Candidate scan failed");
					}, creation));
			try {
				ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, clean.publish());
				assertTrue(published.hostingFailure().isEmpty());
				assertEquals(1, bound.size());
				assertEquals("Guard token must be a canonical 40-character lowercase SHA-1",
						assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, clean.publishIfContent("nope", null)).detail());
				assertEquals("Candidate scan failed", assertInstanceOf(ModpackExecutor.PublishResult.Rejected.class, guarded.publish()).detail());
			} finally {
				clean.stop();
				guarded.stop();
			}
		}
	}

	@Test
	void exportHttpWritesTheUrlContractTreeAndReExportsStaleDocuments() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "exported-object", StandardCharsets.UTF_8);
			ServerConfigStore.current().exportHttpDirectory = tempDir.resolve("auto-export").toString();
			ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
			try {
				assertEquals("", new ServerConfigJsons.ServerConfigFieldsV3().exportHttpDirectory);
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				Path autoExport = tempDir.resolve("auto-export");
				assertTrue(Files.exists(autoExport.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(autoExport.resolve(GenerationHosting.JOURNAL_KEY)));
				Path exportRoot = tempDir.resolve("manual-export");
				HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				GenerationStore store = new GenerationStore(generationRoot, DataRootResolver.resolve(server).layout().objectsDirectory());
				var hosting = store.hosting().asMap();
				assertEquals(hosting.size(), exported.exportedCount());
				assertEquals(0, exported.omittedCount());
				assertEquals(hosting.size() - 2, exported.unresolvableCount());
				for (Map.Entry<String, Path> entry : hosting.entrySet()) {
					Path exportedPath = entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY) || entry.getKey().equals(GenerationHosting.JOURNAL_KEY)
							? exportRoot.resolve(entry.getKey())
							: exportRoot.resolve("objects").resolve(entry.getKey().toLowerCase(Locale.ROOT));
					assertArrayEquals(Files.readAllBytes(entry.getValue()), Files.readAllBytes(exportedPath), entry.getKey());
				}
				assertEquals(exported, executor.exportHttp(exportRoot, false));
				assertEquals(exported, executor.exportHttp(Path.of("relative-export"), false));
				assertTrue(Files.exists(server.resolve("relative-export").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				long newestObject = 0;
				try (var stream = Files.list(exportRoot.resolve("objects"))) {
					for (Path object : stream.toList()) newestObject = Math.max(newestObject, Files.getLastModifiedTime(object).toMillis());
				}
				long journal = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)).toMillis();
				long head = Files.getLastModifiedTime(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)).toMillis();
				assertTrue(newestObject <= journal, "every object must land before the journal");
				assertTrue(journal <= head, "the journal must land before the head");
				Path exportedHead = exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY);
				byte[] headBytes = Files.readAllBytes(exportedHead);
				Files.writeString(exportedHead, "x".repeat(headBytes.length), StandardCharsets.UTF_8);
				assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				assertArrayEquals(headBytes, Files.readAllBytes(exportedHead), "documents never ride the size-skip");
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void exportHttpPrunesPlatformServedObjectsAndRefusesPrivatePacks() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/platform-served.txt"), "platform-served", StandardCharsets.UTF_8);
			Files.writeString(groups.resolve("main/config/host-only.txt"), "host-only", StandardCharsets.UTF_8);
			Map<String, Long> platformServed = new HashMap<>();
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
					new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture,
							queries -> {
								Map<String, Long> hits = new HashMap<>();
								for (PlatformSourceLookup.Query query : queries) if (platformServed.containsKey(query.sha1())) hits.put(query.sha1(), platformServed.get(query.sha1()));
								return hits;
							}));
			try {
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				Map<String, Path> objects = new HashMap<>();
				for (Map.Entry<String, Path> entry : new GenerationStore(generationRoot, tempDir.resolve("objects")).hosting().asMap().entrySet())
					if (!entry.getKey().equals(GenerationHosting.HEAD_DOCUMENT_KEY) && !entry.getKey().equals(GenerationHosting.JOURNAL_KEY))
						objects.put(HashUtils.normalizeSha1(entry.getKey()), entry.getValue());
				assertEquals(3, objects.size());
				String platformSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
				String hostOnlySha = HashUtils.sha1("host-only".getBytes(StandardCharsets.UTF_8));
				platformServed.put(platformSha, Files.size(objects.get(platformSha)));
				Path mirror = tempDir.resolve("mirror");
				HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(mirror, false));
				assertEquals(4, exported.exportedCount());
				assertEquals(1, exported.omittedCount());
				assertEquals(2, exported.unresolvableCount());
				assertTrue(Files.notExists(mirror.resolve("objects").resolve(platformSha)));
				assertArrayEquals(Files.readAllBytes(objects.get(hostOnlySha)), Files.readAllBytes(mirror.resolve("objects").resolve(hostOnlySha)));
				assertEquals("Exported 4 files to " + mirror + " (1 objects omitted: served by Modrinth/CurseForge; 2 unresolvable \u2192 included)", exported.receipt(mirror.toString()));
				assertEquals(exported, executor.exportHttp(mirror, false));
				platformServed.put(platformSha, Files.size(objects.get(platformSha)) + 1);
				HttpExporter.Result.Exported mismatched = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-mismatch"), false));
				assertEquals(5, mismatched.exportedCount());
				assertEquals(0, mismatched.omittedCount());
				assertEquals(3, mismatched.unresolvableCount());
				platformServed.clear();
				HttpExporter.Result.Exported unresolvable = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-unresolvable"), false));
				assertEquals(5, unresolvable.exportedCount());
				platformServed.put(platformSha, Files.size(objects.get(platformSha)));
				HttpExporter.Result.Exported flagAll = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-flag-all"), true));
				assertEquals(5, flagAll.exportedCount());
				assertEquals(0, flagAll.omittedCount());
				assertEquals(0, flagAll.unresolvableCount());
				fixture.exportHttpIncludeAll = true;
				assertEquals(flagAll, assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(tempDir.resolve("mirror-config-all"), false)));
			} finally {
				executor.stop();
				creation.shutdownNow();
			}
			ServerConfigJsons.ServerConfigFieldsV3 privateConfig = config();
			privateConfig.validateSecrets = true;
			privateConfig.exportHttpDirectory = tempDir.resolve("auto-export-private").toString();
			ServerConfigStore.install(privateConfig);
			ThreadPoolExecutor privateCreation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			ModpackExecutor privateExecutor = new ModpackExecutor(server, groups, tempDir.resolve("private-generations"),
					new ModpackExecutor.Deps(new GenerationStore(tempDir.resolve("private-generations"), tempDir.resolve("private-objects")), new ModpackCandidateScanner()::scan, privateCreation,
							hosting -> {}, () -> privateConfig, PlatformSourceLookup.none()));
			try {
				assertInstanceOf(ModpackExecutor.Published.class, privateExecutor.publish());
				assertTrue(Files.notExists(tempDir.resolve("auto-export-private").resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				HttpExporter.Result.Refused refused = assertInstanceOf(HttpExporter.Result.Refused.class, privateExecutor.exportHttp(tempDir.resolve("private-mirror"), false));
				assertEquals("The pack validates download secrets, which a public mirror cannot enforce", refused.refusal().detail());
				assertTrue(Files.notExists(tempDir.resolve("private-mirror")));
			} finally {
				privateExecutor.stop();
				privateCreation.shutdownNow();
			}
		}
	}

	@Test
	void exportHttpCreatesTheTargetWhenEveryObjectIsPlatformServed() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 fixture = config();
		try (Runtime runtime = new Runtime(fixture)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(groups.resolve("main/config"));
			Files.writeString(groups.resolve("main/config/example.txt"), "platform-served", StandardCharsets.UTF_8);
			ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(1);
			String objectSha = HashUtils.sha1("platform-served".getBytes(StandardCharsets.UTF_8));
			ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot,
					new ModpackExecutor.Deps(new GenerationStore(generationRoot, tempDir.resolve("objects")), new ModpackCandidateScanner()::scan, creation, hosting -> {}, () -> fixture,
							queries -> queries.stream().collect(Collectors.toMap(PlatformSourceLookup.Query::sha1, PlatformSourceLookup.Query::size))));
			try {
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				Path exportRoot = tempDir.resolve("new-export-target");
				HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, executor.exportHttp(exportRoot, false));
				assertEquals(2, exported.omittedCount());
				assertTrue(Files.isDirectory(exportRoot));
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.HEAD_DOCUMENT_KEY)));
				assertTrue(Files.exists(exportRoot.resolve(GenerationHosting.JOURNAL_KEY)));
				assertFalse(Files.exists(exportRoot.resolve("objects").resolve(objectSha)));
			} finally {
				executor.stop();
				creation.shutdownNow();
			}
		}
	}

	@Test
	void aServerWithNothingToPublishBootsIntoAnAbsence() throws Exception {
		try (Runtime runtime = new Runtime(config())) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path generationRoot = tempDir.resolve("host-generations");
			Files.createDirectories(server);
			ModpackExecutor executor = new ModpackExecutor(server, groups, generationRoot);
			try {
				ModpackExecutor.PublishResult.NothingToPublish empty = assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish());
				assertEquals(PackAbsence.Kind.NOTHING_FOUND, empty.absence().kind());
				assertEquals(empty.absence(), executor.packAbsence());
				assertTrue(executor.currentDocument().isEmpty());
				assertTrue(Files.notExists(generationRoot.resolve(StoragePaths.SERVER_JOURNAL_FILE.getFileName().toString())));
				ModpackExecutor.LoadResult.NothingPublished never = assertInstanceOf(ModpackExecutor.LoadResult.NothingPublished.class, executor.loadLast());
				assertEquals(PackAbsence.Kind.NEVER_PUBLISHED, never.absence().kind());
				ModpackExecutor.PreviewReady previewed = assertInstanceOf(ModpackExecutor.PreviewReady.class, executor.preview());
				assertEquals(0, previewed.state().summary().files());
				assertEquals(PackAbsence.Kind.NOTHING_FOUND, previewed.absence().orElseThrow().kind());
				ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
				Files.createDirectories(groups.resolve("main/config"));
				Files.writeString(groups.resolve("main/config/example.txt"), "one", StandardCharsets.UTF_8);
				ModpackExecutor.PublishResult.NothingToPublish unselected = assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish());
				assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.absence().kind());
				assertTrue(executor.currentDocument().isEmpty());
				ServerConfigStore.install(config(GroupSelectionMode.RECOMMENDED));
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				assertNull(executor.packAbsence());
				assertTrue(executor.currentDocument().isPresent());
				Files.writeString(groups.resolve("main/config/example.txt"), "two", StandardCharsets.UTF_8);
				assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
				ServerConfigStore.install(config(GroupSelectionMode.OPTIONAL));
				assertEquals(PackAbsence.Kind.NOTHING_SELECTED, assertInstanceOf(ModpackExecutor.PublishResult.NothingToPublish.class, executor.publish()).absence().kind());
				assertNotNull(executor.packAbsence());
				assertInstanceOf(ModpackExecutor.Reverted.class, executor.revert(1, null));
				assertNull(executor.packAbsence());
				assertTrue(executor.currentDocument().isPresent());
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void theAbsenceVerdictIsAPropertyOfTheManifest() {
		assertEquals(PackAbsence.Kind.NOTHING_FOUND, ModpackExecutor.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.REQUIRED), Map.of())).kind());
		PackAbsence unselected = ModpackExecutor.absenceOf(manifestOf(
				Map.of("main", GroupSelectionMode.REQUIRED, "extra", GroupSelectionMode.OPTIONAL, "unused-auto", GroupSelectionMode.AUTOMATIC),
				Map.of("main", Map.of(), "extra", Map.of("config/extra.txt", "extra"), "unused-auto", Map.of("config/auto.txt", "auto"))));
		assertEquals(PackAbsence.Kind.NOTHING_SELECTED, unselected.kind());
		assertNull(ModpackExecutor.absenceOf(manifestOf(Map.of("main", GroupSelectionMode.RECOMMENDED), Map.of("main", Map.of("config/a.txt", "a")))));
		ModpackJsons.CompleteModpackContentFields exclusiveFields = new ModpackJsons.CompleteModpackContentFields();
		exclusiveFields.modpackId = "abc1234";
		var shaders = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		shaders.pick = CategoryPickMode.EXACTLY_ONE;
		exclusiveFields.categories = Map.of("shaders", shaders);
		var shaderA = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		shaderA.category = "shaders";
		shaderA.selection = GroupSelectionMode.OPTIONAL;
		shaderA.files = Map.of("shaderpacks/a.zip", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("1", false, sha1("s"), null));
		exclusiveFields.groups = Map.of("shader-a", shaderA);
		assertNull(ModpackExecutor.absenceOf(GroupManifestValidator.validate(exclusiveFields)));
	}

	@Test
	void importFoldersAddsNonEmptyValidFoldersAndInspectorFlagsMissingAndEmptyGroups() throws Exception {
		Path serverToml = tempDir.resolve("server.toml");
		ServerConfigJsons.ServerConfigFieldsV3 initial = TomlConfigs.readOrCreate(serverToml, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new);
		Path groupRoot = tempDir.resolve("host-modpack");
		Files.createDirectories(groupRoot.resolve("main"));
		Files.createDirectories(groupRoot.resolve("shaders"));
		Files.writeString(groupRoot.resolve("shaders/pack.txt"), "s", StandardCharsets.UTF_8);
		Files.createDirectories(groupRoot.resolve("empty-dir"));
		Files.createDirectories(groupRoot.resolve("Invalid.Name"));
		Files.writeString(groupRoot.resolve("Invalid.Name/x.txt"), "x", StandardCharsets.UTF_8);
		GroupInspector.ImportResult result = GroupInspector.importFolders(serverToml, groupRoot, initial.modpack, null);
		assertEquals(List.of("shaders"), result.imported());
		assertEquals(List.of("empty-dir (empty folder)"), result.skipped());
		assertTrue(result.warnings().stream().anyMatch(warning -> warning.contains("Invalid.Name")), result.warnings().toString());
		assertTrue(TomlConfigs.read(serverToml, ServerConfigJsons.ServerConfigFieldsV3.class).orElseThrow().modpack.groups.containsKey("shaders"));
		ServerConfigJsons.ServerConfigFieldsV3 cfg = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = GroupSelectionMode.REQUIRED;
		ServerConfigJsons.GroupDeclaration shaders = new ServerConfigJsons.GroupDeclaration();
		shaders.selection = GroupSelectionMode.OPTIONAL;
		ServerConfigJsons.GroupDeclaration empty = new ServerConfigJsons.GroupDeclaration();
		empty.selection = GroupSelectionMode.OPTIONAL;
		cfg.modpack.groups = new LinkedHashMap<>();
		cfg.modpack.groups.put("main", main);
		cfg.modpack.groups.put("shaders", shaders);
		cfg.modpack.groups.put("empty", empty);
		Path inspectRoot = tempDir.resolve("host-modpack-inspect");
		Files.createDirectories(inspectRoot.resolve("main"));
		Files.createDirectories(inspectRoot.resolve("empty"));
		GroupManifest published = manifestOf(Map.of("main", GroupSelectionMode.REQUIRED, "shaders", GroupSelectionMode.OPTIONAL, "empty", GroupSelectionMode.OPTIONAL),
				Map.of("main", Map.of("config/a.txt", "a")));
		List<String> overview = GroupInspector.overview(cfg.modpack, published, inspectRoot);
		assertTrue(overview.stream().anyMatch(line -> line.contains("shaders") && line.contains("[missing folder]")), overview.toString());
		assertTrue(overview.stream().anyMatch(line -> line.contains("empty") && line.contains("[empty]")), overview.toString());
		assertTrue(overview.stream().anyMatch(line -> line.contains("server.toml")), overview.toString());
		assertTrue(GroupInspector.detail(cfg.modpack, "shaders", published, inspectRoot).orElseThrow().stream()
				.anyMatch(line -> line.contains("host-modpack/shaders/ does not exist") && line.contains("[groups.shaders]")));
		assertTrue(GroupInspector.detail(cfg.modpack, "empty", published, inspectRoot).orElseThrow().stream()
				.anyMatch(line -> line.contains("no published files") && line.contains("[groups.empty]")));
	}

	@Test
	void modpackIdsAreSevenCharacterLowercaseBase36() {
		String generated = ModpackId.generate();
		assertTrue(ModpackId.isValid(generated));
		assertEquals(7, generated.length());
		assertFalse(ModpackId.isValid(generated.toUpperCase(Locale.ROOT)));
		assertFalse(ModpackId.isValid("2adfc750-9dd4-5b11-9468-053404e1d74d"));
		assertFalse(ModpackId.isValid("abcdef"));
		assertThrows(IllegalArgumentException.class, () -> ModpackId.requireValid("not-an-id"));
	}

	private static final String HASH_A = "86f7e437faa5a7fce15d1ddcb9eaeaea377667b8";

	private static final String HASH_B = "e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98";
	private ModpackCandidate candidate(String description, String content) throws IOException {
		return candidate(tempDir.resolve("state"), Map.of("config/example.txt", content), description);
	}

	private ModpackCandidate candidate(Path root, String description, String content) throws IOException {
		return candidate(root, Map.of("config/example.txt", content), description);
	}

	private ModpackCandidate candidate(Map<String, String> files) throws IOException {
		return candidate(files, "multi");
	}

	private ModpackCandidate candidate(Map<String, String> files, String description) throws IOException {
		return candidate(tempDir.resolve("state"), files, description);
	}

	private ModpackCandidate candidate(Path root, Map<String, String> files, String description) throws IOException {
		Path staging = Files.createDirectories(root.resolve("staging"));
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
		group.description = description;
		group.files = entries;
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
	}

	private ModpackCandidate sharedCandidate(Path state, String modpackId, String content) throws IOException {
		Path staging = Files.createDirectories(state.resolve("staging"));
		Path staged = Files.createTempFile(staging, "c-", ".staged");
		Files.writeString(staged, content, StandardCharsets.UTF_8);
		String hash = sha1(content);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = modpackId;
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.description = "g";
		group.files = Map.of("config/x.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(content.length()), false, hash, null));
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), new TreeMap<>(Map.of(hash, new StagedObject(hash, content.length(), staged))), List.of());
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
		staged.put(performanceHash, new StagedObject(performanceHash, performanceContent.length(), performanceFile));
		staged.put(fantasyHash, new StagedObject(fantasyHash, fantasyContent.length(), fantasyFile));
		return new ModpackCandidate(GroupManifestValidator.validate(fields), staged, List.of());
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

	private static String receipt(Path objects) throws IOException {
		try (var receipts = Files.list(objects.getParent().resolve("object-owners"))) {
			Path receipt = receipts.filter(path -> path.getFileName().toString().endsWith(".server.json")).findFirst().orElseThrow();
			return Files.readString(receipt);
		}
	}

	private DataRootResolver.Location location(Path shared, String instance) {
		return new DataRootResolver.Location(shared, HashUtils.sha1(instance), tempDir.resolve(instance));
	}

	private DataRootResolver.Location location(Path objects) {
		return new DataRootResolver.Location(objects.getParent(), HashUtils.sha1("test:" + objects), objects.getParent());
	}

	private static boolean leftovers(Path state, String prefix) throws IOException {
		try (var leftovers = Files.list(state)) {
			return leftovers.anyMatch(path -> path.getFileName().toString().startsWith(prefix));
		}
	}

	private static String legacyReceipt(Path objects) {
		return HashUtils.sha1("generation-store:" + objects.toAbsolutePath().normalize()) + ".server.json";
	}

	private static List<String> receipts(Path root) throws IOException {
		try (var receipts = Files.list(root.resolve("object-owners"))) {
			return receipts.map(path -> path.getFileName().toString()).sorted().toList();
		}
	}

	private static String sha1(String content) {
		return HashUtils.sha1(content.getBytes(StandardCharsets.UTF_8));
	}

	private static JournalEntry entry(long seq, String content) {
		String sha1 = sha1(content);
		return new JournalEntry(seq, sha1, sha1("policy-" + seq), TestPacks.CREATED, "Entry " + seq, JournalEntry.NO_RESTORE,
				List.of(new JournalEntry.Change("config/example.txt", null, 0, sha1, content.length())));
	}

	private static GroupManifest manifestWithFiles(String id, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files, String description, String category, String deletion) {
		return manifestWithGroups(id, Map.of("main", files), description, category, deletion);
	}

	private static GroupManifest manifestWithGroups(String id, Map<String, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields>> groups) {
		return manifestWithGroups(id, groups, "", "", "");
	}

	private static GroupManifest manifestWithGroups(String id, Map<String, Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields>> groups, String description, String category,
			String deletion) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = id;
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> declarations = new LinkedHashMap<>();
		if (!category.isEmpty()) fields.categories = Map.of(category, new ModpackJsons.CompleteModpackContentFields.CategoryFields());
		for (var entry : groups.entrySet()) {
			var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = GroupSelectionMode.OPTIONAL;
			group.category = category;
			group.description = entry.getKey().equals("main") ? description : "";
			group.files = entry.getValue();
			declarations.put(entry.getKey(), group);
		}
		fields.groups = declarations;
		return GroupManifestValidator.validate(fields);
	}

	private static GroupManifest categorizedManifest(String categoryId, String categoryName) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var cat = new ModpackJsons.CompleteModpackContentFields.CategoryFields();
		cat.name = categoryName;
		fields.categories = Map.of(categoryId, cat);
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.category = categoryId;
		group.selection = GroupSelectionMode.OPTIONAL;
		group.files = Map.of();
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	private static ModpackJsons.CompleteModpackContentFields.GroupFileFields file(String size, String hash, String murmur) {
		return new ModpackJsons.CompleteModpackContentFields.GroupFileFields(size, false, hash, murmur);
	}

	private static TreeMap<String, OwnershipLedger.Entry> ledgerSource() {
		TreeMap<String, OwnershipLedger.Entry> map = new TreeMap<>();
		map.put("mods/a.jar", ledgerEntry("mods/a.jar", "a"));
		map.put("mods/z.jar", ledgerEntry("mods/z.jar", "b"));
		return map;
	}

	private static OwnershipLedger.Entry ledgerEntry(String path, String hash) {
		var hashes = new TreeSet<ContentRef>();
		hashes.add(new ContentRef(hash.repeat(40), 7));
		return new OwnershipLedger.Entry(path, hashes, new TreeSet<>(Set.of("main")), OwnershipLedger.Status.PRESENT);
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 config() {
		return config(GroupSelectionMode.REQUIRED);
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 config(GroupSelectionMode selection) {
		ServerConfigJsons.ServerConfigFieldsV3 config = new ServerConfigJsons.ServerConfigFieldsV3();
		ServerConfigJsons.GroupDeclaration main = new ServerConfigJsons.GroupDeclaration();
		main.selection = selection;
		main.fromServer = Set.of();
		main.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.autoExcludeServerSideMods = ServerSideModExclusion.DISABLED;
		config.modpack.exclude = Set.of();
		config.modpack.editable = Set.of();
		config.modpack.groups = Map.of("main", main);
		config.validateSecrets = false;
		return config;
	}

	private static GroupManifest manifestOf(Map<String, GroupSelectionMode> groups, Map<String, Map<String, String>> filesByGroup) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = entry.getValue();
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
			for (var file : filesByGroup.getOrDefault(entry.getKey(), Map.of()).entrySet()) {
				String sha1 = HashUtils.sha1(file.getValue().getBytes(StandardCharsets.UTF_8));
				files.put(file.getKey(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(file.getValue().length()), false, sha1, null));
			}
			group.files = files;
			groupFields.put(entry.getKey(), group);
		}
		fields.groups = groupFields;
		return GroupManifestValidator.validate(fields);
	}

	/** Installs the process-wide config, environment, data root, and host, and restores them afterward. */

	private final class Runtime implements AutoCloseable {

		private final ServerConfigJsons.ServerConfigFieldsV3 serverConfig = ServerConfigStore.installed();

		private final Environment environment = Environment.installed();

		private final NettyServer hostServer = Hosting.serverOrNull();

		private final String previousDataRoot = System.getProperty(StoragePaths.DATA_ROOT_PROPERTY);
		Runtime(ServerConfigJsons.ServerConfigFieldsV3 config) {
			ServerConfigStore.install(config);
			TestEnvironment.swap(null, ModPlatform.FABRIC, "test", "test", "test", "test", Path.of("automodpack-test.jar"));
			System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, tempDir.resolve("data").toAbsolutePath().normalize().toString());
		}

		@Override
		public void close() {
			ServerConfigStore.install(serverConfig);
			TestEnvironment.restore(environment);
			Hosting.installServer(hostServer);
			if (previousDataRoot == null) System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
			else System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previousDataRoot);
		}
	}
}
