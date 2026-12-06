package pl.skidam.automodpack_core.l10n;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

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
			return files.map(path -> path.getFileName().toString()).filter(name -> name.endsWith(".json")).map(name -> name.substring(0, name.length() - ".json".length()))
					.filter(code -> !ENGLISH.equals(code)).sorted().toList();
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
		assertTrue(missing.isEmpty() && extra.isEmpty(), () -> locale + ".json does not match the en_us.json regular keys. Missing: " + missing + ". Extra: " + extra);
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
			if (expected != actual) mismatches.add(key + " has " + actual + ", en_us " + referenceKey + " has " + expected);
		}
		assertTrue(mismatches.isEmpty(), () -> locale + ".json changes the number of format arguments: " + String.join("; ", mismatches));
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
			if (!positions.isEmpty() && positions.get(positions.size() - 1) - positions.get(0) + 1 != positions.size()) interleaved.add(base);
		}
		assertTrue(missing.isEmpty() && interleaved.isEmpty(),
				() -> locale + ".json plural keys violate CONTRIBUTING.md. Missing: " + missing + ". Families not kept together: " + interleaved);
	}

	private static Path langDirectory() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = root.getParent();
		if (root == null) throw new IllegalStateException("Could not locate the repository root (settings.gradle.kts) from " + Path.of("").toAbsolutePath());
		Path directory = root.resolve(LANG_DIRECTORY);
		if (!Files.isDirectory(directory)) throw new IllegalStateException("Missing prompt catalogs at " + directory);
		return directory;
	}

	private static Map<String, String> catalog(String locale) throws IOException {
		try (Reader reader = Files.newBufferedReader(langDirectory().resolve(locale + ".json"), StandardCharsets.UTF_8)) {
			JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
			Map<String, String> entries = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : json.entrySet()) entries.put(entry.getKey(), entry.getValue().getAsString());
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
