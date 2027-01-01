package pl.skidam.automodpack_core.l10n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.modpack.generation.HeadRequirementsException;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.protocol.HeadMovedBackwardsException;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.PackUpdatingException;
import pl.skidam.automodpack_core.protocol.SigningPinMismatchException;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.FailureCategory;
import pl.skidam.automodpack_core.screen.FailureDestination;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.update.UpdatePlan;

/** Keeps every shipped prompt a faithful translation of en_us.json: prompt keys, argument counts, close answers, and failure routing. */
class PromptCatalogTest {

	@Test
	void everyPromptKeyExistsInEnglish() throws IOException {
		Map<String, String> english = LangCatalogFixture.load().english();
		Set<String> missing = new TreeSet<>();
		for (Prompt prompt : samplePrompts()) {
			for (Prompt.Text text : prompt.texts()) {
				if (!english.containsKey(text.key())) missing.add(text.key());
			}
		}
		assertTrue(missing.isEmpty(), () -> "Prompt keys missing from en_us.json: " + missing);
	}

	@Test
	void everyPromptArgumentCountMatchesEnglish() throws IOException {
		Map<String, String> english = LangCatalogFixture.load().english();
		Set<String> mismatches = new TreeSet<>();
		for (Prompt prompt : samplePrompts()) {
			for (Prompt.Text text : prompt.texts()) {
				String value = english.get(text.key());
				if (value == null) continue;
				int expected = LangCatalogFixture.formatArgumentCount(value);
				int actual = text.args().size();
				if (expected != actual) mismatches.add(text.key() + " has " + actual + ", en_us has " + expected);
			}
		}
		assertTrue(
				mismatches.isEmpty(),
				() -> "Prompt format arguments do not match en_us.json: " + String.join("; ", mismatches));
	}

	@Test
	void everyPromptClosesOnAnAnswer() {
		for (Prompt prompt : samplePrompts()) {
			Set<String> answers = new TreeSet<>();
			for (List<Prompt.Action> row : prompt.rows()) {
				for (Prompt.Action action : row) answers.add(action.answer());
			}
			assertTrue(
					answers.contains(prompt.closeAnswer()),
					() -> prompt.kind() + " has no action for its close answer " + prompt.closeAnswer());
		}
	}

	@Test
	void aCloseAnswerThatIsNotAnActionIsRejected() {
		Prompt valid = Prompts.offer("origin.example:25565");
		assertThrows(
				IllegalArgumentException.class,
				() -> new Prompt(
						valid.kind(), valid.title(), valid.titleTone(), valid.headers(), valid.body(), valid.stack(),
						valid.fieldHint(), valid.rows(), valid.field(), valid.box(), valid.holdsLogin(),
						valid.enabledAfterSeconds(), "notAnAnswer", valid.copyText(), valid.fullWidth(),
						valid.parentAnswers(), valid.returnTarget()));
	}

	/** A failure cause the player can act on picks its own screen, or its own words on the error screen. */
	@Test
	void failuresTheirCausesNameReachTheirOwnScreenOrWords() {
		List<String> shown = new ArrayList<>();
		for (Throwable cause : routedFailureCauses()) {
			Prompt prompt = Prompts.failure(
					FailureRequest.of(
							new IOException("wrapped", cause), "automodpack.error.connection",
							FailureCategory.CONNECTION, FailureDestination.MULTIPLAYER, null));
			Prompt.Text named = prompt.kind() == Prompt.Kind.FAILURE ? (Prompt.Text) prompt.body().get(0).line()
					: (Prompt.Text) prompt.title();
			shown.add(prompt.kind() + " " + named.key());
		}
		assertEquals(
				List.of(
						"PIN_MISMATCH automodpack.identityMismatch.title",
						"PIN_MISMATCH automodpack.identityMismatch.title", "PIN_MISMATCH automodpack.pinMismatch.title",
						"FAILURE automodpack.error.packUpdating", "FAILURE automodpack.error.secretWithheld",
						"FAILURE automodpack.error.downloadRefused", "OFFER automodpack.requires.title",
						"OFFER automodpack.backwards.title"),
				shown);
	}

	/** The same-version install reads a 401 as a login query that a proxy swallowed, which the refusal must not hide. */
	@Test
	void aRefusedDownloadKeepsWordsThatAlreadySayWhy() {
		Prompt prompt = Prompts.failure(
				FailureRequest.of(
						HttpStatusException.of(401, false, -1), "automodpack.error.proxySwallowedQueries",
						FailureCategory.CONNECTION, FailureDestination.MULTIPLAYER, null));
		assertEquals("automodpack.error.proxySwallowedQueries", ((Prompt.Text) prompt.body().get(0).line()).key());
	}

	@Test
	void aFailureShowsItsDeepestReasonUnlessItsWordsAlreadySayWhy() {
		Throwable cause = new IOException("cannot be pinned", new IllegalArgumentException("Content token differs"));
		assertEquals(List.of("IllegalArgumentException: Content token differs"), reasons(cause));
		assertEquals(List.of("NullPointerException"), reasons(new NullPointerException()));
		assertEquals(List.of(), reasons(new PackUpdatingException("origin.example:25565")));
	}

	private static List<Object> reasons(Throwable cause) {
		Prompt prompt = Prompts.failure(
				FailureRequest.of(
						cause, "automodpack.error.hostContent", FailureCategory.HOST, FailureDestination.MULTIPLAYER,
						null));
		return prompt.body()
				.stream()
				.map(paragraph -> (Prompt.Text) paragraph.line())
				.filter(text -> text.key().equals("automodpack.error.reason"))
				.flatMap(text -> text.args().stream())
				.toList();
	}

	@Test
	void copiedDetailsNameTheVersions() {
		Environment before = Environment.installed();
		FailureRequest request = FailureRequest.of(
				new IOException("boom"), "automodpack.error.update", FailureCategory.UPDATE,
				FailureDestination.CURRENT_SCREEN, null);
		try {
			Environment.restore(null);
			assertTrue(request.diagnosticText().startsWith("AutoModpack failure\nCategory: "));
			Environment.install(
					EnvironmentType.CLIENT, null, "fabric", "1.21.1", "0.16.10", "5.0.0-rc.11", false, null, false);
			assertTrue(
					request.diagnosticText()
							.startsWith(
									"AutoModpack failure\nAutoModpack: 5.0.0-rc.11\nMinecraft: 1.21.1\nLoader: fabric 0.16.10\nCategory: "));
		} finally {
			Environment.restore(before);
		}
	}

	/** An identity mismatch with and without a presented key, a certificate mismatch, a pack mid-update, a withheld secret, and a plain 401. */
	private static List<Throwable> routedFailureCauses() {
		return List.of(
				new SigningPinMismatchException("origin.example:25565", "AA:BB", "CC:DD", "names a different key"),
				new SigningPinMismatchException("origin.example:25565", "AA:BB", null, "published no signed head"),
				new CertificatePinMismatchException("origin.example:25565", "AA:BB", "CC:DD"),
				new PackUpdatingException("origin.example:25565"), HttpStatusException.secretWithheld(),
				HttpStatusException.of(401, false, -1),
				new HeadRequirementsException(List.of("future-feature"), "9.0.0", "Example Pack"),
				new HeadMovedBackwardsException(
						"abc1234", "Example Pack", "origin:x|abc1234", 5, 3, true, true, false));
	}

	/** Every standard prompt with sample arguments, including every restart branch and title variant. */
	private static List<Prompt> samplePrompts() {
		Changelogs changelogs = sampleChangelogs();
		List<Prompt> prompts = new ArrayList<>();
		prompts.add(Prompts.offer("origin.example:25565"));
		prompts.add(Prompts.versionOffer("5.0.1", "5.0.0", true));
		prompts.add(Prompts.versionOffer("5.0.1", "5.0.0", false));
		prompts.add(Prompts.requiresNewerMod("5.1.0", "5.0.0", true, FailureDestination.MULTIPLAYER));
		prompts.add(Prompts.requiresNewerMod("", "5.0.0", false, FailureDestination.CURRENT_SCREEN));
		prompts.add(Prompts.collision("mods/example.jar", List.of("instance-a"), FailureDestination.MULTIPLAYER));
		prompts.add(Prompts.packBackwards("Example Pack", 5, 3, false, FailureDestination.MULTIPLAYER));
		prompts.add(Prompts.packBackwards("Example Pack", 5, 5, true, FailureDestination.MULTIPLAYER));
		prompts.add(Prompts.packBackwards("Example Pack", 5, 3, true, FailureDestination.MULTIPLAYER));
		prompts.add(Prompts.originChange("pack", "old.example:25565", "new.example:25565"));
		prompts.add(Prompts.detachedJoin("pack", true));
		prompts.add(Prompts.detachedJoin("pack", false));
		prompts.add(
				Prompts.failure(
						FailureRequest.of(
								new IOException("boom"), "automodpack.error.update", FailureCategory.UPDATE,
								FailureDestination.CURRENT_SCREEN, null)));
		prompts.add(
				Prompts.error(
						FailureRequest.of(
								new IOException("boom"), "automodpack.error.storage", FailureCategory.STORAGE,
								FailureDestination.MULTIPLAYER, () -> {})));
		prompts.add(Prompts.pinMismatch("origin.example:25565", "AA:BB", "CC:DD"));
		prompts.add(Prompts.fingerprintVerification("AA:BB:CC:DD", "origin.example:25565"));
		prompts.add(Prompts.fingerprintVerification("AA:BB:CC:DD", "AA:BB:CC:DD\nEE:FF", true, "origin.example:25565"));
		for (Throwable cause : routedFailureCauses()) {
			prompts.add(
					Prompts.failure(
							FailureRequest.of(
									cause, "automodpack.error.connection", FailureCategory.CONNECTION,
									FailureDestination.MULTIPLAYER, null)));
		}
		prompts.add(Prompts.skipVerification("play.example.com:25565"));
		prompts.add(
				Prompts.crossVersion(
						"automodpack.crossVersion.title", List.of("first paragraph", "second paragraph"), true));
		prompts.add(
				Prompts.crossVersion(
						"automodpack.crossVersion.contractMismatchTitle", List.of("contract paragraph"), false));
		prompts.add(Prompts.crossVersion("automodpack.crossVersion.title", List.of("manual paragraph"), false, true));
		prompts.add(
				Prompts.crossVersion("automodpack.crossVersion.loaderTitle", List.of("loader paragraph"), true, true));
		for (UpdateType type : UpdateType.values()) prompts.add(Prompts.restart(type, changelogs));
		return prompts;
	}

	private static Changelogs sampleChangelogs() {
		List<String> reasons = Arrays.stream(UpdatePlan.RestartReason.values()).map(Enum::name).toList();
		return new Changelogs() {
			@Override
			public ChangeSet changeSet() {
				return ChangeSet.of(
						List.of(
								change("mods/added.jar", ChangeSet.Kind.ADDED),
								change("mods/changed.jar", ChangeSet.Kind.MODIFIED),
								change("mods/removed.jar", ChangeSet.Kind.REMOVED),
								change("config/kept.toml", ChangeSet.Kind.PRESERVED),
								change("mods/unsafe.jar", ChangeSet.Kind.UNSAFE)));
			}

			@Override
			public List<String> restartReasons() {
				return reasons;
			}

			@Override
			public List<String> restartReasonArgs(String reason) {
				return "MANUAL_VERSION_SWITCH".equals(reason) ? List.of("1.20.1", "fabric 0.15.0") : List.of();
			}

			@Override
			public String latestPatchNotes() {
				return "Sample patch notes";
			}
		};
	}

	private static ChangeSet.Change change(String path, ChangeSet.Kind kind) {
		return new ChangeSet.Change(
				path, kind,
				List.of(new ChangeSet.Occurrence("sample", path, 1L, null, null, null, null, List.of(), List.of())));
	}
}
