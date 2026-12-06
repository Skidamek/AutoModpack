package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;

/** The fate each durable document kind gives missing, unusable, and torn content, plus byte-identical golden output. */
class DurableFateTest {
	@TempDir
	Path temporaryDirectory;

	enum Scenario {
		MISSING, EMPTY, GARBAGE, INVALID_UTF8, VALIDATION, DIRECTORY, SYMLINK, TORN_TAIL
	}

	@Test
	void uniqueDeclarationHasNoSetAsideMethod() {
		assertFalse(Arrays.stream(Durable.Unique.class.getDeclaredMethods()).anyMatch(method -> method.getName().equals("setAside")));
		assertThrows(NoSuchMethodException.class, () -> Durable.Unique.class.getMethod("setAside"));
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Scenario.class)
	void uniqueFailsInPlaceWithoutTouchingTheEvidence(Scenario scenario) throws Exception {
		Path path = temporaryDirectory.resolve("unique.json");
		Durable.Unique<Document> document = Durable.unique(path, Document.class, "Test unique", Document::valid);
		switch (scenario) {
			case MISSING -> {
				assertTrue(document.read().isEmpty());
				assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
			}
			case EMPTY -> {
				Files.createFile(path);
				IOException failure = assertThrows(IOException.class, document::read);
				assertNotNull(failure.getCause());
				assertEquals(0, Files.size(path));
				assertTrue(asides(path).isEmpty());
			}
			case GARBAGE -> {
				byte[] original = "{\"value\":".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertThrows(IOException.class, document::read);
				assertArrayEquals(original, Files.readAllBytes(path));
				assertTrue(asides(path).isEmpty());
			}
			case INVALID_UTF8 -> {
				byte[] original = {(byte) 0xC3, 0x28};
				Files.write(path, original);
				IOException failure = assertThrows(IOException.class, document::read);
				assertNotNull(failure.getCause());
				assertArrayEquals(original, Files.readAllBytes(path));
				assertTrue(asides(path).isEmpty());
			}
			case VALIDATION -> {
				byte[] original = "{\"value\":-1}".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				IOException failure = assertThrows(IOException.class, document::read);
				assertNotNull(failure.getCause());
				assertArrayEquals(original, Files.readAllBytes(path));
				assertTrue(asides(path).isEmpty());
			}
			case DIRECTORY -> {
				Files.createDirectory(path);
				assertThrows(IOException.class, document::read);
				assertTrue(Files.isDirectory(path));
				assertTrue(asides(path).isEmpty());
			}
			case SYMLINK -> {
				symlink(path, temporaryDirectory.resolve("unique-target.json"));
				assertThrows(IOException.class, document::read);
				assertTrue(Files.isSymbolicLink(path));
				assertTrue(asides(path).isEmpty());
			}
			case TORN_TAIL -> {
				byte[] original = "{\"value\":7,\"note\":\"tail\"}".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertEquals(7, document.read().orElseThrow().value);
				assertArrayEquals(original, Files.readAllBytes(path));
				assertTrue(asides(path).isEmpty());
			}
		}
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Scenario.class)
	void rebuildableSetsUnusableContentAsideAndReadsItAsEmpty(Scenario scenario) throws Exception {
		Path path = temporaryDirectory.resolve("rebuildable.json");
		Durable.Rebuildable<Document> document = Durable.rebuildable(path, Document.class, "Test rebuildable", Document::valid);
		switch (scenario) {
			case MISSING -> {
				assertTrue(document.read().isEmpty());
				assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
			}
			case EMPTY -> {
				Files.createFile(path);
				assertSetAside(document::read, path);
			}
			case GARBAGE -> {
				byte[] original = "{\"value\":".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertSetAside(document::read, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case INVALID_UTF8 -> {
				byte[] original = {(byte) 0xC3, 0x28};
				Files.write(path, original);
				assertSetAside(document::read, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case VALIDATION -> {
				byte[] original = "{\"value\":-1}".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertSetAside(document::read, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case DIRECTORY -> {
				Files.createDirectory(path);
				assertSetAside(document::read, path);
				assertTrue(Files.isDirectory(asides(path).get(0)));
			}
			case SYMLINK -> {
				symlink(path, temporaryDirectory.resolve("rebuildable-target.json"));
				assertSetAside(document::read, path);
				assertTrue(Files.isSymbolicLink(asides(path).get(0)));
			}
			case TORN_TAIL -> {
				byte[] original = "{\"value\":7,\"note\":\"tail\"}".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertEquals(7, document.read().orElseThrow().value);
				assertArrayEquals(original, Files.readAllBytes(path));
				assertTrue(asides(path).isEmpty());
			}
		}
	}

	@ParameterizedTest(name = "{0}")
	@EnumSource(Scenario.class)
	void journalSnapshotsTheIntactPrefixAndSetsAsideRealCorruption(Scenario scenario) throws Exception {
		Path path = temporaryDirectory.resolve("journal.jsonl");
		Durable.Journal<Document> journal = Durable.journal(path, Document.class, "Test journal", Document::valid);
		switch (scenario) {
			case MISSING -> {
				assertTrue(journal.snapshot().isEmpty());
				assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
			}
			case EMPTY -> {
				Files.createFile(path);
				assertTrue(journal.snapshot().isEmpty());
				assertTrue(asides(path).isEmpty());
				assertEquals(0, Files.size(path));
			}
			case GARBAGE -> {
				byte[] original = "{\"value\":\n".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertJournalSetAside(journal, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case INVALID_UTF8 -> {
				byte[] original = {(byte) 0xC3, 0x28, '\n'};
				Files.write(path, original);
				assertJournalSetAside(journal, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case VALIDATION -> {
				byte[] original = "{\"value\":-1}\n".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				assertJournalSetAside(journal, path);
				assertArrayEquals(original, Files.readAllBytes(asides(path).get(0)));
			}
			case DIRECTORY -> {
				Files.createDirectory(path);
				assertJournalSetAside(journal, path);
				assertTrue(Files.isDirectory(asides(path).get(0)));
			}
			case SYMLINK -> {
				symlink(path, temporaryDirectory.resolve("journal-target.json"));
				assertJournalSetAside(journal, path);
				assertTrue(Files.isSymbolicLink(asides(path).get(0)));
			}
			case TORN_TAIL -> {
				byte[] original = "{\"value\":1,\"note\":\"a\"}\n{\"value\":2".getBytes(StandardCharsets.UTF_8);
				Files.write(path, original);
				List<Document> snapshot = journal.snapshot();
				assertEquals(1, snapshot.size());
				assertEquals(1, snapshot.get(0).value);
				assertTrue(asides(path).isEmpty());
				journal.repairTail();
				assertEquals("{\"value\":1,\"note\":\"a\"}\n", Files.readString(path, StandardCharsets.UTF_8));
				assertEquals(1, journal.snapshot().size());
				assertTrue(asides(path).isEmpty());
			}
		}
	}

	@Test
	void journalSnapshotRacesAppendsWithoutTornLineFailures() throws Exception {
		Path path = temporaryDirectory.resolve("journal-race.jsonl");
		Durable.Journal<Document> journal = Durable.journal(path, Document.class, "Test journal", Document::valid);
		int total = 300;
		AtomicReference<Throwable> writerFailure = new AtomicReference<>();
		CountDownLatch start = new CountDownLatch(1);
		Thread writer = new Thread(() -> {
			try {
				start.await();
				for (int index = 0; index < total; index++) journal.append(Document.of(index));
			} catch (Throwable failure) {
				writerFailure.set(failure);
			}
		}, "durable-journal-writer");
		writer.start();
		start.countDown();
		while (writer.isAlive()) {
			List<Document> snapshot = journal.snapshot();
			for (int index = 0; index < snapshot.size(); index++) assertEquals(index, snapshot.get(index).value, "snapshot is a prefix of the journal");
		}
		writer.join(TimeUnit.SECONDS.toMillis(30));
		assertFalse(writer.isAlive(), "the writer completes");
		if (writerFailure.get() != null) throw new AssertionError("the writer failed", writerFailure.get());
		assertEquals(total, journal.snapshot().size());
	}

	@Test
	void uniqueUpdateCreatesTheDefaultThenFoldsTheCurrentValue() throws Exception {
		Path path = temporaryDirectory.resolve("update.json");
		Durable.Unique<Document> document = Durable.unique(path, Document.class, "Test update", Document::valid);
		assertEquals(2, document.update(() -> Document.of(1), current -> {
			current.value++;
			return current;
		}).value);
		assertEquals(3, document.update(() -> Document.of(99), current -> {
			current.value++;
			return current;
		}).value);
		assertEquals(3, document.read().orElseThrow().value);
	}

	@Test
	void rebuildableUpdateReplacesCorruptContentWithTheDefault() throws Exception {
		Path path = Files.writeString(temporaryDirectory.resolve("rebuild-update.json"), "{bad", StandardCharsets.UTF_8);
		Durable.Rebuildable<Document> document = Durable.rebuildable(path, Document.class, "Test rebuild", Document::valid);
		assertEquals(4, document.update(() -> Document.of(3), current -> {
			current.value++;
			return current;
		}).value);
		assertEquals(1, asides(path).size());
		assertEquals(4, document.read().orElseThrow().value);
	}

	@Test
	void prettyBytesMatchTheHistoricalGoldenOutput() throws Exception {
		Document value = Document.of(7);
		value.note = "hello";
		Path durable = temporaryDirectory.resolve("pretty-durable.json");
		Durable.unique(durable, Document.class, "Test pretty", document -> document, Durable.Options.defaults()).write(value);
		String expected = """
				{
				  "value": 7,
				  "note": "hello"
				}""";
		assertEquals(expected, Files.readString(durable, StandardCharsets.UTF_8));
	}

	@Test
	void compactBytesMatchTheHistoricalGoldenOutput() throws Exception {
		Document value = Document.of(8);
		value.note = "compact";
		Path durable = temporaryDirectory.resolve("compact-durable.json");
		Durable.rebuildable(durable, Document.class, "Test compact", document -> document, Durable.Options.compact()).write(value);
		assertEquals("{\"value\":8,\"note\":\"compact\"}", Files.readString(durable, StandardCharsets.UTF_8));
	}

	@Test
	void journalLinesMatchCompactAppendOutput() throws Exception {
		Path path = temporaryDirectory.resolve("journal-golden.jsonl");
		Durable.Journal<Document> journal = Durable.journal(path, Document.class, "Test journal", Document::valid);
		Document first = Document.of(9);
		first.note = "first";
		Document second = Document.of(10);
		journal.append(first);
		journal.append(second);
		assertEquals(ConfigTools.COMPACT.toJson(first) + "\n" + ConfigTools.COMPACT.toJson(second) + "\n", Files.readString(path, StandardCharsets.UTF_8));
	}

	private void assertSetAside(Read read, Path path) throws IOException {
		assertTrue(read.run().isEmpty());
		assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(path).size());
	}

	private void assertJournalSetAside(Durable.Journal<Document> journal, Path path) throws IOException {
		assertTrue(journal.snapshot().isEmpty());
		assertFalse(Files.exists(path, LinkOption.NOFOLLOW_LINKS));
		assertEquals(1, asides(path).size());
	}

	private List<Path> asides(Path path) throws IOException {
		String prefix = path.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER;
		try (var entries = Files.list(path.getParent())) {
			return entries.filter(candidate -> candidate.getFileName().toString().startsWith(prefix)).toList();
		}
	}

	private void symlink(Path link, Path target) throws IOException {
		Files.writeString(target, "{\"value\":5}", StandardCharsets.UTF_8);
		try {
			Files.createSymbolicLink(link, target);
		} catch (UnsupportedOperationException | FileSystemException unavailable) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + unavailable);
		}
	}

	@FunctionalInterface
	private interface Read {
		Optional<Document> run() throws IOException;
	}

	public static class Document {
		public int value;
		public String note;

		static Document of(int value) {
			Document document = new Document();
			document.value = value;
			return document;
		}

		static Document valid(Document document) {
			if (document.value < 0) throw new IllegalArgumentException("Document value must not be negative");
			return document;
		}
	}
}
