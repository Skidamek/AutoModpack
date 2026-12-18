package pl.skidam.automodpack_core.l10n;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.text.L10n;

/** The bundled L10n table, its language fallback chain, and the source keys it must resolve. */

class L10nTest {

	@ParameterizedTest(name = "{0}: {1} -> {2}")
	@MethodSource("l10nCases")
	void resolvesThroughTheBundledLanguageChain(String language, String key, String expected) {
		assertEquals(expected, L10n.get(language, key));
	}

	static Stream<Arguments> l10nCases() {
		return Stream.of(
				Arguments.of("xx_yy", "test.shared", "shared xx_yy"),
				Arguments.of("xx_zz", "test.shared", "shared xx_yy"),
				Arguments.of("de_at", "test.shared", "shared de_de"),
				Arguments.of("es_uy", "test.shared", "shared es_es"), Arguments.of("pl", "test.shared", "shared pl_pl"),
				Arguments.of("en_gb", "test.shared", "shared english"),
				Arguments.of("en_au", "test.shared", "shared english"),
				Arguments.of("en", "test.shared", "shared english"),
				Arguments.of("en_pt", "test.shared", "shared pirate"),
				Arguments.of("zh_tw", "test.shared", "shared zh_tw"),
				Arguments.of("zh_hk", "test.shared", "shared zh_tw"),
				Arguments.of("zh_mo", "test.shared", "shared zh_tw"),
				Arguments.of("zh_hant", "test.shared", "shared zh_tw"),
				Arguments.of("zh_cn", "test.shared", "shared zh_cn"),
				Arguments.of("zh_sg", "test.shared", "shared zh_cn"),
				Arguments.of("zh_hans", "test.shared", "shared zh_cn"),
				Arguments.of("zh", "test.shared", "shared zh_cn"),
				Arguments.of("xx_yy", "test.onlyEnglish", "only english"),
				Arguments.of("xx_zz", "test.onlyEnglish", "only english"),
				Arguments.of("xx_zz", "test.neverTranslated", "test.neverTranslated"),
				Arguments.of("zz_zz", "test.onlyEnglish", "only english"));
	}

	@Test
	void formatsArgsOnlyWhenPresent() {
		assertEquals("value is %s and %s", L10n.get("en_us", "test.formatted"));
		assertEquals("value is 7 and ok", L10n.get("en_us", "test.formatted", 7, "ok"));
	}

	@Test
	void mapsJavaLocalesToMinecraftLanguageCodes() {
		assertEquals("en_us", L10n.languageFor(null));
		assertEquals("en_us", L10n.languageFor(Locale.ROOT));
		assertEquals("pl", L10n.languageFor(new Locale("pl")));
		assertEquals("en_us", L10n.languageFor(Locale.US));
		assertEquals("zh_cn", L10n.languageFor(Locale.SIMPLIFIED_CHINESE));
		assertEquals("zh_tw", L10n.languageFor(Locale.TRADITIONAL_CHINESE));
		assertEquals("zh_hk", L10n.languageFor(new Locale("zh", "HK")));
		assertEquals("zh_mo", L10n.languageFor(new Locale("zh", "MO")));
		assertEquals("zh_hant", L10n.languageFor(Locale.forLanguageTag("zh-Hant")));
		assertEquals("zh", L10n.languageFor(Locale.forLanguageTag("zh-Hans")));
	}

	@Test
	void readsPreloadLanguageFromOptionsTxtAndFallsBackToSystemLocale(@TempDir Path gameDir) throws Exception {
		Path options = gameDir.resolve("options.txt");
		assertEquals(L10n.languageFor(Locale.getDefault()), L10n.languageFromOptions(options));
		Files.writeString(options, "fov:0.0\nlang:  PL_pl \nguiScale:2\n", StandardCharsets.UTF_8);
		assertEquals("pl_pl", L10n.languageFromOptions(options));
		Files.writeString(options, "fov:0.0\nlang:   \n", StandardCharsets.UTF_8);
		assertEquals(L10n.languageFor(Locale.getDefault()), L10n.languageFromOptions(options));
	}

	@Test
	void matchesPhraseNormalizesCaseSpacesAndFullwidthCharacters() {
		assertTrue(L10n.matchesPhrase("I accept the risk", "I accept the risk"));
		assertTrue(L10n.matchesPhrase("  i   ACCEPT\t the\nRISK ", "I accept the risk"));
		assertTrue(L10n.matchesPhrase("\uFF29\u3000accept\u00A0the\u3000risk", "I accept the risk"));
		assertFalse(L10n.matchesPhrase("I do not accept the risk", "I accept the risk"));
		assertFalse(L10n.matchesPhrase(null, "I accept the risk"));
		assertFalse(L10n.matchesPhrase("I accept the risk", null));
	}

	private static final Path LANG_DIRECTORY = Path.of("src/main/resources/assets/automodpack/lang");
	private static final Set<String> SLAVIC_PLURAL_LANGUAGES = Set.of("pl_pl", "ru_ru", "szl", "uk_ua");
	private static final Set<String> NO_CARDINAL_AGREEMENT = Set.of("zh_cn", "zh_tw", "ko_kr");
	private static final List<String> PLURAL_SUFFIXES = List.of("one", "few", "many", "other");
	/** A java-format placeholder and its optional positional index; '%%' is a literal percent, not an argument. */
	private static final Pattern PLACEHOLDER = Pattern.compile("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?([a-zA-Z%])");

	private static final Pattern KEY_IN_SOURCE = Pattern.compile("\"(automodpack\\.[A-Za-z0-9_.]+)\"");

	private static final Pattern OUR_KEY_TO_VANILLA_TRANSLATION = Pattern
			.compile("VersionedText\\.translatable\\([^)\"]*\"(automodpack\\.[A-Za-z0-9_.]+)\"");

	private static final Set<String> NOT_LANG_KEYS = Set.of(
			"automodpack.autotest.amVersion", "automodpack.autotest.fastTimers", "automodpack.autotest.gamedir",
			"automodpack.autotest.port", "automodpack.autotest.render", "automodpack.autotest.token",
			"automodpack.autotest.wireContract", "automodpack.data.root", "automodpack.hotwire");

	@Test
	void everyBundledLocaleMirrorsTheEnglishKeysAndPlaceholderArity() throws IOException {
		Path root = repoRoot();
		Assumptions.assumeTrue(root != null, "run from the checkout root");
		LangCatalogFixture fixture = LangCatalogFixture.load();
		Map<String, Map<String, String>> locales = fixture.locales();
		Map<String, String> english = fixture.english();
		assertNotNull(english, "en_us.json is the bundled fallback locale");
		Set<String> pluralBases = fixture.pluralBases();

		for (Map.Entry<String, Map<String, String>> locale : locales.entrySet()) {
			String language = locale.getKey();
			Map<String, String> values = locale.getValue();

			Set<String> missing = new TreeSet<>(english.keySet());
			missing.removeAll(values.keySet());
			assertTrue(missing.isEmpty(), () -> language + " is missing en_us keys: " + missing);

			Set<String> allowed = new TreeSet<>(english.keySet());
			if (SLAVIC_PLURAL_LANGUAGES.contains(language)) {
				for (String base : pluralBases) {
					allowed.add(base + ".few");
					allowed.add(base + ".many");
					assertTrue(
							values.containsKey(base + ".few"), () -> language + " is missing the few form of " + base);
					assertTrue(
							values.containsKey(base + ".many"),
							() -> language + " is missing the many form of " + base);
				}
			}
			Set<String> unexpected = new TreeSet<>(values.keySet());
			unexpected.removeAll(allowed);
			assertTrue(unexpected.isEmpty(), () -> language + " has keys with no en_us counterpart: " + unexpected);

			for (Map.Entry<String, String> entry : values.entrySet()) {
				String key = entry.getKey();
				String englishValue = english.getOrDefault(key, english.get(pluralBase(key) + ".other"));
				assertNotNull(englishValue, () -> language + " key " + key + " has no en_us arity source");
				int used = placeholderIndex(entry.getValue());
				int allowedArguments = placeholderIndex(englishValue);
				assertTrue(
						used <= allowedArguments, () -> language + " key " + key + " uses argument " + used
								+ " but en_us supplies " + allowedArguments + ": " + entry.getValue());
				assertEquals(
						LangCatalogFixture.formatArgumentCount(englishValue),
						LangCatalogFixture.formatArgumentCount(entry.getValue()), () -> language + " key " + key
								+ " changes the number of format arguments: " + entry.getValue());
			}
		}

		for (Map.Entry<String, Map<String, String>> locale : locales.entrySet()) {
			for (Map.Entry<String, String> entry : locale.getValue().entrySet()) {
				String key = entry.getKey();
				if (!key.startsWith("automodpack.selection.conflictTurnedOff.")
						&& !key.startsWith("automodpack.selection.cascadeTurnedOff.")) {
					continue;
				}
				String value = entry.getValue();
				assertTrue(
						value.contains("%2$s"),
						() -> locale.getKey() + " " + key + " must reference the group names with %2$s: " + value);
				assertFalse(
						value.contains("%s"),
						() -> locale.getKey() + " " + key + " still renders the count with a bare %s: " + value);
			}
		}
	}

	@Test
	void everyBundledLocaleShipsThePluralSuffixesItsLanguageNeeds() throws IOException {
		Path root = repoRoot();
		Assumptions.assumeTrue(root != null, "run from the checkout root");
		LangCatalogFixture fixture = LangCatalogFixture.load();
		Set<String> bases = fixture.pluralBases();
		for (Map.Entry<String, Map<String, String>> locale : fixture.locales().entrySet()) {
			String language = locale.getKey();
			if (LangCatalogFixture.ENGLISH.equals(language)) continue;
			Map<String, String> translated = locale.getValue();
			Set<String> required = requiredPluralSuffixes(language);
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
					() -> language + ".json plural keys violate CONTRIBUTING.md. Missing: " + missing
							+ ". Families not kept together: " + interleaved);
		}
	}

	@Test
	void everyKeyInCodeResolvesFromTheBundledLangTable() throws IOException {
		Path root = repoRoot();
		Assumptions.assumeTrue(root != null, "run from the checkout root");
		Map<String, String> english = LangCatalogFixture.load().english();
		List<String> unresolved = keysInSources(root).stream()
				.filter(key -> !NOT_LANG_KEYS.contains(key))
				.filter(
						key -> !english.containsKey(key) && english.keySet()
								.stream()
								.noneMatch(existing -> existing.startsWith(key.endsWith(".") ? key : key + ".")))
				.toList();
		assertTrue(
				unresolved.isEmpty(),
				() -> "Keys used in code but missing from en_us.json (every locale renders these raw): " + unresolved);
	}

	@Test
	void automodpackKeysNeverResolveThroughVanillaTranslation() throws IOException {
		Path root = repoRoot();
		Assumptions.assumeTrue(root != null, "run from the checkout root");
		List<String> sites = new ArrayList<>();
		for (String module : List.of("src", "core", "loader")) {
			Path tree = root.resolve(module);
			if (!Files.isDirectory(tree)) continue;
			try (Stream<Path> files = Files.walk(tree)) {
				for (Path path : files
						.filter(file -> file.getFileName().toString().endsWith(".java") && underSources(file))
						.toList()) {
					Matcher matcher = OUR_KEY_TO_VANILLA_TRANSLATION
							.matcher(Files.readString(path, StandardCharsets.UTF_8));
					while (matcher.find()) sites.add(path.getFileName() + ": " + matcher.group(1));
				}
			}
		}
		assertTrue(
				sites.isEmpty(),
				() -> "Call sites passing automodpack.* keys to vanilla translatable (renders as the raw key): "
						+ sites);
	}

	private static Path repoRoot() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve(LANG_DIRECTORY).resolve("en_us.json"))) {
			root = root.getParent();
		}
		return root;
	}

	private static Set<String> requiredPluralSuffixes(String locale) {
		if (SLAVIC_PLURAL_LANGUAGES.contains(locale)) return Set.of("one", "few", "many", "other");
		if (NO_CARDINAL_AGREEMENT.contains(locale)) return Set.of("other");
		return Set.of("one", "other");
	}

	private static String pluralBaseOf(String key, Set<String> bases) {
		int dot = key.lastIndexOf('.');
		if (dot <= 0) return null;
		String base = key.substring(0, dot);
		return bases.contains(base) && PLURAL_SUFFIXES.contains(key.substring(dot + 1)) ? base : null;
	}

	private static String pluralBase(String key) {
		int separator = key.lastIndexOf('.');
		if (separator < 0) return key;
		String suffix = key.substring(separator + 1);
		return "few".equals(suffix) || "many".equals(suffix) ? key.substring(0, separator) : key;
	}

	/** The highest java-format argument index a value reaches, explicit or implicit. */
	private static int placeholderIndex(String template) {
		int explicit = 0;
		int implicit = 0;
		Matcher matcher = PLACEHOLDER.matcher(template);
		while (matcher.find()) {
			if ("%".equals(matcher.group(2))) continue;
			String index = matcher.group(1);
			if (index == null) implicit++;
			else explicit = Math.max(explicit, Integer.parseInt(index));
		}
		return Math.max(explicit, implicit);
	}

	private static List<String> keysInSources(Path root) throws IOException {
		List<String> keys = new ArrayList<>();
		for (String module : List.of("src", "core", "loader")) {
			Path tree = root.resolve(module);
			if (!Files.isDirectory(tree)) continue;
			try (Stream<Path> files = Files.walk(tree)) {
				for (Path path : files
						.filter(file -> file.getFileName().toString().endsWith(".java") && underSources(file))
						.toList()) {
					Matcher matcher = KEY_IN_SOURCE.matcher(Files.readString(path, StandardCharsets.UTF_8));
					while (matcher.find()) {
						if (!keys.contains(matcher.group(1))) keys.add(matcher.group(1));
					}
				}
			}
		}
		return keys.stream().distinct().sorted().toList();
	}

	private static boolean underSources(Path path) {
		String normalized = path.toString().replace('\\', '/');
		return normalized.contains("/src/main/java/") && !normalized.contains("/build/")
				&& !normalized.contains("/versions/");
	}
}
