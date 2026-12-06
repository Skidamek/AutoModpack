package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.FIRST_PACK;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.sha1;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The per-pack head document and journal mirrors: fetched replica replacement, corrupt evidence set aside, and
 * memoized reads.
 */
class ClientHeadAndJournalMirrorTest {
	@TempDir
	Path temporaryDirectory;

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

	private ClientStorage storage() throws Exception {
		return ClientStoreFixtures.storage(temporaryDirectory);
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
}
