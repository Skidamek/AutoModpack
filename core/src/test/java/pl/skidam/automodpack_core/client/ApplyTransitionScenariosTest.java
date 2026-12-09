package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.F;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.G;
import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.files;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;

/**
 * Whole histories of packs, switches, updates, removals and deactivations: after every action the game directory holds
 * exactly what the active pack, the player's own files and the player's edits say, never what an earlier pack left behind.
 */
class ApplyTransitionScenariosTest {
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

	private enum Kind {
		PACK, NEXT, NEXT_OF, SWITCH, BACK_TO, WRITE, DELETE, REMOVE, DEACTIVATE
	}

	private record Step(
			Kind kind,
			String id,
			Map<String, String> files,
			Set<String> editable,
			String path,
			String content) {}

	private record Row(String name, List<Step> steps, Map<String, String> expected) {}

	private static Step pack(String id, Map<String, String> files, String... editable) {
		return new Step(Kind.PACK, id, files, Set.of(editable), null, null);
	}

	private static Step next(Map<String, String> files, String... editable) {
		return new Step(Kind.NEXT, null, files, Set.of(editable), null, null);
	}

	/** The next generation of pack {@code id}, applied from wherever the client is now. */
	private static Step nextOf(String id, Map<String, String> files, String... editable) {
		return new Step(Kind.NEXT_OF, id, files, Set.of(editable), null, null);
	}

	/** Applies again the generation the {@code nth} (0-based) pack or update step installed: a rollback or roll-forward. */
	private static Step backTo(int nth) {
		return new Step(Kind.BACK_TO, String.valueOf(nth), Map.of(), Set.of(), null, null);
	}

	private static Step switchTo(String id) {
		return new Step(Kind.SWITCH, id, Map.of(), Set.of(), null, null);
	}

	private static Step write(String path, String content) {
		return new Step(Kind.WRITE, null, Map.of(), Set.of(), path, content);
	}

	private static Step delete(String path) {
		return new Step(Kind.DELETE, null, Map.of(), Set.of(), path, null);
	}

	private static Step remove() {
		return new Step(Kind.REMOVE, null, Map.of(), Set.of(), null, null);
	}

	private static Step deactivate() {
		return new Step(Kind.DEACTIVATE, null, Map.of(), Set.of(), null, null);
	}

	private static Row row(String name, List<Step> steps, Map<String, String> expected) {
		return new Row(name, steps, expected);
	}

	static Stream<Row> rows() {
		return Stream.of(
				row(
						"a file two earlier packs shipped is gone after switching to a third",
						List.of(
								pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")),
								pack("packcc1", files(G, "g"))),
						files(G, "g")),
				row(
						"removing the second pack leaves no file of the first",
						List.of(pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")), remove()), files()),
				row(
						"the player's original comes back after two packs held the path",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")),
								pack("packcc1", files(G, "g"))),
						files(F, "player", G, "g")),
				row(
						"a file the player made after removing a pack comes back when the reinstalled pack lets go",
						List.of(
								pack("packaa1", files(G, "g")), remove(), write(F, "player"),
								next(files(G, "g", F, "a")), remove()),
						files(F, "player")),
				row(
						"the player's original comes back when the only pack lets go",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(G, "g"))),
						files(F, "player", G, "g")),
				row(
						"an updated pack does not restore its own older bytes",
						List.of(pack("packaa1", files(F, "a1")), next(files(F, "a2")), pack("packbb1", files(G, "g"))),
						files(G, "g")),
				row(
						"an edited editable file leaves with its pack and comes back with it",
						List.of(
								pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(G, "g")),
								switchTo("packaa1")),
						files(E, "edited")),
				row(
						"an edited editable file gives way to the next pack's immutable version and comes back",
						List.of(
								pack("packaa1", files(E, "a"), E), write(E, "edited"), pack("packbb1", files(E, "b")),
								switchTo("packaa1")),
						files(E, "edited")),
				row(
						"edits of the same path stay with their pack",
						List.of(
								pack("packaa1", files(E, "a"), E), write(E, "edited-in-a"),
								pack("packbb1", files(E, "b"), E), write(E, "edited-in-b"), switchTo("packaa1"),
								switchTo("packbb1")),
						files(E, "edited-in-b")),
				row(
						"removal discards edits to the pack's editable copy",
						List.of(pack("packaa1", files(E, "a", F, "a"), E), write(E, "edited"), remove()), files()),
				row(
						"removal restores the player's original over any edits",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"), remove()),
						files(E, "player")),
				row(
						"the player's original survives remove, reinstall, update and remove",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), remove(),
								pack("packaa1", files(F, "a")), next(files(F, "a2")), next(files(F, "a3", G, "g")),
								remove()),
						files(F, "player")),
				row(
						"the player's original survives switching through a pack that drops it and back",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(G, "g")),
								write(F, "player2"), switchTo("packaa1"), remove()),
						files(F, "player2")),
				row(
						"a deleted editable file stays deleted across an unrelated update",
						List.of(pack("packaa1", files(E, "a", F, "f1"), E), delete(E), next(files(E, "a", F, "f2"), E)),
						files(F, "f2")),
				row(
						"a drifted pack file is brought back in sync",
						List.of(pack("packaa1", files(F, "a")), write(F, "drift"), next(files(F, "a", G, "g"))),
						files(F, "a", G, "g")),
				row(
						"an unrelated player file survives everything",
						List.of(
								write("config/mine.toml", "mine"), pack("packaa1", files(F, "a")),
								pack("packbb1", files(G, "g")), remove()),
						files("config/mine.toml", "mine")),
				row(
						"the player's original comes back when the pack is removed",
						List.of(write(F, "player"), pack("packaa1", files(F, "a")), remove()), files(F, "player")),
				row(
						"identical bytes two packs shipped are gone after switching to a third",
						List.of(
								pack("packaa1", files(F, "same")), pack("packbb1", files(F, "same")),
								pack("packcc1", files(G, "g"))),
						files(G, "g")),
				row(
						"an editable file turned immutable gets the pack version",
						List.of(pack("packaa1", files(E, "a"), E), write(E, "edited"), next(files(E, "a"))),
						files(E, "a")),
				row(
						"an immutable file turned editable keeps later edits",
						List.of(
								pack("packaa1", files(E, "a")), next(files(E, "a"), E), write(E, "edited"),
								next(files(E, "a", G, "g"), E)),
						files(E, "edited", G, "g")),
				row(
						"a removal of an editable file stays with its pack",
						List.of(
								pack("packaa1", files(E, "a"), E), delete(E), pack("packbb1", files(E, "b"), E),
								switchTo("packaa1")),
						files()),
				row(
						"edits after a server replacement are kept",
						List.of(
								pack("packaa1", files(E, "a1"), E), write(E, "edit-1"), next(files(E, "a2"), E),
								write(E, "edit-2"), next(files(E, "a2", G, "g"), E)),
						files(E, "edit-2", G, "g")),
				row(
						"an update dropping an edited editable file deletes it",
						List.of(pack("packaa1", files(E, "a", F, "f"), E), write(E, "edited"), next(files(F, "f"))),
						files(F, "f")),
				row(
						"an update dropping a path does not give the player's file back now or on removal",
						List.of(
								write(E, "player e"), write(F, "player f"),
								pack("packaa1", files(E, "a", F, "f", G, "g"), E), write(E, "edited"),
								next(files(G, "g")), remove()),
						files()),
				row(
						"a path the pack dropped and ships again leaves nothing on removal",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a", G, "g"), E), next(files(G, "g")),
								next(files(E, "a3", G, "g"), E), remove()),
						files()),
				row(
						"a moved pack file leaves its old path",
						List.of(pack("packaa1", files(F, "f")), next(files("config/sub/shared.toml", "f"))),
						files("config/sub/shared.toml", "f")),
				row(
						"switching away from an edited editable file gives the player's own file back",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"),
								pack("packbb1", files(G, "g"))),
						files(E, "player", G, "g")),
				row(
						"first install over a player's editable file takes the pack version and removal restores the player's",
						List.of(write(E, "player"), pack("packaa1", files(E, "a"), E), remove()), files(E, "player")),
				row(
						"the player's editable file comes back after switching to another editable pack and removing it",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a"), E),
								pack("packbb1", files(E, "b"), E), remove()),
						files(E, "player")),
				row(
						"the player's editable file comes back after switching away and back and removing",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a"), E),
								pack("packbb1", files(E, "b"), E), switchTo("packaa1"), remove()),
						files(E, "player")),
				row(
						"the player's editable file comes back when switching to a pack without it and stays through its removal",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a"), E), pack("packbb1", files(G, "g")),
								remove()),
						files(E, "player")),
				row(
						"the player's editable file comes back after several updates of the pack",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a1"), E), next(files(E, "a2"), E),
								next(files(E, "a3", G, "g"), E), remove()),
						files(E, "player")),
				row(
						"removal after switches restores the player's file over edits made in the pack",
						List.of(
								write(E, "player"), pack("packaa1", files(E, "a"), E), write(E, "edited"),
								pack("packbb1", files(E, "b"), E), switchTo("packaa1"), remove()),
						files(E, "player")),
				row(
						"edits made while deactivated come back when the pack is deactivated again",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), write(F, "edited"),
								switchTo("packaa1"), deactivate()),
						files(F, "edited")),
				row(
						"the player's original comes back after switching away and back then removing",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), pack("packbb1", files(F, "b")),
								switchTo("packaa1"), remove()),
						files(F, "player")),
				row(
						"edits made while unmanaged come back after a switch and removal",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), write(F, "edited"),
								pack("packbb1", files(G, "g")), pack("packcc1", files(F, "c")), remove()),
						files(F, "edited")),
				row(
						"an original the player deleted while deactivated stays gone",
						List.of(
								write(F, "player"), pack("packaa1", files(F, "a")), deactivate(), delete(F),
								switchTo("packaa1"), deactivate()),
						files()),
				row(
						"a file only the pack had is gone on deactivation",
						List.of(pack("packaa1", files(F, "a")), deactivate()), files()),

				// ---- an edit answers exactly the server version it was made against ----
				row(
						"an edit of a pack switched away from gives way when that pack changes the file",
						List.of(
								pack("packaa1", files(E, "a1"), E), write(E, "edited"), pack("packbb1", files(G, "g")),
								nextOf("packaa1", files(E, "a2"), E)),
						files(E, "a2")),
				row(
						"a removal in a pack switched away from gives way when that pack changes the file",
						List.of(
								pack("packaa1", files(E, "a1", G, "g"), E), delete(E), pack("packbb1", files(G, "g")),
								nextOf("packaa1", files(E, "a2", G, "g"), E)),
						files(E, "a2", G, "g")),
				row(
						"an edit of a path the pack dropped does not come back over the version it ships again",
						List.of(
								pack("packaa1", files(E, "a1", G, "g"), E), write(E, "edited"),
								pack("packbb1", files(G, "gb")), nextOf("packaa1", files(G, "g")),
								nextOf("packaa1", files(E, "a3", G, "g"), E)),
						files(E, "a3", G, "g")),
				row(
						"an edit comes back when the pack ships the version it was made against again",
						List.of(
								pack("packaa1", files(E, "a1"), E), write(E, "edited"), next(files(E, "a2"), E),
								next(files(E, "a1"), E)),
						files(E, "edited")),
				row(
						"an edit of a path the pack dropped comes back when it ships that version again",
						List.of(
								pack("packaa1", files(E, "a1", G, "g"), E), write(E, "edited"), next(files(G, "g")),
								next(files(E, "a1", G, "g"), E)),
						files(E, "edited", G, "g")),
				row(
						"a rollback brings back the edit of the older version",
						List.of(
								pack("packaa1", files(E, "a1"), E), write(E, "edit-on-1"), next(files(E, "a2"), E),
								write(E, "edit-on-2"), backTo(0)),
						files(E, "edit-on-1")),
				row(
						"rolling forward again brings back the edit of the newer version",
						List.of(
								pack("packaa1", files(E, "a1"), E), write(E, "edit-on-1"), next(files(E, "a2"), E),
								write(E, "edit-on-2"), backTo(0), backTo(1)),
						files(E, "edit-on-2")),
				row(
						"a pack's edit never answers another pack shipping the same bytes",
						List.of(
								pack("packaa1", files(E, "same"), E), write(E, "edited"),
								pack("packbb1", files(E, "same"), E)),
						files(E, "same")),
				row(
						"a removed pack's edit comes back when it is installed again",
						List.of(
								pack("packaa1", files(E, "a", G, "g"), E), write(E, "edited"), remove(),
								pack("packaa1", files(E, "a", G, "g"), E)),
						files(E, "edited", G, "g")),
				row(
						"a deactivated pack's edit comes back on reactivation over what the player wrote meanwhile",
						List.of(
								pack("packaa1", files(E, "a", G, "g"), E), write(E, "edited"), deactivate(),
								write(E, "player"), switchTo("packaa1")),
						files(E, "edited", G, "g")));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("rows")
	void transition(Row row) throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget last = null;
		List<SelectedModpackTarget> generations = new ArrayList<>();
		for (Step step : row.steps()) {
			switch (step.kind()) {
				case PACK -> {
					last = client.apply(client.pack(step.id(), step.files(), step.editable().toArray(String[]::new)));
					generations.add(last);
				}
				case NEXT -> {
					last = client.apply(client.next(last, step.files(), step.editable()));
					generations.add(last);
				}
				case NEXT_OF -> {
					last = client.apply(client.next(client.target(step.id()), step.files(), step.editable()));
					generations.add(last);
				}
				case BACK_TO -> last = client.apply(generations.get(Integer.parseInt(step.id())));
				case SWITCH -> last = client.apply(client.target(step.id()));
				case WRITE -> client.write(step.path(), step.content());
				case DELETE -> client.delete(step.path());
				case REMOVE -> client.remove();
				case DEACTIVATE -> client.deactivate();
			}
		}
		assertEquals(row.expected(), client.tree(), row.name());
	}
}
