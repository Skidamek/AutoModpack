package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.InstanceTree.LiveIdentity;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * A timeline line stores only what changed since the tree before it, so reading folds every line onto its parent. Any
 * history written must read back as exactly the trees that were written, and a line naming a row its parent lacks, or
 * the same row twice, is damage the read sets aside.
 */
class TimelineFoldPropertyTest {
	private static final int SEEDS = 32;
	private static final int SNAPSHOTS = 30;

	@TempDir
	Path temporaryDirectory;

	@Test
	void everyWrittenHistoryReadsBackAsTheTreesThatWereWritten() throws Exception {
		for (int seed = 0; seed < SEEDS; seed++) {
			SplittableRandom random = new SplittableRandom(seed);
			ClientStorage storage = TestDataRoot
					.open(temporaryDirectory.resolve("game-" + seed), temporaryDirectory.resolve("data-" + seed));
			ClientStateJournal journal = ClientStateJournal.open(storage);
			TreeMap<String, TrackedFile> live = new TreeMap<>();
			List<InstanceTree> written = new ArrayList<>();
			for (int snapshot = 0; snapshot < SNAPSHOTS; snapshot++) {
				int changes = 1 + random.nextInt(snapshot == 0 ? 40 : 6);
				for (int change = 0; change < changes; change++) {
					Root root = random.nextBoolean() ? Root.GAME_DIR : Root.PROJECTION;
					String path = String.format(Locale.ROOT, "config/f%02d.toml", random.nextInt(60));
					String key = root + "/" + path;
					if (live.containsKey(key) && random.nextInt(3) == 0) {
						live.remove(key);
					} else {
						String content = seed + ":" + snapshot + ":" + change;
						live.put(
								key, new TrackedFile(root, "", path, HashUtils.sha1(bytes(content)), content.length()));
					}
				}
				InstanceTree tree = InstanceTree.of(LiveIdentity.empty(), List.copyOf(live.values()));
				journal.append(tree, Kind.LIVE, "", "txn-" + snapshot);
				written.add(tree);
			}
			// Twice: the first read proves every line, the second takes the proven shortcut.
			for (int read = 0; read < 2; read++) {
				List<Snapshot> entries = ClientStateJournal.open(storage).entries();
				assertEquals(written.size(), entries.size(), "seed " + seed);
				for (int index = 0; index < written.size(); index++) {
					String context = "seed " + seed + " snapshot " + index + " read " + read;
					assertEquals(written.get(index).files(), entries.get(index).tree().files(), context);
					assertEquals(written.get(index).sha1(), entries.get(index).tree().sha1(), context);
				}
			}
		}
	}

	@Test
	void aLineRemovingARowItsParentLacksIsSetAside() throws Exception {
		ClientStorage storage = twoSnapshots("untracked");
		rewriteLastLine(storage, fields -> {
			ClientStorageJsons.FileKeyFields gone = new ClientStorageJsons.FileKeyFields();
			gone.root = Root.GAME_DIR.name();
			gone.path = "config/never-tracked.toml";
			List<ClientStorageJsons.FileKeyFields> removed = new ArrayList<>(fields.removed);
			removed.add(gone);
			fields.removed = removed;
		});
		assertOnlyFirstSnapshotSurvives(storage);
	}

	@Test
	void aLineRepeatingARowIsSetAside() throws Exception {
		ClientStorage storage = twoSnapshots("repeat");
		rewriteLastLine(storage, fields -> {
			List<ClientStorageJsons.InstanceTreeFields.FileFields> rows = new ArrayList<>(fields.tree.files);
			rows.add(rows.get(0));
			fields.tree.files = rows;
		});
		assertOnlyFirstSnapshotSurvives(storage);
	}

	private ClientStorage twoSnapshots(String name) throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve(name + "-game"), temporaryDirectory.resolve(name + "-data"));
		ClientStateJournal journal = ClientStateJournal.open(storage);
		TrackedFile kept = new TrackedFile(Root.GAME_DIR, "", "config/kept.toml", HashUtils.sha1(bytes("kept")), 4);
		TrackedFile first = new TrackedFile(Root.GAME_DIR, "", "config/changed.toml", HashUtils.sha1(bytes("a")), 1);
		TrackedFile second = new TrackedFile(Root.GAME_DIR, "", "config/changed.toml", HashUtils.sha1(bytes("b")), 1);
		journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(kept, first)), Kind.LIVE, "", "txn-1");
		journal.append(InstanceTree.of(LiveIdentity.empty(), List.of(kept, second)), Kind.LIVE, "", "txn-2");
		return storage;
	}

	private static void rewriteLastLine(ClientStorage storage, Consumer<ClientStorageJsons.SnapshotFields> edit)
			throws Exception {
		Path file = storage.stateHistoryJournalFile();
		List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
		ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT
				.fromJson(lines.get(1), ClientStorageJsons.SnapshotFields.class);
		assertTrue(fields.delta, "the second line stores only what changed");
		edit.accept(fields);
		lines.set(1, ConfigTools.COMPACT.toJson(fields));
		Files.write(file, lines, StandardCharsets.UTF_8);
	}

	private static void assertOnlyFirstSnapshotSurvives(ClientStorage storage) throws Exception {
		Path file = storage.stateHistoryJournalFile();
		assertEquals(1, ClientStateJournal.open(storage).entries().size());
		try (var listing = Files.list(file.getParent())) {
			assertEquals(
					1,
					listing.filter(path -> path.getFileName().toString().startsWith(file.getFileName() + ".corrupt-"))
							.count());
		}
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}
}
