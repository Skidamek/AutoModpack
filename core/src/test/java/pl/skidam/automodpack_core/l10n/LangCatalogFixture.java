package pl.skidam.automodpack_core.l10n;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** Loads the loose lang files once for every locale-wide catalog test. */
public final class LangCatalogFixture {
	public static final String ENGLISH = "en_us";
	private static final String LANG_DIRECTORY = "src/main/resources/assets/automodpack/lang";
	/** The Java format specifier L10n scans for, with the conversion in group 3. */
	private static final Pattern FORMAT_SPEC = Pattern.compile("%(\\d+\\$)?[-#0 +]*\\d*(\\.\\d+)?([a-zA-Z%])");

	private static volatile LangCatalogFixture cached;
	private final Map<String, Map<String, String>> locales;
	private final Set<String> pluralBases;

	private LangCatalogFixture(Map<String, Map<String, String>> locales) {
		this.locales = locales;
		this.pluralBases = pluralBases(locales.get(ENGLISH));
	}

	public static LangCatalogFixture load() throws IOException {
		LangCatalogFixture fixture = cached;
		if (fixture != null) return fixture;
		synchronized (LangCatalogFixture.class) {
			if (cached == null) cached = new LangCatalogFixture(loadLocales(langDirectory()));
			return cached;
		}
	}

	public Map<String, Map<String, String>> locales() {
		return locales;
	}

	public Map<String, String> english() {
		return locales.get(ENGLISH);
	}

	public Set<String> pluralBases() {
		return pluralBases;
	}

	public static int formatArgumentCount(String value) {
		int count = 0;
		Matcher matcher = FORMAT_SPEC.matcher(value);
		while (matcher.find()) {
			char conversion = matcher.group(3).charAt(0);
			if (conversion != '%' && conversion != 'n') count++;
		}
		return count;
	}

	private static Path langDirectory() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = root.getParent();
		if (root == null) {
			throw new IllegalStateException(
					"Could not locate the repository root (settings.gradle.kts) from " + Path.of("").toAbsolutePath());
		}
		Path directory = root.resolve(LANG_DIRECTORY);
		if (!Files.isDirectory(directory)) throw new IllegalStateException("Missing lang catalogs at " + directory);
		return directory;
	}

	private static Map<String, Map<String, String>> loadLocales(Path directory) throws IOException {
		Map<String, Map<String, String>> locales = new TreeMap<>();
		try (Stream<Path> files = Files.list(directory)) {
			for (Path file : files.filter(path -> path.getFileName().toString().endsWith(".json")).toList()) {
				String fileName = file.getFileName().toString();
				String code = fileName.substring(0, fileName.length() - ".json".length());
				Map<String, String> entries = new LinkedHashMap<>();
				try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
					JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
					for (var entry : json.entrySet()) entries.put(entry.getKey(), entry.getValue().getAsString());
				}
				locales.put(code, Collections.unmodifiableMap(entries));
			}
		}
		return Collections.unmodifiableMap(locales);
	}

	private static Set<String> pluralBases(Map<String, String> english) {
		Set<String> bases = new TreeSet<>();
		if (english != null) {
			for (String key : english.keySet()) {
				if (key.endsWith(".one")) bases.add(key.substring(0, key.length() - ".one".length()));
			}
		}
		return Collections.unmodifiableSet(bases);
	}
}
