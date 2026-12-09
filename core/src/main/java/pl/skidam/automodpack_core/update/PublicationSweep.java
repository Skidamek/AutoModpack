package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import pl.skidam.automodpack_core.fs.FileTrees;

/**
 * The working state no journal owns any more. Every apply rolls forward, so the only tree worth keeping is the one the
 * game can load right now; the working directories an older version left behind are settled here.
 */
public final class PublicationSweep {
	private PublicationSweep() {}

	public static void sweepUnpinnedDirectories(ClientStorage storage) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			settleLegacyDirectories(storage);
			return null;
		});
	}

	/**
	 * Settles the two directories an older version's swap left behind: a crash between its moves left {@code backup/}
	 * as the only complete projection, which goes back to {@code active/}; otherwise both go.
	 */
	static void settleLegacyDirectories(ClientStorage storage) throws IOException {
		ClientStorageMutation.run(storage, () -> {
			FileTrees.delete(storage.legacyIncomingDirectory());
			Path backup = storage.legacyBackupDirectory();
			if (Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
				if (Files.exists(storage.activeDirectory(), LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(backup);
				else FileTrees.moveRecoverableDirectory(backup, storage.activeDirectory());
			}
			return null;
		});
	}

	public static Path retireJournal(ClientStorage storage) throws IOException {
		return ClientStorageMutation.run(storage, () -> {
			UpdateJournal journal = new UpdateJournal(storage);
			Path stuckJournal = journal.quarantine();
			if (stuckJournal == null) return null;
			sweepUnpinnedDirectories(storage);
			return stuckJournal;
		});
	}
}
