package pl.skidam.automodpack_core.update;

import java.nio.file.Files;
import java.nio.file.Path;

import pl.skidam.automodpack_core.storage.TestDataRoot;

/** Runs the rc.7 timeline migration alone in a child JVM, so the proof can cap its heap without capping the whole test worker. */
public final class Rc7MigrationSmallHeap {
	private Rc7MigrationSmallHeap() {}

	public static void main(String[] args) throws Exception {
		Path game = Path.of(args[0]);
		Path data = Path.of(args[1]);
		Path journal = Path.of(args[2]);
		Path trees = Path.of(args[3]);
		ClientStorage storage = TestDataRoot.open(game, data);
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		Files.move(journal, storage.stateHistoryJournalFile());
		Files.move(trees, storage.stateHistoryTreesDirectory());
		ClientStateJournal.migrateRc7(storage);
	}
}
