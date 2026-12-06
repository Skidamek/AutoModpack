package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.generation.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The append-only generation journal and its entry wire format. */

class GenerationJournalTest extends ServerGenerationFixtures {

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
}
