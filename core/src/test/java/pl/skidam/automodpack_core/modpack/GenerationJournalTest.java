package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.generation.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The append-only generation journal and its entry wire format. */

class GenerationJournalTest extends ServerGenerationFixtures {

	@Test
	void journalTornTailsAreDroppedOrRepaired() throws Exception {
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
	}

	@Test
	void aMalformedLaterLineKeepsTheIntactPrefix() throws Exception {
		byte[] original = malformedTwoLineJournal();
		Path path = tempDir.resolve("malformed-prefix.jsonl");
		Files.write(path, original);
		Journal journal = Journal.open(path);
		assertEquals(1, journal.length());
		assertEquals(1, journal.head().seq());
		int firstNewline = 0;
		while (original[firstNewline] != '\n') firstNewline++;
		assertArrayEquals(Arrays.copyOf(original, firstNewline + 1), Files.readAllBytes(path));
		List<Path> asides = asides(path);
		assertEquals(1, asides.size());
		assertArrayEquals(original, Files.readAllBytes(asides.get(0)));

		Path observed = tempDir.resolve("malformed-observe.jsonl");
		Files.write(observed, original);
		assertThrows(Journal.UnusableContentException.class, () -> Journal.openWithoutRepair(observed));
		assertArrayEquals(original, Files.readAllBytes(observed));

		Path invalidEntry = tempDir.resolve("invalid-entry.jsonl");
		String firstLine = new String(original, 0, firstNewline, StandardCharsets.UTF_8);
		byte[] invalid = firstLine.replace("\"seq\":1", "\"seq\":0").stripTrailing().getBytes(StandardCharsets.UTF_8);
		Files.write(invalidEntry, invalid);
		assertThrows(Journal.UnusableContentException.class, () -> Journal.openWithoutRepair(invalidEntry));
		assertArrayEquals(invalid, Files.readAllBytes(invalidEntry));
	}

	private byte[] malformedTwoLineJournal() throws Exception {
		Path path = tempDir.resolve("malformed-source.jsonl");
		Journal journal = Journal.open(path);
		journal.append(entry(1, "one"));
		journal.append(entry(2, "two"));
		String[] lines = Files.readString(path, StandardCharsets.UTF_8).split("\n");
		Files.writeString(path, lines[0] + "\nthis is not json\n" + lines[1] + "\n", StandardCharsets.UTF_8);
		return Files.readAllBytes(path);
	}

	private List<Path> asides(Path path) throws IOException {
		String prefix = path.getFileName() + ".corrupt-";
		try (var entries = Files.list(path.getParent())) {
			return entries.filter(candidate -> candidate.getFileName().toString().startsWith(prefix)).toList();
		}
	}

	@Test
	void anRc7JournalLineReadsAsSchemaOne() throws Exception {
		Path file = tempDir.resolve("rc7-journal.jsonl");
		try (InputStream fixture = GenerationJournalTest.class.getResourceAsStream("/pl/skidam/automodpack_core/modpack/generation/rc.7-journal.jsonl")) {
			assertNotNull(fixture, "rc.7 journal fixture");
			Files.copy(fixture, file);
		}
		Journal journal = Journal.open(file);
		assertEquals(1, journal.length());
		assertEquals(HASH_A, journal.head().contentToken());
	}

	@Test
	void aNewerJournalSchemaFailsInPlace() throws Exception {
		Path file = tempDir.resolve("newer-schema.jsonl");
		Journal.open(file).append(entry(1, "one"));
		Files.writeString(file, Files.readString(file, StandardCharsets.UTF_8) + "{\"schemaVersion\":2}\n", StandardCharsets.UTF_8);
		byte[] original = Files.readAllBytes(file);
		IOException failure = assertThrows(IOException.class, () -> Journal.open(file));
		assertTrue(failure.getMessage().contains("newer AutoModpack"));
		assertArrayEquals(original, Files.readAllBytes(file));
		assertFalse(leftovers(tempDir, "newer-schema.jsonl.corrupt-"));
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
}
