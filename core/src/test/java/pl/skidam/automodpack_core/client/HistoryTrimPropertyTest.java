package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.StateHistory;

/**
 * Forgetting history costs the player only the history. Two instances live the same random life of installs, updates,
 * switches, removals, restores and the player's own edits, and only one of them ever trims: their game files stay the same to the
 * end, every snapshot that stays can still be restored, and Clean up frees exactly what it announced.
 */
class HistoryTrimPropertyTest {
	private static final int SEEDS = 16;
	private static final int STEPS = 30;
	private static final List<String> PATHS = List.of("config/a.txt", "config/b.txt", "config/c.txt");
	private static final List<String> OWN_MODS = List.of("mods/own-a.jar", "mods/own-b.jar");
	private static final List<String> PACKS = List.of("packaa1", "packbb1");

	@TempDir
	Path temporaryDirectory;

	@Test
	void trimmingNeverChangesWhatTheGameEndsUpWith() throws Exception {
		int pruned = 0;
		int restored = 0;
		for (int seed = 0; seed < SEEDS; seed++) {
			SplittableRandom random = new SplittableRandom(seed);
			ClientScenario trimmed = ClientScenario.open(temporaryDirectory.resolve("trimmed-" + seed));
			ClientScenario whole = ClientScenario.open(temporaryDirectory.resolve("whole-" + seed));
			for (int step = 0; step < STEPS; step++) {
				String context = "seed " + seed + " step " + step;
				int operation = random.nextInt(14);
				if (operation < 5) {
					String modpackId = PACKS.get(random.nextInt(PACKS.size()));
					Map<String, String> files = new HashMap<>();
					for (String path : PATHS) {
						if (random.nextInt(3) > 0) {
							files.put(path, modpackId + context);
						}
					}
					if (files.isEmpty()) files.put(PATHS.get(0), modpackId + context);
					for (ClientScenario client : List.of(trimmed, whole)) install(client, modpackId, files);
				} else if (operation < 8) {
					String path = PATHS.get(random.nextInt(PATHS.size()));
					for (ClientScenario client : List.of(trimmed, whole)) client.write(path, "player " + context);
				} else if (operation < 11) {
					String mod = OWN_MODS.get(random.nextInt(OWN_MODS.size()));
					boolean delete = whole.exists(mod) && random.nextBoolean();
					for (ClientScenario client : List.of(trimmed, whole)) {
						if (delete) client.delete(mod);
						else client.write(mod, "own " + context);
						StateHistory.recordModsFolder(client.storage);
					}
				} else if (operation < 13) {
					if (whole.storage.activePointer() != null) {
						boolean remove = random.nextBoolean();
						for (ClientScenario client : List.of(trimmed, whole)) {
							if (remove) client.remove();
							else client.deactivate();
						}
					}
				} else if (!ClientStateJournal.open(trimmed.storage).entries().isEmpty()) {
					List<ClientStateJournal.Snapshot> kept = ClientStateJournal.open(trimmed.storage).entries();
					long seq = kept.get(random.nextInt(kept.size())).seq();
					for (ClientScenario client : List.of(trimmed, whole)) StateHistory.checkout(client.storage, seq);
					restored++;
				}
				if (random.nextInt(3) == 0 && !ClientStateJournal.open(trimmed.storage).entries().isEmpty()) {
					pruned += trim(trimmed.storage, random, context);
				}
				assertEquals(whole.tree(), trimmed.tree(), context);
			}
			if (whole.storage.activePointer() != null) {
				whole.remove();
				trimmed.remove();
			}
			assertEquals(whole.tree(), trimmed.tree(), "seed " + seed + " after the last removal");
		}
		assertTrue(pruned > SEEDS, "the schedules have to auto-prune");
		assertTrue(restored > SEEDS, "the schedules have to go back");
	}

	private static void install(ClientScenario client, String modpackId, Map<String, String> files) throws Exception {
		SelectedModpackTarget parent = client.target(modpackId);
		client.apply(parent == null ? client.pack(modpackId, files) : client.next(parent, files));
	}

	/** Trims one way or the other and returns how many snapshots an auto-prune forgot. */
	private static int trim(ClientStorage storage, SplittableRandom random, String context) throws Exception {
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		Set<Long> expected = new HashSet<>();
		int pruned = 0;
		if (random.nextInt(4) == 0) {
			long announced = StateHistory.cleanUpBytes(storage);
			assertEquals(announced, StateHistory.cleanUp(storage).deletedBytes(), context);
			assertEquals(0, StateHistory.cleanUpBytes(storage), context);
			expected.add(entries.get(entries.size() - 1).seq());
		} else {
			// The last state of each installed pack, and the last one without a pack, stay however old they are.
			Map<String, Long> newest = new HashMap<>();
			for (ClientStateJournal.Snapshot entry : entries) {
				newest.put(entry.tree().identity().activeModpackId(), entry.seq());
			}
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			for (Map.Entry<String, Long> last : newest.entrySet()) {
				if (last.getKey().isEmpty() || generations.hasLocalState(last.getKey())) expected.add(last.getValue());
			}
			pruned = StateHistory.autoPrune(storage, Duration.ZERO, Instant.now().plusSeconds(1)).prunedSnapshots();
		}
		List<StateHistory.SnapshotView> views = StateHistory.views(storage);
		Map<Long, String> trees = new HashMap<>();
		for (ClientStateJournal.Snapshot entry : entries) trees.put(entry.seq(), entry.treeSha1());
		for (StateHistory.SnapshotView view : views) {
			expected.remove(view.snapshot().seq());
			assertEquals(trees.get(view.snapshot().seq()), view.snapshot().treeSha1(), context);
			assertEquals(0, view.missingObjects(), context);
		}
		assertEquals(Set.of(), expected, context);
		return pruned;
	}
}
