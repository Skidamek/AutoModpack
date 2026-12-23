package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Which file is the player's own under a path a pack holds now, told from timelines as released versions wrote them. */
class PriorGameDirTest {
	private static final String PATH = "config/added.toml";
	private static final String PACKS = "a".repeat(40);
	private static final String PLAYERS = "b".repeat(40);
	private static final String HELD = "held-update";

	@TempDir
	Path temporaryDirectory;

	private final List<Snapshot> timeline = new ArrayList<>();

	@Test
	void aFileAHeldUpdateHadAlreadyWrittenIsNotThePlayers() throws Exception {
		snapshot(Kind.UPDATE, "installed");
		snapshot(Kind.LIVE, HELD, game(PACKS));
		snapshot(Kind.UPDATE, HELD, game(PACKS), pack());

		assertEquals(Map.of(), prior());
	}

	@Test
	void theFileAHeldUpdateHadAlreadyReplacedIsThePlayers() throws Exception {
		snapshot(Kind.UPDATE, "installed", game(PLAYERS));
		snapshot(Kind.LIVE, HELD, game(PACKS));
		snapshot(Kind.UPDATE, HELD, game(PACKS), pack());

		assertEquals(Map.of(PATH, game(PLAYERS)), prior());
	}

	@Test
	void aFileThePlayerHadBeforeThePackStaysTheirsWhenThePackShipsTheSame() throws Exception {
		snapshot(Kind.LIVE, "install", game(PACKS));
		snapshot(Kind.INSTALL, "install", game(PACKS), pack());

		assertEquals(Map.of(PATH, game(PACKS)), prior());
	}

	private Map<String, TrackedFile> prior() throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		return StateHistory.priorGameDir(storage, timeline, path -> true);
	}

	private void snapshot(Kind kind, String transactionId, TrackedFile... files) {
		InstanceTree tree = InstanceTree.of(InstanceTree.LiveIdentity.empty(), List.of(files));
		timeline.add(
				new Snapshot(
						timeline.size() + 1, kind, "", transactionId, Instant.EPOCH, tree, false, null, Map.of(),
						Map.of()));
	}

	private static TrackedFile game(String sha1) {
		return new TrackedFile(Root.GAME_DIR, "", PATH, sha1, 1);
	}

	private static TrackedFile pack() {
		return new TrackedFile(Root.PROJECTION, "", PATH, PACKS, 1);
	}
}
