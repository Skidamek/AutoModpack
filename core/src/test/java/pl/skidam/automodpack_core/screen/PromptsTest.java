package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.loader.LiveModService;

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

	@Test
	void hotwireOpeningPromptCarriesHotwireTextAndNeverAcceptsOnClose() {
		LiveModService.OpeningPrompt hotwire = new LiveModService.OpeningPrompt(
				"Before you use Hotwire", List.of("Hotwire changes mods while the game is running.", "Report crashes."),
				10, "I understand", () -> {});

		Prompt prompt = Prompts
				.hotwireOpening(hotwire.title(), hotwire.lines(), hotwire.waitSeconds(), hotwire.acceptText());

		assertEquals(Prompt.Kind.TEXT, prompt.kind());
		assertEquals("Before you use Hotwire", ((Prompt.Literal) prompt.title()).value());
		assertEquals(4, prompt.body().size(), "lead, two Hotwire lines, outcome");
		assertEquals(
				"automodpack.hotwireOpening.lead", ((Prompt.Text) prompt.body().get(0).line()).key(),
				"AutoModpack frames why Hotwire appears");
		assertEquals(
				new Prompt.Literal("Hotwire changes mods while the game is running."), prompt.body().get(1).line());
		assertEquals(new Prompt.Literal("Report crashes."), prompt.body().get(2).line());
		assertEquals("automodpack.hotwireOpening.outcome", ((Prompt.Text) prompt.body().get(3).line()).key());
		assertEquals(Prompt.Tone.MUTED, prompt.body().get(3).tone());
		assertEquals(10, prompt.enabledAfterSeconds());
		assertEquals(Prompts.CANCEL, prompt.closeAnswer(), "Esc falls back instead of accepting");
		assertTrue(hasLiteralAnswer(prompt, Prompts.HOTWIRE_ACCEPT), "I understand accepts Hotwire's prompt");
		assertTrue(hasAnswerLabelKey(prompt, Prompts.CANCEL, "automodpack.cancel"));
	}

	@Test
	void unacceptedHotwireWarningHasItsOwnRestartSummaryLine() {
		Prompt restart = Prompts.restart(UpdateType.UPDATE, new Changelogs(), LiveLoadStatus.notAccepted(), false);

		assertTrue(hasBodyKey(restart, "automodpack.restart.hotwireNotAccepted"));
		assertFalse(hasBodyKey(restart, "automodpack.restart.hotwireBlocked"));
		assertFalse(hasBodyKey(restart, "automodpack.restart.hotwireBlockedGeneric"));
	}

	@Test
	void everyCompletionOpensTheModpackListUnlessAJoinIsHeld() {
		for (UpdateType type : UpdateType.values()) {
			assertTrue(hasAnswer(Prompts.restart(type, null), Prompts.MODPACKS), type + " must open the modpack list");
		}
		LiveLoadStatus loaded = LiveLoadStatus.loaded();
		assertTrue(hasAnswer(Prompts.restart(UpdateType.UPDATE, null, loaded, false), Prompts.MODPACKS));
		assertFalse(
				hasAnswer(Prompts.restart(UpdateType.UPDATE, null, loaded, true), Prompts.MODPACKS),
				"switching packs under a held join would break it");
	}

	@Test
	void onlyAServerWithAFingerprintShowsAPinnedAddressAsTheExample() {
		Prompt server = Prompts
				.fingerprintVerification("ab".repeat(32), "ab".repeat(32), true, "play.example.com:25565");
		assertEquals(new Prompt.Literal("play.example.com#amp2=..."), server.field().placeholder());

		Prompt certificate = Prompts.fingerprintVerification("ab".repeat(32), "play.example.com:25565");
		assertEquals(
				Prompt.Text.of("automodpack.validation.fingerprint.field"), certificate.field().placeholder(),
				"a pinned address never matches a bare certificate fingerprint");
	}

	@Test
	void skippingStaysAsStrictAsBefore() {
		Prompt skip = Prompts.skipVerification("play.example.com:25565");
		assertEquals(10, skip.enabledAfterSeconds());
		assertEquals(Prompt.Match.PHRASE, skip.field().match());
		assertEquals(Prompts.BACK, skip.closeAnswer());
	}

	private static boolean hasAnswerLabelKey(Prompt prompt, String answer, String key) {
		return prompt.rows()
				.stream()
				.flatMap(row -> row.actions().stream())
				.anyMatch(
						action -> answer.equals(action.answer()) && action.label() instanceof Prompt.Text text
								&& key.equals(text.key()));
	}

	private static boolean hasBodyKey(Prompt prompt, String key) {
		return prompt.body()
				.stream()
				.anyMatch(paragraph -> paragraph.line() instanceof Prompt.Text text && key.equals(text.key()));
	}

	private static boolean hasLiteralAnswer(Prompt prompt, String answer) {
		return prompt.rows()
				.stream()
				.flatMap(row -> row.actions().stream())
				.anyMatch(action -> answer.equals(action.answer()) && action.label() instanceof Prompt.Literal);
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
