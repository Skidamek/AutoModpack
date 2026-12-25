package pl.skidam.automodpack_core.update;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Runs one instance's timeline snapshot in a child JVM so its planning lease dies with its process. */
public final class TimelineSnapshotChild {
	static final String SNAPSHOT_PATH = "config/player-edit.toml";
	static final String SNAPSHOT_CONTENT = "player edit before update\n";

	private TimelineSnapshotChild() {}

	public static void main(String[] args) throws Exception {
		ClientStorage storage = TestDataRoot.open(Path.of(args[0]), Path.of(args[1]));
		Files.createDirectories(storage.modsDirectory());
		Path live = storage.gamePath(SNAPSHOT_PATH);
		Files.createDirectories(live.getParent());
		Files.writeString(live, SNAPSHOT_CONTENT, StandardCharsets.UTF_8);
		StateRecorder.snapshotIfDirty(
				storage, Set.of(new InstanceTree.Key(Root.GAME_DIR, "", SNAPSHOT_PATH)), ClientStateJournal.Kind.LIVE,
				"", "player-edit");
	}
}
