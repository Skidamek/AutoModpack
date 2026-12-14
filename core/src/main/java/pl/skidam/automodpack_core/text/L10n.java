package pl.skidam.automodpack_core.text;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IllegalFormatException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.airlift.compress.zstd.ZstdInputStream;

/**
 * Resolves our own lang keys from the bundled {@code assets/automodpack/lang.zst} catalog (or the loose
 * {@code assets/automodpack/lang/<code>.json} resources when no packed bundle is present), deliberately
 * not through the game's LanguageManager: mod lang files are only mergeable into it via FAPI's resource loader, and
 * a server-pushed resource pack could override the keys and puppeteer our UI text. Loads lazily per language, caches
 * parsed maps, and never fails: worst case a key comes back unresolved. Thread-safe (gui and server threads).
 *
 * <p>
 * A requested code resolves through the languages this jar actually ships: itself, then the same base language's
 * bundled variants, then {@code en_us}. The bundled files are the only list of languages there is, so a regional
 * translation added to the jar immediately serves every unsupported region of its language.
 */
public final class L10n {
	private static final Logger LOGGER = LogManager.getLogger(L10n.class);

	private static final String LANG_DIRECTORY = "/assets/automodpack/lang";
	private static final String LANG_PATH = LANG_DIRECTORY + "/%s.json";
	private static final String LANG_BUNDLE_PATH = LANG_DIRECTORY + ".zst";
	private static final String LANGUAGE_FILE_SUFFIX = ".json";
	private static final String FALLBACK_LANGUAGE = "en_us";
	/** A java-format specifier inside a lang value: '%s', '%2$s', '%.2f' - also the literal '%%'. */
	private static final Pattern FORMAT_SPEC = Pattern.compile("%(\\d+\\$)?[-#0 +]*\\d*(\\.\\d+)?[a-zA-Z%]");
	private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);
	private static final Set<String> NON_FALLBACK_LANGUAGES = Set.of("en_pt", "en_ud", "lol_us");
	private static final Set<String> TRADITIONAL_CHINESE_CODES = Set.of("zh_tw", "zh_hk", "zh_mo", "zh_hant");
	private static final Map<String, String> PREFERRED_VARIANT = Map
			.of("en", "en_us", "ko", "ko_kr", "uk", "uk_ua", "zh", "zh_cn");

	private static final Catalog CATALOG = loadCatalog();

	private L10n() {}

	/** The resolved string for the key under the language chain {@code code -> its bundled variants -> en_us -> key}; args are java-format placeholders when present. */
	public static String get(String languageCode, String key, Object... args) {
		String value = lookup(languageCode, key);
		if (value == null) return key;
		if (args.length == 0) return value;
		try {
			return String.format(Locale.ROOT, value, args);
		} catch (IllegalFormatException e) {
			// A translation with a stray '%' must render as itself, not take the screen down with it.
			LOGGER.warn("Lang entry '{}' is not a valid format string: {}", key, value, e);
			return value;
		}
	}

	/** Whether the key resolves under the language chain {@code code -> its bundled variants -> en_us} - lets callers pick plural variants without rendering. */
	public static boolean has(String languageCode, String key) {
		return lookup(languageCode, key) != null;
	}

	public static boolean matchesPhrase(String input, String required) {
		if (input == null || required == null) return false;
		return normalizePhrase(input).equals(normalizePhrase(required));
	}

	private static String normalizePhrase(String value) {
		return WHITESPACE.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).strip())
				.replaceAll(" ")
				.toLowerCase(Locale.ROOT);
	}

	/** The game's language code for a system locale, preserving Traditional Chinese script when no country is set. */
	public static String languageFor(Locale locale) {
		if (locale == null) return FALLBACK_LANGUAGE;
		String language = locale.getLanguage().toLowerCase(Locale.ROOT);
		if (language.isBlank()) return FALLBACK_LANGUAGE;
		if (!locale.getCountry().isBlank()) return language + "_" + locale.getCountry().toLowerCase(Locale.ROOT);
		return "zh".equals(language) && "Hant".equalsIgnoreCase(locale.getScript()) ? "zh_hant" : language;
	}

	/** The language the game was last set to; before Minecraft loads its own translations, its options file is the only record of it. */
	public static String languageFromOptions(Path optionsFile) {
		if (optionsFile != null && Files.isRegularFile(optionsFile)) {
			try (BufferedReader reader = Files.newBufferedReader(optionsFile, StandardCharsets.UTF_8)) {
				String line;
				while ((line = reader.readLine()) != null) {
					if (line.startsWith("lang:")) {
						String value = line.substring("lang:".length()).trim();
						if (!value.isEmpty()) return value.toLowerCase(Locale.ROOT);
						break;
					}
				}
			} catch (IOException e) {
				LOGGER.debug("Could not read {} for preload language; using system locale", optionsFile, e);
			}
		}
		return languageFor(Locale.getDefault());
	}

	/**
	 * The keys whose {@code en_us} value is exactly {@code value} - the reverse of {@link #get} for the test bridge's
	 * stable element matching (our UI renders literals, so a translation key only exists in the lang table). Entries
	 * with java-format placeholders ('Keep %s existing mod files') match by template against the rendered value. Sorted;
	 * several keys may legitimately match one value, and the caller treats the result as a set.
	 */
	public static List<String> keysFor(String value) {
		if (value == null || value.isEmpty()) return List.of();
		Map<String, String> english = CATALOG.language(FALLBACK_LANGUAGE);
		List<String> exact = english.entrySet()
				.stream()
				.filter(entry -> value.equals(entry.getValue()))
				.map(Map.Entry::getKey)
				.sorted()
				.toList();
		if (!exact.isEmpty()) return exact;
		return english.entrySet()
				.stream()
				.filter(entry -> entry.getValue().indexOf('%') >= 0)
				.filter(entry -> templateMatches(entry.getValue(), value))
				.map(Map.Entry::getKey)
				.sorted()
				.toList();
	}

	/** Whether {@code value} is the rendered form of {@code template}: each format specifier stands for any non-empty text. */
	private static boolean templateMatches(String template, String value) {
		String[] literalParts = FORMAT_SPEC.split(template, -1);
		StringBuilder regex = new StringBuilder();
		for (int i = 0; i < literalParts.length; i++) {
			regex.append(Pattern.quote(literalParts[i]));
			if (i < literalParts.length - 1) regex.append(".+");
		}
		return Pattern.matches(regex.toString(), value);
	}

	private static String lookup(String languageCode, String key) {
		return CATALOG.lookup(languageCode, key);
	}

	private static Catalog loadCatalog() {
		InputStream stream = L10n.class.getResourceAsStream(LANG_BUNDLE_PATH);
		if (stream != null) {
			try (stream) {
				return decodeBundle(stream);
			} catch (Exception e) {
				LOGGER.warn("Bundled lang bundle is unreadable, falling back to loose language files", e);
			}
		}
		return looseCatalog();
	}

	private static Catalog looseCatalog() {
		Set<String> shipped = discoverShippedLanguages();
		return new Catalog(shipped, null, L10n::loadLooseLanguage);
	}

	private static Map<String, String> loadLooseLanguage(String code) {
		InputStream stream = L10n.class.getResourceAsStream(String.format(Locale.ROOT, LANG_PATH, code));
		if (stream == null) return Map.of();
		try (stream) {
			return parseLoose(stream);
		} catch (Exception e) {
			LOGGER.warn("Bundled lang file for '{}' is unreadable, falling back for every key in it", code, e);
			return Map.of();
		}
	}

	private static Map<String, String> parseLoose(InputStream stream) {
		JsonObject json = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
				.getAsJsonObject();
		Map<String, String> entries = new HashMap<>();
		for (Map.Entry<String, JsonElement> entry : json.entrySet()) {
			entries.put(entry.getKey(), entry.getValue().getAsString());
		}
		return Map.copyOf(entries);
	}

	/** Decodes the compact-array bundle: shared keys, English values, then one value array per locale where null means the English value. */
	private static Catalog decodeBundle(InputStream stream) throws IOException {
		try (InputStream zstd = new ZstdInputStream(stream);
				InputStreamReader reader = new InputStreamReader(zstd, StandardCharsets.UTF_8)) {
			JsonObject root = JsonParser.parseReader(reader).getAsJsonObject();
			JsonArray keys = root.getAsJsonArray("keys");
			JsonArray en = root.getAsJsonArray("en");
			JsonObject locales = root.getAsJsonObject("locales");
			if (keys == null || en == null || locales == null || keys.size() != en.size()) {
				throw new IllegalArgumentException("Lang bundle does not carry matching keys and en arrays");
			}
			List<String> keyList = new ArrayList<>(keys.size());
			List<String> englishValues = new ArrayList<>(keys.size());
			for (int i = 0; i < keys.size(); i++) {
				JsonElement key = keys.get(i);
				JsonElement value = en.get(i);
				if (key == null || !key.isJsonPrimitive()) {
					throw new IllegalArgumentException("Lang bundle has a non-string key");
				}
				keyList.add(key.getAsString());
				englishValues.add(value == null || value.isJsonNull() ? null : value.getAsString());
			}

			TreeSet<String> shipped = new TreeSet<>();
			Map<String, Map<String, String>> languages = new HashMap<>();
			for (Map.Entry<String, JsonElement> locale : locales.entrySet()) {
				String code = locale.getKey().toLowerCase(Locale.ROOT);
				JsonElement valuesElement = locale.getValue();
				if (valuesElement == null || !valuesElement.isJsonArray()) {
					throw new IllegalArgumentException("Lang bundle locale '" + code + "' is not an array");
				}
				JsonArray values = valuesElement.getAsJsonArray();
				if (values.size() != keyList.size()) {
					throw new IllegalArgumentException(
							"Lang bundle locale '" + code + "' does not match the key count");
				}
				Map<String, String> entries = new HashMap<>();
				for (int i = 0; i < keyList.size(); i++) {
					JsonElement value = values.get(i);
					if (value != null && !value.isJsonNull()) {
						entries.put(keyList.get(i), value.getAsString());
					} else {
						String english = englishValues.get(i);
						if (english != null) entries.put(keyList.get(i), english);
					}
				}
				languages.put(code, Map.copyOf(entries));
				shipped.add(code);
			}
			Map<String, String> english = new HashMap<>();
			for (int i = 0; i < keyList.size(); i++) {
				if (englishValues.get(i) != null) english.put(keyList.get(i), englishValues.get(i));
			}
			if (!languages.containsKey(FALLBACK_LANGUAGE)) {
				languages.put(FALLBACK_LANGUAGE, Map.copyOf(english));
				shipped.add(FALLBACK_LANGUAGE);
			}
			return new Catalog(Set.copyOf(shipped), Map.copyOf(languages), null);
		}
	}

	/** Package-private test entry point: load the packed bundle from bytes. */
	static Catalog catalogFromBundle(InputStream stream) throws IOException {
		return decodeBundle(stream);
	}

	/** Package-private test entry point: load the same catalog shape from the loose JSON directory. */
	static Catalog catalogFromLooseDirectory(Path directory) throws IOException {
		TreeSet<String> shipped = new TreeSet<>();
		Map<String, Map<String, String>> languages = new HashMap<>();
		try (Stream<Path> files = Files.list(directory)) {
			for (Path file : files.filter(path -> path.getFileName().toString().endsWith(LANGUAGE_FILE_SUFFIX))
					.toList()) {
				String fileName = file.getFileName().toString();
				String code = fileName.substring(0, fileName.length() - LANGUAGE_FILE_SUFFIX.length())
						.toLowerCase(Locale.ROOT);
				try (InputStream stream = Files.newInputStream(file)) {
					shipped.add(code);
					languages.put(code, parseLoose(stream));
				}
			}
		}
		return new Catalog(Set.copyOf(shipped), Map.copyOf(languages), null);
	}

	/**
	 * The language codes this jar bundles, listed once from the resource directory. The anchor is the fallback file,
	 * which always exists, because a jar need not store its own directory entries. A classpath that cannot be listed
	 * any other way (an exotic loader layout) leaves the set empty, which only means an unsupported region falls back
	 * to English.
	 */
	private static Set<String> discoverShippedLanguages() {
		URL anchor = L10n.class.getResource(String.format(Locale.ROOT, LANG_PATH, FALLBACK_LANGUAGE));
		if (anchor == null) return Set.of();
		TreeSet<String> shipped = new TreeSet<>();
		try {
			if ("jar".equals(anchor.getProtocol())) {
				String prefix = LANG_DIRECTORY.substring(1) + "/";
				JarURLConnection connection = (JarURLConnection) anchor.openConnection();
				connection.setUseCaches(false);
				try (JarFile jar = connection.getJarFile()) {
					for (JarEntry entry : Collections.list(jar.entries())) {
						if (entry.isDirectory() || !entry.getName().startsWith(prefix)) continue;
						addLanguage(shipped, entry.getName().substring(prefix.length()));
					}
				}
				return Set.copyOf(shipped);
			}
			Path directory = Path.of(anchor.toURI()).getParent();
			if (directory != null && Files.isDirectory(directory)) {
				try (Stream<Path> files = Files.list(directory)) {
					files.forEach(file -> addLanguage(shipped, file.getFileName().toString()));
				}
				return Set.copyOf(shipped);
			}
		} catch (Exception e) {
			LOGGER.debug("Could not list the bundled languages; unsupported regions fall back to en_us", e);
		}
		return Set.of();
	}

	private static void addLanguage(Set<String> shipped, String fileName) {
		if (!fileName.endsWith(LANGUAGE_FILE_SUFFIX)) return;
		shipped.add(fileName.substring(0, fileName.length() - LANGUAGE_FILE_SUFFIX.length()).toLowerCase(Locale.ROOT));
	}

	/** One immutable language table and its fallback-chain cache; the static instance is the shipped catalog, tests build their own. */
	static final class Catalog {
		private final Set<String> shipped;
		private final Map<String, Map<String, String>> fixedLanguages;
		private final Function<String, Map<String, String>> loader;
		private final Map<String, Map<String, String>> languages = new ConcurrentHashMap<>();
		private final Map<String, List<String>> chains = new ConcurrentHashMap<>();

		Catalog(Set<String> shipped, Map<String, Map<String, String>> fixedLanguages,
				Function<String, Map<String, String>> loader) {
			this.shipped = shipped;
			this.fixedLanguages = fixedLanguages;
			this.loader = loader;
		}

		Set<String> shipped() {
			return shipped;
		}

		Map<String, String> language(String code) {
			if (fixedLanguages != null) return fixedLanguages.getOrDefault(code, Map.of());
			return languages.computeIfAbsent(code, loader);
		}

		String lookup(String languageCode, String key) {
			if (languageCode != null && !languageCode.isBlank()) {
				for (String code : chain(languageCode.toLowerCase(Locale.ROOT))) {
					String value = language(code).get(key);
					if (value != null) return value;
				}
			}
			return language(FALLBACK_LANGUAGE).get(key);
		}

		private List<String> chain(String code) {
			return chains.computeIfAbsent(code, this::resolveChain);
		}

		/** The bundled languages one code resolves through, most specific first. */
		private List<String> resolveChain(String code) {
			String base = baseLanguage(code);
			LinkedHashSet<String> chain = new LinkedHashSet<>();
			chain.add(code);
			if (TRADITIONAL_CHINESE_CODES.contains(code)) chain.add("zh_tw");
			else {
				String preferred = PREFERRED_VARIANT.get(base);
				if (preferred != null) chain.add(preferred);
			}
			if (!base.equals(code)) chain.add(base);
			for (String shippedCode : shipped) {
				if (baseLanguage(shippedCode).equals(base) && !NON_FALLBACK_LANGUAGES.contains(shippedCode)) {
					chain.add(shippedCode);
				}
			}
			if (!PREFERRED_VARIANT.containsKey(base)) chain.add(base + "_" + base);
			return List.copyOf(chain);
		}

		private static String baseLanguage(String code) {
			int separator = code.indexOf('_');
			return separator < 0 ? code : code.substring(0, separator);
		}
	}
}
