package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.util.function.Predicate;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;

/** The commit engine of a game running on Windows, for tests outside this package that drive the real planner. */
public final class HeldFiles {
	private HeldFiles() {}

	public static UpdateCommit inGame(ClientStorage storage, Predicate<Path> held) {
		return new UpdateCommit(storage, holding(held));
	}

	/** Puts one file back through {@code commit}; true when it still waits. */
	public static boolean restoreFile(ClientStorage storage, UpdateCommit commit, long seq, String path)
			throws IOException {
		return StateHistory.restoreFile(storage, commit, seq, UpdatePlan.Root.GAME_DIR, path);
	}

	/** Puts every changed file of the active pack back through {@code commit}. */
	public static void putBackDrift(ClientStorage storage, UpdateCommit commit, SelectedModpackTarget active)
			throws IOException {
		ClientGenerationReconcile.putBackDrift(
				storage, commit, ClientGenerationVerdict.read(storage, active, storage.clientConfig().current()));
	}

	public static OfflineRepair repair(ClientStorage storage, Predicate<Path> held) {
		return new OfflineRepair(storage, holding(held));
	}

	/** A process holds every path {@code held} accepts, reported the way the JDK reports a sharing violation: a bare FileSystemException. */
	private static UpdateCommit.Probe holding(Predicate<Path> held) {
		return new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) throws IOException {
				if (held.test(target)) {
					throw new FileSystemException(
							target.toString(), null,
							"The process cannot access the file because it is being used by another process");
				}
			}
		};
	}
}
