package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileTrees;

/** The boot-time memo in {@link DataRootResolver}: repeated answers cost no probes, and changed inputs still re-resolve. */
class DataRootResolverMemoTest {
	private static final String PROBE_FILE_MARKER = ".write-probe-";

	@TempDir
	Path temporaryDirectory;

	@Test
	void repeatedResolvesReuseTheAnswerWithoutProbingTheRootAgain() throws Exception {
		Path game = Files.createDirectory(temporaryDirectory.resolve("game"));
		Path data = Files.createDirectory(temporaryDirectory.resolve("data"));
		TestDataRoot.with(data, () -> {
			// Every probe creates and deletes a file in the root, which moves the folder's own modification time.
			FileTime untouched = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
			Files.setLastModifiedTime(data, untouched);
			DataRootResolver.Location first = DataRootResolver.resolve(game, false);
			assertEquals(data.toAbsolutePath().normalize(), first.root());
			assertNotEquals(untouched, Files.getLastModifiedTime(data), "the first resolve probes the configured root");

			Files.setLastModifiedTime(data, untouched);
			for (int round = 0; round < 25; round++) assertEquals(first, DataRootResolver.resolve(game, false));
			assertEquals(
					untouched, Files.getLastModifiedTime(data),
					"a memoized answer must not write-probe the data root again");
			try (var entries = Files.list(data)) {
				assertTrue(
						entries.noneMatch(entry -> entry.getFileName().toString().contains(PROBE_FILE_MARKER)),
						"no probe file may survive a resolve");
			}
			return null;
		});
	}

	@Test
	void anAnswerThatFillsTheMemoIsStillReused() throws Exception {
		Path data = Files.createDirectory(temporaryDirectory.resolve("data"));
		FileTime untouched = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
		TestDataRoot.with(data, () -> {
			// Other tests in this process already put an unknown number of answers there, so one of these fills it.
			for (int game = 0; game < DataRootResolver.MAX_MEMO_ENTRIES; game++) {
				Path directory = Files.createDirectory(temporaryDirectory.resolve("game" + game));
				DataRootResolver.Location first = DataRootResolver.resolve(directory, false);
				Files.setLastModifiedTime(data, untouched);
				assertEquals(first, DataRootResolver.resolve(directory, false));
				assertEquals(untouched, Files.getLastModifiedTime(data), "game " + game + " was probed again");
			}
			return null;
		});
	}

	@Test
	void aChangedConfiguredRootReplacesTheMemoizedAnswer() throws Exception {
		Path game = Files.createDirectory(temporaryDirectory.resolve("game"));
		Path firstData = Files.createDirectory(temporaryDirectory.resolve("first-data"));
		Path secondData = Files.createDirectory(temporaryDirectory.resolve("second-data"));
		DataRootResolver.Location first = TestDataRoot.with(firstData, () -> DataRootResolver.resolve(game, false));
		DataRootResolver.Location second = TestDataRoot.with(secondData, () -> DataRootResolver.resolve(game, false));
		assertEquals(firstData.toAbsolutePath().normalize(), first.root());
		assertEquals(secondData.toAbsolutePath().normalize(), second.root());
		assertEquals(first.ownerId(), second.ownerId(), "the same installation keeps its identity across data roots");
		assertEquals(
				first, TestDataRoot.with(firstData, () -> DataRootResolver.resolve(game, false)),
				"returning to a previous root must answer for that root, not the last one");
	}

	@Test
	void deletingTheDataRootOrTheGameDirectoryReResolvesInsteadOfReturningAStaleAnswer() throws Exception {
		Path game = Files.createDirectory(temporaryDirectory.resolve("game"));
		Path data = Files.createDirectory(temporaryDirectory.resolve("data"));
		TestDataRoot.with(data, () -> {
			DataRootResolver.Location first = DataRootResolver.resolve(game, false);
			FileTrees.delete(data);
			assertFalse(Files.exists(data));
			DataRootResolver.Location reResolved = DataRootResolver.resolve(game, false);
			assertEquals(first, reResolved);
			assertTrue(Files.isDirectory(data), "the deleted data root must be re-created by the fresh probe");

			// The data root can outlive the instance; deleting only the game directory must still rebuild the local
			// data directory and owner identity instead of handing back a path that no longer exists.
			FileTrees.delete(game);
			DataRootResolver.Location afterGameDeletion = DataRootResolver.resolve(game, false);
			assertEquals(data.toAbsolutePath().normalize(), afterGameDeletion.root());
			assertTrue(Files.isDirectory(afterGameDeletion.ownerPath()), "the game directory must be re-created");
			assertTrue(
					Files.isDirectory(game.resolve(StoragePaths.AUTOMODPACK_DIR)),
					"the local automodpack directory must be re-created");
			return null;
		});
	}
}
