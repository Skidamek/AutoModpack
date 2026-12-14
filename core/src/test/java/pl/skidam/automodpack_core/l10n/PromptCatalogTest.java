package pl.skidam.automodpack_core.l10n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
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

/**
 * Keeps every shipped prompt catalog a faithful translation of en_us.json: the same regular keys, the same number of
 * format arguments per key, and the plural families CONTRIBUTING.md requires for the locale. Plural variants are
 * classified by base so a Slavic file may carry .few and .many while .other only keys such as content.other stay
 * regular.
 */
class PromptCatalogTest {
	private static final String ENGLISH = "en_us";
	private static final String LANG_DIRECTORY = "src/main/resources/assets/automodpack/lang";
	private static final List<String> PLURAL_SUFFIXES = List.of("one", "few", "many", "other");
	private static final Set<String> SLAVIC_LOCALES = Set.of("pl_pl", "szl", "ru_ru", "uk_ua");
	private static final Set<String> NO_CARDINAL_AGREEMENT = Set.of("zh_cn", "zh_tw", "ko_kr");
	/** The Java format specifier L10n also scans for, with the conversion in group 3. */
	private static final Pattern FORMAT_SPEC = Pattern.compile("%(\\d+\\$)?[-#0 +]*\\d*(\\.\\d+)?([a-zA-Z%])");

	static List<String> localeCodes() throws IOException {
		try (Stream<Path> files = Files.list(langDirectory())) {
			return files.map(path -> path.getFileName().toString())
					.filter(name -> name.endsWith(".json"))
					.map(name -> name.substring(0, name.length() - ".json".length()))
					.filter(code -> !ENGLISH.equals(code))
					.sorted()
					.toList();
		}
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("localeCodes")
	void everyLocaleKeepsTheRegularEnglishKeys(String locale) throws IOException {
		Map<String, String> english = catalog(ENGLISH);
		Set<String> bases = pluralBases(english);
		Set<String> expected = regularKeys(english, bases);
		Set<String> actual = regularKeys(catalog(locale), bases);
		Set<String> missing = new TreeSet<>(expected);
		missing.removeAll(actual);
		Set<String> extra = new TreeSet<>(actual);
		extra.removeAll(expected);
		assertTrue(
				missing.isEmpty() && extra.isEmpty(),
				() -> locale + ".json does not match the en_us.json regular keys. Missing: " + missing + ". Extra: "
						+ extra);
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("localeCodes")
	void everyLocaleKeepsTheEnglishFormatArguments(String locale) throws IOException {
		Map<String, String> english = catalog(ENGLISH);
		Set<String> bases = pluralBases(english);
		List<String> mismatches = new ArrayList<>();
		for (Map.Entry<String, String> entry : catalog(locale).entrySet()) {
			String key = entry.getKey();
			String referenceKey = english.containsKey(key) ? key : pluralReferenceKey(key, bases);
			String reference = english.get(referenceKey);
			if (reference == null) continue;
			int expected = formatArgumentCount(reference);
			int actual = formatArgumentCount(entry.getValue());
			if (expected != actual) {
				mismatches.add(key + " has " + actual + ", en_us " + referenceKey + " has " + expected);
			}
		}
		assertTrue(
				mismatches.isEmpty(),
				() -> locale + ".json changes the number of format arguments: " + String.join("; ", mismatches));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("localeCodes")
	void everyLocaleShipsThePluralSuffixesItsLanguageNeeds(String locale) throws IOException {
		Map<String, String> english = catalog(ENGLISH);
		Set<String> bases = pluralBases(english);
		Map<String, String> translated = catalog(locale);
		Set<String> required = requiredPluralSuffixes(locale);
		List<String> missing = new ArrayList<>();
		for (String base : bases) {
			for (String suffix : required) {
				if (!translated.containsKey(base + "." + suffix)) missing.add(base + "." + suffix);
			}
		}
		List<String> interleaved = new ArrayList<>();
		List<String> keys = List.copyOf(translated.keySet());
		for (String base : bases) {
			List<Integer> positions = new ArrayList<>();
			for (int index = 0; index < keys.size(); index++) {
				if (base.equals(pluralBaseOf(keys.get(index), bases))) positions.add(index);
			}
			if (!positions.isEmpty()
					&& positions.get(positions.size() - 1) - positions.get(0) + 1 != positions.size()) {
				interleaved.add(base);
			}
		}
		assertTrue(
				missing.isEmpty() && interleaved.isEmpty(),
				() -> locale + ".json plural keys violate CONTRIBUTING.md. Missing: " + missing
						+ ". Families not kept together: " + interleaved);
	}

	@Test
	void everyPromptKeyExistsInEnglish() throws IOException {
		Map<String, String> english = catalog(ENGLISH);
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
		Map<String, String> english = catalog(ENGLISH);
		Set<String> mismatches = new TreeSet<>();
		for (Prompt prompt : samplePrompts()) {
			for (Prompt.Text text : prompt.texts()) {
				String value = english.get(text.key());
				if (value == null) continue;
				int expected = formatArgumentCount(value);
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
			for (Prompt.ActionRow row : prompt.rows()) {
				for (Prompt.Action action : row.actions()) answers.add(action.answer());
			}
			assertTrue(
					answers.contains(prompt.closeAnswer()),
					() -> prompt.kind() + " has no action for its close answer " + prompt.closeAnswer());
		}
	}

	@Test
	void aCloseAnswerThatIsNotAnActionIsRejected() {
		Prompt valid = Prompts.offer();
		assertThrows(
				IllegalArgumentException.class,
				() -> new Prompt(
						valid.kind(), valid.title(), valid.titleTone(), valid.headers(), valid.body(), valid.stack(),
						valid.fieldHint(), valid.rows(), valid.field(), valid.holdsLogin(), valid.enabledAfterSeconds(),
						"notAnAnswer", valid.copyText(), valid.fullWidth(), valid.parentAnswers(),
						valid.returnTarget()));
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
					: prompt.title();
			shown.add(prompt.kind() + " " + named.key());
		}
		assertEquals(
				List.of(
						"PIN_MISMATCH automodpack.identityMismatch.title",
						"PIN_MISMATCH automodpack.identityMismatch.title", "PIN_MISMATCH automodpack.pinMismatch.title",
						"FAILURE automodpack.error.packUpdating", "FAILURE automodpack.error.secretWithheld",
						"FAILURE automodpack.error.connection"),
				shown);
	}

	/** An identity mismatch with and without a presented key, a certificate mismatch, a pack mid-update, a withheld secret, and a plain 401. */
	private static List<Throwable> routedFailureCauses() {
		return List.of(
				new SigningPinMismatchException("origin.example:25565", "AA:BB", "CC:DD", "names a different key"),
				new SigningPinMismatchException("origin.example:25565", "AA:BB", null, "published no signed head"),
				new CertificatePinMismatchException("origin.example:25565", "AA:BB", "CC:DD"),
				new PackUpdatingException("origin.example:25565"), HttpStatusException.secretWithheld(),
				HttpStatusException.of(401, false, -1));
	}

	/** Every standard prompt with sample arguments, including every restart branch and title variant. */
	private static List<Prompt> samplePrompts() {
		Changelogs changelogs = sampleChangelogs();
		List<Prompt> prompts = new ArrayList<>();
		prompts.add(Prompts.offer());
		prompts.add(Prompts.versionOffer("5.0.1", "5.0.0", true));
		prompts.add(Prompts.versionOffer("5.0.1", "5.0.0", false));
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
		prompts.add(Prompts.skipVerification());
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

	private static Path langDirectory() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = root.getParent();
		if (root == null) {
			throw new IllegalStateException(
					"Could not locate the repository root (settings.gradle.kts) from " + Path.of("").toAbsolutePath());
		}
		Path directory = root.resolve(LANG_DIRECTORY);
		if (!Files.isDirectory(directory)) throw new IllegalStateException("Missing prompt catalogs at " + directory);
		return directory;
	}

	private static Map<String, String> catalog(String locale) throws IOException {
		try (Reader reader = Files
				.newBufferedReader(langDirectory().resolve(locale + ".json"), StandardCharsets.UTF_8)) {
			JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
			Map<String, String> entries = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
				entries.put(entry.getKey(), entry.getValue().getAsString());
			}
			return entries;
		}
	}

	/** Every base with a .one key in English is a plural family; content.other stays an ordinary key because it has no .one. */
	private static Set<String> pluralBases(Map<String, String> english) {
		Set<String> bases = new TreeSet<>();
		for (String key : english.keySet()) {
			if (key.endsWith(".one")) bases.add(key.substring(0, key.length() - ".one".length()));
		}
		return bases;
	}

	private static Set<String> regularKeys(Map<String, String> catalog, Set<String> bases) {
		Set<String> regular = new TreeSet<>();
		for (String key : catalog.keySet()) {
			if (pluralBaseOf(key, bases) == null) regular.add(key);
		}
		return regular;
	}

	private static String pluralBaseOf(String key, Set<String> bases) {
		int dot = key.lastIndexOf('.');
		if (dot <= 0) return null;
		String base = key.substring(0, dot);
		return bases.contains(base) && PLURAL_SUFFIXES.contains(key.substring(dot + 1)) ? base : null;
	}

	private static String pluralReferenceKey(String key, Set<String> bases) {
		String base = pluralBaseOf(key, bases);
		return base == null ? key : base + ".other";
	}

	/** The suffixes CONTRIBUTING.md requires: all four for Slavic, .other only without cardinal agreement, otherwise one and other. */
	private static Set<String> requiredPluralSuffixes(String locale) {
		if (SLAVIC_LOCALES.contains(locale)) return Set.of("one", "few", "many", "other");
		if (NO_CARDINAL_AGREEMENT.contains(locale)) return Set.of("other");
		return Set.of("one", "other");
	}

	private static int formatArgumentCount(String value) {
		int count = 0;
		Matcher matcher = FORMAT_SPEC.matcher(value);
		while (matcher.find()) {
			char conversion = matcher.group(3).charAt(0);
			if (conversion != '%' && conversion != 'n') count++;
		}
		return count;
	}
}
