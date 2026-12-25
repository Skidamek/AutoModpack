package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.FreeableFile;
import pl.skidam.automodpack_core.update.StateRecorder;
import pl.skidam.automodpack_core.update.StorageCleanUp;
import pl.skidam.automodpack_core.update.StorageCleanUp.CleanUpChoice;
import pl.skidam.automodpack_core.update.Timeline;

/**
 * Forgetting history costs the player only the history. Two instances live the same random life of installs, updates,
 * switches, removals, restores and the player's own edits, and only one of them ever trims: their game files stay the same to the
 * end, every snapshot that stays can still be restored, Clean up frees exactly what it announced and takes no snapshot,
 * and Forget older takes exactly the rows below the picked one and moves none.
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
		int forgotten = 0;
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
						StateRecorder.recordModsFolder(client.storage);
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
					for (ClientScenario client : List.of(trimmed, whole)) client.restore(seq);
					restored++;
				}
				if (random.nextInt(3) == 0 && !ClientStateJournal.open(trimmed.storage).entries().isEmpty()) {
					switch (random.nextInt(4)) {
						case 0 -> cleanUp(trimmed.storage, context);
						case 1 -> forgotten += forgetOlder(trimmed.storage, random, context);
						default -> pruned += autoPrune(trimmed.storage, context);
					}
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
		assertTrue(forgotten > SEEDS, "the schedules have to forget rows");
	}

	private static void install(ClientScenario client, String modpackId, Map<String, String> files) throws Exception {
		SelectedModpackTarget parent = client.target(modpackId);
		client.apply(parent == null ? client.pack(modpackId, files) : client.next(parent, files));
	}

	private static void cleanUp(ClientStorage storage, String context) throws Exception {
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		long announced = StorageCleanUp.cleanUpBytes(storage, CleanUpChoice.ONLY_UNNEEDED);
		List<FreeableFile> files = StorageCleanUp.cleanUpFiles(storage, CleanUpChoice.ONLY_UNNEEDED);
		assertEquals(announced, StorageCleanUp.cleanUp(storage, CleanUpChoice.ONLY_UNNEEDED).deletedBytes(), context);
		assertDeleted(storage, files, announced, context);
		assertEquals(0, StorageCleanUp.cleanUpBytes(storage, CleanUpChoice.ONLY_UNNEEDED), context);
		assertEquals(seqs(entries), assertUntouched(storage, entries, context), context);
	}

	/** The list a player sees before confirming is exactly what goes, each file under a path of its own. */
	private static void assertDeleted(ClientStorage storage, List<FreeableFile> files, long bytes, String context) {
		assertEquals(bytes, files.stream().mapToLong(FreeableFile::size).sum(), context);
		assertEquals(files.size(), FreeableFile.byOwnPath(files).size(), context);
		for (FreeableFile file : files) {
			assertFalse(Files.exists(storage.objectFile(file.sha1())), context + " kept " + file);
			assertFalse(file.path().startsWith("unknown/"), context + " could not name " + file);
		}
	}

	/** Forgets below a random row and returns how many rows went. */
	private static int forgetOlder(ClientStorage storage, SplittableRandom random, String context) throws Exception {
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		List<Timeline.TimelineState> before = Timeline.states(Timeline.views(storage));
		int picked = random.nextInt(before.size());
		List<Set<Long>> expected = new ArrayList<>();
		for (int row = 0; row < before.size(); row++) {
			Timeline.TimelineState state = before.get(row);
			boolean here = state.latest().restorability() == Timeline.Restorability.CURRENT;
			boolean newest = state.latest().snapshot().seq() == entries.get(entries.size() - 1).seq();
			if (row <= picked || here || newest) expected.add(seqs(state));
		}
		long seq = before.get(picked).origin().snapshot().seq();
		long announced = StorageCleanUp.cleanUpBytes(storage, new CleanUpChoice(seq, Set.of()));
		List<FreeableFile> files = StorageCleanUp.cleanUpFiles(storage, new CleanUpChoice(seq, Set.of()));
		assertEquals(
				announced, StorageCleanUp.cleanUp(storage, new CleanUpChoice(seq, Set.of())).deletedBytes(), context);
		assertDeleted(storage, files, announced, context);
		assertUntouched(storage, entries, context);
		List<Timeline.TimelineState> after = Timeline.states(Timeline.views(storage));
		assertEquals(expected, after.stream().map(HistoryTrimPropertyTest::seqs).toList(), context);
		return before.size() - after.size();
	}

	/** Prunes everything old enough and returns how many snapshots went. */
	private static int autoPrune(ClientStorage storage, String context) throws Exception {
		List<ClientStateJournal.Snapshot> entries = ClientStateJournal.open(storage).entries();
		// The last state of each installed pack, and the last one without a pack, stay however old they are.
		Map<String, Long> newest = new HashMap<>();
		for (ClientStateJournal.Snapshot entry : entries) {
			newest.put(entry.tree().identity().activeModpackId(), entry.seq());
		}
		ClientGenerationStore generations = new ClientGenerationStore(storage);
		for (String modpackId : Set.copyOf(newest.keySet())) {
			if (!modpackId.isEmpty() && !generations.hasLocalState(modpackId)) newest.remove(modpackId);
		}
		int pruned = StorageCleanUp.autoPrune(storage, Duration.ZERO, Instant.now().plusSeconds(1)).prunedSnapshots();
		assertTrue(assertUntouched(storage, entries, context).containsAll(newest.values()), context);
		return pruned;
	}

	/** Every snapshot that stayed holds what it held and can be restored; returns their numbers. */
	private static Set<Long> assertUntouched(
			ClientStorage storage,
			List<ClientStateJournal.Snapshot> before,
			String context) throws Exception {
		Map<Long, String> trees = new HashMap<>();
		for (ClientStateJournal.Snapshot entry : before) trees.put(entry.seq(), entry.treeSha1());
		List<Timeline.SnapshotView> views = Timeline.views(storage);
		for (Timeline.SnapshotView view : views) {
			assertEquals(trees.get(view.snapshot().seq()), view.snapshot().treeSha1(), context);
			assertEquals(0, view.missingObjects(), context);
		}
		return seqs(views.stream().map(Timeline.SnapshotView::snapshot).toList());
	}

	private static Set<Long> seqs(Timeline.TimelineState state) {
		return seqs(state.views().stream().map(Timeline.SnapshotView::snapshot).toList());
	}

	private static Set<Long> seqs(List<ClientStateJournal.Snapshot> snapshots) {
		return snapshots.stream().map(ClientStateJournal.Snapshot::seq).collect(Collectors.toSet());
	}
}
