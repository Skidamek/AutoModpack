package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.update.StateHistory.CleanUpChoice;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/**
 * Changes stack. Two players make the same random changes, and one of them restarts the game after every change while the
 * other keeps playing with random files in use. Once the second one restarts too, both have the same files, the same
 * pack, the same choices and the same timeline.
 */
class ChangeStackingPropertyTest {
	private static final int SEEDS = 40;
	private static final int STEPS = 7;
	private static final String FIRST = "aaaaaaa";
	private static final String SECOND = "bbbbbbb";
	private static final String OPTIONS = "options.txt";
	private static final String SOUNDS = "config/sounds.properties";
	/** A pack file no game holds, so a player can damage it at any time. */
	private static final String LOOSE = "config/loose.toml";
	private static final List<String> SHIPPED = List.of(
			"config/a.toml", "config/shared.toml", "config/editable.toml", "mods/shared.jar", "mods/a.jar",
			"mods/b.jar");
	private static final List<String> HOLDABLE = Stream.concat(SHIPPED.stream(), Stream.of(OPTIONS, SOUNDS)).toList();
	private static final List<String> OWN = List.of("config/own.toml", "mods/own.jar", OPTIONS);

	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	@Test
	void stackedChangesEndLikeTheSameChangesWithARestartAfterEach() throws Exception {
		int waited = 0;
		for (int seed = 0; seed < SEEDS; seed++) waited += changesThatWaited(seed);
		assertTrue(waited > SEEDS, "changes waited for held files: " + waited);
	}

	/** Plays one history and compares both players at the end of it. */
	private int changesThatWaited(int seed) throws Exception {
		int waited = 0;
		SplittableRandom random = new SplittableRandom(seed);
		Player restarting = new Player(temporaryDirectory.resolve("restarting-" + seed));
		Player playing = new Player(temporaryDirectory.resolve("playing-" + seed));
		List<Player> both = List.of(restarting, playing);
		Set<String> held = new HashSet<>();
		for (String path : HOLDABLE) {
			if (random.nextBoolean()) held.add(path);
		}
		StringBuilder steps = new StringBuilder("seed " + seed + ", held " + held + ": install");
		for (Player player : both) {
			player.game.write("config/own.toml", "own").write("config/shared.toml", "player");
			player.game.write(OPTIONS, "fov:0.5\nlang:en\n").write("mods/shared.jar", "player");
		}
		for (int step = 0; step < STEPS; step++) {
			Change change = step == 0 ? update(FIRST, random, step) : change(random, step, restarting, playing);
			if (change == null) continue;
			steps.append(", ").append(change.name());
			restarting.game.playing(path -> false);
			playing.game.playing(path -> held.contains(playing.game.logical(path)));
			String expected = attempt(change, restarting);
			assertEquals(expected, attempt(change, playing), steps.toString());
			if (Files.exists(playing.game.storage.transactionFile())) waited++;
			restarting.game.restart();
			assertEquals(
					ExistingMods.scan(restarting.game.storage), ExistingMods.scan(playing.game.storage),
					"the player's own mods already look finished: " + steps);
			if (random.nextInt(6) == 0) {
				steps.append(", restart");
				playing.game.restart();
			}
		}
		playing.game.restart();
		assertEquals(restarting.state(), playing.state(), steps.toString());
		assertEquals(restarting.timeline(), playing.timeline(), steps.toString());
		return waited;
	}

	private interface Step {
		void on(Player player) throws Exception;
	}

	private record Change(String name, Step step) {}

	private static String attempt(Change change, Player player) throws Exception {
		try {
			change.step().on(player);
			return "done";
		} catch (IOException refused) {
			// Only the restore of one file may say no, and then it says so with or without a restart.
			if (!change.name().startsWith("restore ")) throw refused;
			return "refused: " + refused.getMessage().replace(player.game.storage.gameDirectory().toString(), "");
		}
	}

	private static Change change(SplittableRandom random, int step, Player restarting, Player playing)
			throws Exception {
		int pick = random.nextInt(15);
		boolean installed = restarting.game.storage.activePointer() != null;
		if (pick < 5) return update(random.nextInt(3) == 0 ? SECOND : FIRST, random, step);
		if (pick < 8) {
			int point = random.nextInt(restarting.points().size());
			return new Change("back to point " + point, player -> {
				long seq = player.points().get(point).seq();
				player.game.restore(seq);
				assertTrue(player.isAt(seq), "going back to the same point again has nothing left to change");
			});
		}
		if (pick == 8) {
			boolean remove = random.nextBoolean();
			if (!installed) return null;
			return new Change(remove ? "remove" : "deactivate", player -> {
				if (remove) player.game.remove();
				else player.game.deactivate();
			});
		}
		if (pick == 9) {
			int point = random.nextInt(restarting.points().size());
			List<String> kept = restarting.points()
					.get(point)
					.tree()
					.instanceFiles()
					.stream()
					.filter(file -> file.root() == Root.GAME_DIR)
					.map(TrackedFile::path)
					.toList();
			if (kept.isEmpty()) return null;
			String path = kept.get(random.nextInt(kept.size()));
			return new Change(
					"restore " + path + " from point " + point,
					player -> player.game.restoreFile(player.points().get(point).seq(), path));
		}
		if (pick == 10) {
			if (!installed) return null;
			boolean damage = restarting.game.exists(LOOSE) && random.nextBoolean();
			// A copy a waiting change still writes needs no repair, so only a finished one can be damaged.
			boolean damageCopy = random.nextBoolean() && !Files.exists(playing.game.storage.transactionFile());
			return new Change("repair, damaged " + damage + ", pack's copy damaged " + damageCopy, player -> {
				if (damage) player.game.write(LOOSE, "damaged");
				if (damageCopy) player.damagePackCopy();
				player.game.repair();
			});
		}
		if (pick == 14) {
			if (!installed || !restarting.game.exists(LOOSE)) return null;
			return new Change("changed pack file put back", player -> {
				player.game.write(LOOSE, "damaged").putBackDrift();
				assertNotEquals("damaged", player.game.read(LOOSE));
			});
		}
		if (pick == 11) {
			return new Change(
					"clean up", player -> StateHistory.cleanUp(player.game.storage, CleanUpChoice.ONLY_UNNEEDED));
		}
		String path = OWN.get(random.nextInt(OWN.size()));
		// The player edits what they see, so both must see the same file.
		String seen = restarting.game.read(path);
		if (!Objects.equals(seen, playing.game.read(path))) return null;
		String edited = path.equals(OPTIONS) && seen != null ? seen.replaceAll("fov:[^\n]*", "fov:" + step)
				: "player " + step;
		return new Change("edit " + path, player -> player.game.write(path, edited));
	}

	/** The next version of a pack, with a random part of its files changed, added or dropped. */
	private static Change update(String modpackId, SplittableRandom random, int step) {
		Map<String, String> files = new TreeMap<>();
		files.put(LOOSE, modpackId + step);
		for (String path : SHIPPED) {
			int version = random.nextInt(4);
			if (version > 0) files.put(path, modpackId + " " + version);
		}
		if (random.nextBoolean()) files.put(OPTIONS, "lang:" + modpackId + random.nextInt(2) + "\n");
		if (random.nextBoolean()) files.put(SOUNDS, "volume=" + random.nextInt(3) + "\n");
		return new Change("update " + modpackId + " " + files, player -> player.update(modpackId, files));
	}

	private static final class Player {
		private final ClientScenario game;

		private Player(Path root) throws Exception {
			game = ClientScenario.open(root);
		}

		private void update(String modpackId, Map<String, String> files) throws Exception {
			SelectedModpackTarget parent = game.target(modpackId);
			game.apply(
					TestPacks.generation(
							game.storage, modpackId, "", "", "", files, Set.of("config/editable.toml"),
							Set.of(OPTIONS, SOUNDS), parent,
							parent == null ? TestPacks.CREATED : parent.document().createdAt().plusSeconds(1), null));
		}

		/** Replaces one file of the active pack. It can be a link to the stored file, which must stay whole. */
		private void damagePackCopy() throws IOException {
			Path copy = game.storage.activePath(LOOSE);
			ImmutableFiles.deleteIfExists(copy);
			Files.createDirectories(copy.getParent());
			Files.writeString(copy, "damaged");
		}

		/** Every timeline point a change made. The others record what the player did in between, whenever a launch or a change looks. */
		private List<Snapshot> points() throws IOException {
			return ClientStateJournal.open(game.storage)
					.entries()
					.stream()
					.filter(snapshot -> snapshot.kind() != Kind.LIVE)
					.toList();
		}

		private boolean isAt(long seq) throws IOException {
			return StateHistory.views(game.storage)
					.stream()
					.anyMatch(view -> view.snapshot().seq() == seq && view.restoreDiff().isEmpty());
		}

		private List<String> timeline() throws IOException {
			return points().stream()
					.map(
							point -> point.kind() + " " + point.modpackId() + " " + point.tree().identity() + " "
									+ point.tree().instanceFiles() + " " + point.merges())
					.toList();
		}

		private Map<String, String> state() throws Exception {
			Map<String, String> state = game.tree();
			Path active = game.storage.activeDirectory();
			if (Files.isDirectory(active)) {
				try (Stream<Path> walk = Files.walk(active)) {
					for (Path file : walk.filter(Files::isRegularFile).toList()) {
						state.put("active/" + active.relativize(file), Files.readString(file));
					}
				}
			}
			state.put("pointer", String.valueOf(game.storage.activePointer()));
			state.put("merged", String.valueOf(game.storage.mergeReceipts()));
			for (String modpackId : List.of(FIRST, SECOND)) {
				state.put("choices of " + modpackId, String.valueOf(game.storage.selections().get(modpackId)));
				state.put("edits of " + modpackId, game.storage.overlayDigest(modpackId));
			}
			return state;
		}
	}
}
