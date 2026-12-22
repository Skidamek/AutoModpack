package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.StateHistory;

/**
 * Forgetting history costs the player only the history. Two instances live the same random life of installs, updates,
 * switches, removals and the player's own edits, and only one of them ever trims: their game files stay the same to the
 * end, every snapshot that stays can still be restored, and Clean up frees exactly what it announced.
 */
class HistoryTrimPropertyTest {
	private static final int SEEDS = 24;
	private static final int STEPS = 14;
	private static final List<String> PATHS = List.of("config/a.txt", "config/b.txt", "config/c.txt");
	private static final List<String> PACKS = List.of("packaa1", "packbb1");

	@TempDir
	Path temporaryDirectory;

	@Test
	void trimmingNeverChangesWhatTheGameEndsUpWith() throws Exception {
		int trims = 0;
		for (int seed = 0; seed < SEEDS; seed++) {
			SplittableRandom random = new SplittableRandom(seed);
			ClientScenario trimmed = ClientScenario.open(temporaryDirectory.resolve("trimmed-" + seed));
			ClientScenario whole = ClientScenario.open(temporaryDirectory.resolve("whole-" + seed));
			for (int step = 0; step < STEPS; step++) {
				String context = "seed " + seed + " step " + step;
				int operation = random.nextInt(10);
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
				} else if (whole.storage.activePointer() != null) {
					boolean remove = random.nextBoolean();
					for (ClientScenario client : List.of(trimmed, whole)) {
						if (remove) client.remove();
						else client.deactivate();
					}
				}
				if (random.nextBoolean() && !ClientStateJournal.open(trimmed.storage).entries().isEmpty()) {
					trim(trimmed.storage, random, context);
					trims++;
				}
				assertEquals(whole.tree(), trimmed.tree(), context);
			}
			if (whole.storage.activePointer() != null) {
				whole.remove();
				trimmed.remove();
			}
			assertEquals(whole.tree(), trimmed.tree(), "seed " + seed + " after the last removal");
		}
		assertTrue(trims > SEEDS, "the schedules have to trim");
	}

	private static void install(ClientScenario client, String modpackId, Map<String, String> files) throws Exception {
		SelectedModpackTarget parent = client.target(modpackId);
		client.apply(parent == null ? client.pack(modpackId, files) : client.next(parent, files));
	}

	private static void trim(ClientStorage storage, SplittableRandom random, String context) throws Exception {
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		int kept;
		int way = random.nextInt(3);
		if (way == 0) {
			long announced = StateHistory.cleanUpBytes(storage);
			assertEquals(announced, StateHistory.cleanUp(storage).deletedBytes(), context);
			assertEquals(0, StateHistory.cleanUpBytes(storage), context);
			kept = 1;
		} else if (way == 1) {
			int first = random.nextInt(entries.size());
			StateHistory.forgetOlderThan(storage, entries.get(first).seq());
			kept = entries.size() - first;
		} else {
			kept = entries.size()
					- StateHistory.autoPrune(storage, Duration.ZERO, Instant.now().plusSeconds(1)).prunedSnapshots();
		}
		List<StateHistory.SnapshotView> views = StateHistory.views(storage);
		assertEquals(kept, views.size(), context);
		for (int index = 0; index < kept; index++) {
			ClientStateJournal.Snapshot before = entries.get(entries.size() - kept + index);
			assertEquals(before.treeSha1(), views.get(index).snapshot().treeSha1(), context);
			assertEquals(0, views.get(index).missingObjects(), context);
		}
	}
}
