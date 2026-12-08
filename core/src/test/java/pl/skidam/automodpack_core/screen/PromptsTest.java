package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;

class PromptsTest {

	@Test
	void aPreservedOnlyRestartStillOffersTheKeptFilesTimeline() {
		Changelogs changelogs = new Changelogs();
		changelogs.replaceWith(ChangeSet.of(List.of(kept("config/kept.toml"))));

		Prompt restart = Prompts.restart(UpdateType.UPDATE, changelogs);

		assertTrue(hasAnswer(restart, Prompts.TIMELINE), "preserved files must stay reachable from the restart prompt");
		assertFalse(hasAnswer(restart, Prompts.CHANGELOG), "preserved-only updates have no changelog worth opening");
	}

	@Test
	void aChangedUpdateKeepsBothTheChangelogAndTheKeptFilesTimeline() {
		Changelogs changelogs = new Changelogs();
		changelogs
				.replaceWith(
						ChangeSet
								.of(
										List.of(
												new ChangeSet.Change(
														"mods/changed.jar", ChangeSet.Kind.MODIFIED,
														List.of(occurrence("mods/changed.jar"))),
												kept("config/kept.toml"))));

		Prompt restart = Prompts.restart(UpdateType.UPDATE, changelogs);

		assertTrue(hasAnswer(restart, Prompts.CHANGELOG), "a content change still opens the changelog");
		assertTrue(hasAnswer(restart, Prompts.TIMELINE), "kept files stay reachable beside the changelog");
	}

	private static boolean hasAnswer(Prompt prompt, String answer) {
		return prompt.rows()
				.stream()
				.flatMap(row -> row.actions().stream())
				.anyMatch(action -> answer.equals(action.answer()));
	}

	private static ChangeSet.Change kept(String path) {
		return new ChangeSet.Change(path, ChangeSet.Kind.PRESERVED, List.of(occurrence(path)));
	}

	private static ChangeSet.Occurrence occurrence(String path) {
		return new ChangeSet.Occurrence("generation", path, 1L, null, null, null, null, List.of(), List.of());
	}
}
