package pl.skidam.automodpack_core.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformCache;
import pl.skidam.automodpack_core.text.L10n;

/** Change-set folding, browser projection, platform references, and the bundled L10n table that renders them. */

class ChangeTextTest {

	@TempDir
	Path temporaryDirectory;

	private static final String OLD_HASH = "2222222222222222222222222222222222222222";

	private static final String NEW_HASH = "1111111111111111111111111111111111111111";

	private static final String MODRINTH_PAGE = "https://modrinth.com/mod/example";

	private static final String CURSEFORGE_PAGE = "https://www.curseforge.com/minecraft/mc-mods/example";

	@Test
	void foldsLogicalPathWithoutDroppingPhysicalOccurrencesOrReferences() {
		ChangeSet changes = ChangeSet.of(List.of(change("config/shared.json", ChangeSet.Kind.REMOVED, "PROJECTION", null, OLD_HASH, List.of("https://old.example")),
				change("config/shared.json", ChangeSet.Kind.ADDED, "GAME_DIR", NEW_HASH, null, List.of("https://new.example"))));
		assertEquals(ChangeSet.Kind.MODIFIED, changes.changes().get(0).kind());
		assertEquals(List.of("GAME_DIR", "PROJECTION"), occurrences(changes).stream().map(ChangeSet.Occurrence::location).toList());
		assertEquals(List.of("https://new.example", "https://old.example"), occurrences(changes).stream().flatMap(occurrence -> occurrence.references().stream()).toList());
		assertEquals(new ChangeSet.Summary(0, 1, 0, 0, 0, 0, 0), changes.summary());
	}

	@Test
	void addsReferencesWithoutMutatingTheOriginalSet() {
		ChangeSet original = ChangeSet.of(List.of(change("mods/example.jar", ChangeSet.Kind.MODIFIED, "GAME_DIR", OLD_HASH, NEW_HASH, List.of())));
		ChangeSet enriched = original.withReferences((location, path) -> List.of("https://example.invalid", "https://example.invalid"));
		assertEquals(List.of(), occurrences(original).get(0).references());
		assertEquals(List.of("https://example.invalid"), occurrences(enriched).get(0).references());
		assertThrows(UnsupportedOperationException.class, () -> enriched.changes().add(null));
	}

	@Test
	void occurrenceValidatesHashesSizesAndContentKind() {
		ChangeSet.Occurrence absent = new ChangeSet.Occurrence("GAME_DIR", "mods/example.jar", 12, null, OLD_HASH, NEW_HASH, null, List.of(), List.of());
		assertNull(absent.beforeSize());
		assertEquals("mod", absent.contentKind());
		ChangeSet.Occurrence known = new ChangeSet.Occurrence("GAME_DIR", "mods/example.jar", 12, 12L, null, OLD_HASH, NEW_HASH, List.of(), List.of());
		assertEquals(12L, known.beforeSize());
		assertEquals(List.of("https://example.invalid"), known.withReferences(List.of("https://example.invalid")).references());
		assertThrows(IllegalArgumentException.class, () -> new ChangeSet.Occurrence("GAME_DIR", "mods/example.jar", 12, -1L, null, OLD_HASH, NEW_HASH, List.of(), List.of()));
		assertThrows(IllegalArgumentException.class, () -> new ChangeSet.Occurrence("GAME_DIR", "mods/example.jar", 12, null, "not-a-hash", NEW_HASH, null, List.of(), List.of()));
	}

	@Test
	void treeKeepsOnlyMatchingAncestorsAndAggregatesKinds() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes(), ChangeBrowserProjection.Mode.TREE,
				new ChangeBrowserProjection.Filter("SUB", Set.of("CONFIG"), Set.of("main"), null));
		assertEquals(List.of("config", "config/sub", "config/sub/changed.json"), paths(projection));
		ChangeBrowserProjection.FolderRow folder = (ChangeBrowserProjection.FolderRow) projection.rows().get(1);
		assertEquals(1, folder.aggregate().fileCount());
		assertEquals(8, folder.aggregate().byteCount());
		assertEquals(new ChangeBrowserProjection.KindAggregate(1, 8), folder.aggregate().forKind(ChangeSet.Kind.MODIFIED));
		assertEquals(1, projection.total().fileCount());
	}

	@Test
	void listUsesTheSameFilterAndDoesNotExposeTreeAncestors() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes(), ChangeBrowserProjection.Mode.LIST,
				new ChangeBrowserProjection.Filter("", Set.of(), Set.of("optional"), null));
		ChangeBrowserProjection.FileRow row = projection.files().get(0);
		assertEquals("mods/removed.jar", row.path());
		assertEquals(0, row.depth());
		assertEquals(Set.of("mod"), row.contentKinds());
		assertEquals(Set.of("optional"), row.features());
		assertEquals(ChangeSet.Kind.REMOVED, row.kind());
	}

	@Test
	void catalogueChangesUseTheSameProjectionAsDiffChanges() {
		ChangeSet catalogue = ChangeSet.catalogue(manifest(Map.of("mods/example.jar", new GroupManifest.GroupFile(5, false, NEW_HASH, null))));
		ChangeBrowserProjection.FileRow row = ChangeBrowserProjection.project(catalogue, ChangeBrowserProjection.Mode.LIST).files().get(0);
		assertEquals(ChangeSet.Kind.PRESERVED, row.kind());
		assertEquals(Set.of("mod"), row.contentKinds());
		assertEquals(new ChangeBrowserProjection.KindAggregate(1, 5),
				ChangeBrowserProjection.project(catalogue, ChangeBrowserProjection.Mode.TREE).total().forKind(ChangeSet.Kind.PRESERVED));
	}

	@Test
	void infersPathContentKindWhenAProducerHasNoExplicitType() {
		assertEquals(Set.of("config"), row("config/options.json", ChangeSet.Kind.MODIFIED).contentKinds());
		assertEquals(Set.of("mod"), row("mods/example.jar", ChangeSet.Kind.ADDED).contentKinds());
	}

	@Test
	void projectionsAndFiltersAreImmutable() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes(), ChangeBrowserProjection.Mode.TREE);
		assertThrows(UnsupportedOperationException.class, () -> projection.rows().clear());
		assertThrows(UnsupportedOperationException.class, () -> projection.total().byKind().clear());
	}

	@Test
	void treeCollapseKeepsTheFolderAndFullTotals() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes(), ChangeBrowserProjection.Mode.TREE);
		ChangeBrowserProjection.Projection collapsed = projection.collapse(Set.of("config"));
		assertEquals(List.of("config", "mods", "mods/removed.jar", "resourcepacks", "resourcepacks/kept.zip"), paths(collapsed));
		assertEquals(projection.total(), collapsed.total());
	}

	@Test
	void metadataEffectsRemainVisibleWithoutFileChanges() {
		ChangeSet changes = ChangeSet.empty().withEffects(List.of(new ChangeSet.Effect("pack.modified", "modpackName")));
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes, ChangeBrowserProjection.Mode.TREE);
		assertEquals(List.of(new ChangeSet.Effect("pack.modified", "modpackName")), projection.effects().stream().map(ChangeBrowserProjection.EffectRow::effect).toList());
		assertEquals(1, projection.rows().size());
	}

	@Test
	void sourceFilterSeparatesPublishedOccurrencesFromUnreferencedJars() {
		ChangeSet changes = ChangeSet.of(List.of(change("mods/published.jar", ChangeSet.Kind.PRESERVED, "mod", List.of("https://modrinth.com/mod/example")),
				change("mods/custom.jar", ChangeSet.Kind.PRESERVED, "mod", List.of()), change("config/kept.cfg", ChangeSet.Kind.PRESERVED, "config", List.of())));
		assertEquals(List.of("mods/published.jar"),
				paths(ChangeBrowserProjection.project(changes, ChangeBrowserProjection.Mode.LIST, new ChangeBrowserProjection.Filter("", Set.of(), Set.of(), Boolean.TRUE))));
		assertEquals(List.of("mods/custom.jar"),
				paths(ChangeBrowserProjection.project(changes, ChangeBrowserProjection.Mode.LIST, new ChangeBrowserProjection.Filter("", Set.of(), Set.of(), Boolean.FALSE))));
	}

	@Test
	void groupedModePutsOneSectionBeforeEachKindInReadingOrder() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(changes(), ChangeBrowserProjection.Mode.GROUPED);
		assertEquals(List.of("section/added", "config/added.json", "section/modified", "config/sub/changed.json", "section/removed", "mods/removed.jar", "section/preserved",
				"resourcepacks/kept.zip"), paths(projection));
		ChangeBrowserProjection.SectionRow added = (ChangeBrowserProjection.SectionRow) projection.rows().get(0);
		assertEquals(ChangeSet.Kind.ADDED, added.kind());
		assertEquals(1, added.count());
	}

	@Test
	void groupedModeStaysFlatWhenEveryFileSharesOneKindOrIsLabelled() {
		ChangeSet catalogue = ChangeSet.catalogue(manifest(Map.of("mods/example.jar", new GroupManifest.GroupFile(5, false, NEW_HASH, null))));
		assertEquals(List.of("mods/example.jar"), paths(ChangeBrowserProjection.project(catalogue, ChangeBrowserProjection.Mode.GROUPED)));
		ChangeSet added = ChangeSet.of(List.of(change("config/added.json", ChangeSet.Kind.ADDED, "main", 4, "config")));
		assertEquals(List.of("section/added", "config/added.json"), paths(ChangeBrowserProjection.project(added, ChangeBrowserProjection.Mode.GROUPED)));
	}

	@Test
	void ignoresDeletedCurseForgePlaceholderPages() throws Exception {
		try (PlatformCache cache = PlatformCache.open(temporaryDirectory)) {
			cache.putModrinth(NEW_HASH, new ModrinthAPI("example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1, NEW_HASH), MODRINTH_PAGE);
			cache.putCurseForge(NEW_HASH, new CurseForgeAPI("https://edge.forgecdn.net/file.jar", "1", "example.jar", "1", NEW_HASH, 1318792,
					"https://www.curseforge.com/minecraft/mc-mods/project-1318792"));
			ChangeSet referenced = PlatformReferences.withCachedReferences(catalogue(), cache);
			assertEquals(List.of(MODRINTH_PAGE), occurrences(referenced).get(0).references());
			assertNull(cache.getAll(List.of(NEW_HASH)).get(NEW_HASH).curseforge().projectPageUrl());
		}
	}

	@Test
	void attachesCachedPagesWhenACatalogueOccurrenceHasOnlyAnAfterHash() throws Exception {
		try (PlatformCache cache = PlatformCache.open(temporaryDirectory)) {
			cache.putModrinth(NEW_HASH, new ModrinthAPI("example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1, NEW_HASH), MODRINTH_PAGE);
			cache.putCurseForge(NEW_HASH, new CurseForgeAPI("https://edge.forgecdn.net/file.jar", "1", "example.jar", "1", NEW_HASH, 12, CURSEFORGE_PAGE));
			assertEquals(List.of(MODRINTH_PAGE, CURSEFORGE_PAGE), occurrences(PlatformReferences.withCachedReferences(catalogue(), cache)).get(0).references());
		}
	}

	@Test
	void diffOccurrencesLookUpTheirAfterHashButRemovalsKeepTheirBeforeHash() throws Exception {
		try (PlatformCache cache = PlatformCache.open(temporaryDirectory)) {
			cache.putModrinth(NEW_HASH, new ModrinthAPI("example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1, NEW_HASH), MODRINTH_PAGE);
			ChangeSet edited = PlatformReferences.withCachedReferences(ChangeSet.of(List.of(change("mods/example.jar", ChangeSet.Kind.MODIFIED, "diff", OLD_HASH, NEW_HASH, List.of()))),
					temporaryDirectory);
			assertEquals(List.of(MODRINTH_PAGE), occurrences(edited).get(0).references(), "an edited file resolves through its new bytes");
			ChangeSet removed = PlatformReferences.withCachedReferences(ChangeSet.of(List.of(change("mods/example.jar", ChangeSet.Kind.REMOVED, "diff", NEW_HASH, null, List.of()))),
					temporaryDirectory);
			assertEquals(List.of(MODRINTH_PAGE), occurrences(removed).get(0).references(), "a removed file still answers through its old bytes");
		}
	}

	@Test
	void editedAfterHashWithoutAHitDoesNotInheritBeforeHashPages() throws Exception {
		try (PlatformCache cache = PlatformCache.open(temporaryDirectory)) {
			cache.putModrinth(NEW_HASH, new ModrinthAPI("example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1, NEW_HASH), MODRINTH_PAGE);
			ChangeSet referenced = PlatformReferences.withCachedReferences(
					ChangeSet.of(List.of(change("mods/example.jar", ChangeSet.Kind.MODIFIED, "diff", NEW_HASH, OLD_HASH, List.of()))), temporaryDirectory);
			assertEquals(List.of(), occurrences(referenced).get(0).references());
		}
	}

	@ParameterizedTest(name = "{0}: {1} -> {2}")
	@MethodSource("l10nCases")
	void resolvesThroughTheBundledLanguageChain(String language, String key, String expected) {
		assertEquals(expected, L10n.get(language, key));
	}

	static Stream<Arguments> l10nCases() {
		return Stream.of(Arguments.of("xx_yy", "test.shared", "shared xx_yy"), Arguments.of("xx_zz", "test.shared", "shared xx_yy"), Arguments.of("de_at", "test.shared", "shared de_de"),
				Arguments.of("es_uy", "test.shared", "shared es_es"), Arguments.of("pl", "test.shared", "shared pl_pl"), Arguments.of("en_gb", "test.shared", "shared english"),
				Arguments.of("en_au", "test.shared", "shared english"), Arguments.of("en", "test.shared", "shared english"), Arguments.of("en_pt", "test.shared", "shared pirate"),
				Arguments.of("zh_tw", "test.shared", "shared zh_tw"), Arguments.of("zh_hk", "test.shared", "shared zh_tw"), Arguments.of("zh_mo", "test.shared", "shared zh_tw"),
				Arguments.of("zh_hant", "test.shared", "shared zh_tw"), Arguments.of("zh_cn", "test.shared", "shared zh_cn"), Arguments.of("zh_sg", "test.shared", "shared zh_cn"),
				Arguments.of("zh_hans", "test.shared", "shared zh_cn"), Arguments.of("zh", "test.shared", "shared zh_cn"), Arguments.of("xx_yy", "test.onlyEnglish", "only english"),
				Arguments.of("xx_zz", "test.onlyEnglish", "only english"), Arguments.of("xx_zz", "test.neverTranslated", "test.neverTranslated"),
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

	private static final Pattern KEY_IN_SOURCE = Pattern.compile("\"(automodpack\\.[A-Za-z0-9_.]+)\"");

	private static final Pattern OUR_KEY_TO_VANILLA_TRANSLATION = Pattern.compile("VersionedText\\.translatable\\([^)\"]*\"(automodpack\\.[A-Za-z0-9_.]+)\"");

	private static final Set<String> NOT_LANG_KEYS = Set.of("automodpack.autotest.fastTimers", "automodpack.autotest.gamedir", "automodpack.autotest.port", "automodpack.autotest.render",
			"automodpack.autotest.token", "automodpack.data.root");

	@Test
	void everyKeyInCodeResolvesFromTheBundledLangTable() throws IOException {
		Path root = repoRoot();
		Assumptions.assumeTrue(root != null, "run from the checkout root");
		Map<String, String> english = englishKeys(root);
		List<String> unresolved = keysInSources(root).stream().filter(key -> !NOT_LANG_KEYS.contains(key))
				.filter(key -> !english.containsKey(key) && english.keySet().stream().noneMatch(existing -> existing.startsWith(key.endsWith(".") ? key : key + "."))).toList();
		assertTrue(unresolved.isEmpty(), () -> "Keys used in code but missing from en_us.json (every locale renders these raw): " + unresolved);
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
				for (Path path : files.filter(file -> file.getFileName().toString().endsWith(".java") && underSources(file)).toList()) {
					Matcher matcher = OUR_KEY_TO_VANILLA_TRANSLATION.matcher(Files.readString(path, StandardCharsets.UTF_8));
					while (matcher.find()) sites.add(path.getFileName() + ": " + matcher.group(1));
				}
			}
		}
		assertTrue(sites.isEmpty(), () -> "Call sites passing automodpack.* keys to vanilla translatable (renders as the raw key): " + sites);
	}

	private static Path repoRoot() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isDirectory(root.resolve("versions"))) root = root.getParent();
		return root;
	}

	private static Map<String, String> englishKeys(Path root) throws IOException {
		try (InputStream input = Files.newInputStream(root.resolve("src/main/resources/assets/automodpack/lang/en_us.json"))) {
			JsonObject json = JsonParser.parseReader(new InputStreamReader(input, StandardCharsets.UTF_8)).getAsJsonObject();
			Map<String, String> keys = new HashMap<>();
			for (var entry : json.entrySet()) keys.put(entry.getKey(), entry.getValue().getAsString());
			return keys;
		}
	}

	private static List<String> keysInSources(Path root) throws IOException {
		List<String> keys = new ArrayList<>();
		for (String module : List.of("src", "core", "loader")) {
			Path tree = root.resolve(module);
			if (!Files.isDirectory(tree)) continue;
			try (Stream<Path> files = Files.walk(tree)) {
				for (Path path : files.filter(file -> file.getFileName().toString().endsWith(".java") && underSources(file)).toList()) {
					Matcher matcher = KEY_IN_SOURCE.matcher(Files.readString(path, StandardCharsets.UTF_8));
					while (matcher.find()) if (!keys.contains(matcher.group(1))) keys.add(matcher.group(1));
				}
			}
		}
		return keys.stream().distinct().sorted().toList();
	}

	private static boolean underSources(Path path) {
		String normalized = path.toString().replace('\\', '/');
		return normalized.contains("/src/main/java/") && !normalized.contains("/build/") && !normalized.contains("/versions/");
	}

	private static ChangeSet changes() {
		return ChangeSet.of(List.of(change("config/sub/changed.json", ChangeSet.Kind.MODIFIED, "main", 8, "config"), change("config/added.json", ChangeSet.Kind.ADDED, "main", 4, "config"),
				change("mods/removed.jar", ChangeSet.Kind.REMOVED, "optional", 3, "mod"), change("resourcepacks/kept.zip", ChangeSet.Kind.PRESERVED, "main", 9, "resourcepack")));
	}

	private static ChangeSet catalogue() {
		return ChangeSet.catalogue(manifest(Map.of("mods/example.jar", new GroupManifest.GroupFile(1, false, NEW_HASH, null))));
	}

	private static GroupManifest manifest(Map<String, GroupManifest.GroupFile> files) {
		GroupManifest.Group group = new GroupManifest.Group("Main", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(files));
		return new GroupManifest("pack", "Pack", "1", "fabric", "1", "1.21", Map.of(), new TreeMap<>(Map.of("main", group)));
	}

	private static ChangeSet.Change change(String path, ChangeSet.Kind kind, String location, String beforeHash, String afterHash, List<String> references) {
		return new ChangeSet.Change(path, kind, List.of(new ChangeSet.Occurrence(location, path, 4, null, beforeHash, afterHash, null, List.of(), references)));
	}

	private static ChangeSet.Change change(String path, ChangeSet.Kind kind, String group, long size, String contentKind) {
		return new ChangeSet.Change(path, kind, List.of(new ChangeSet.Occurrence("catalogue", path, size, null, null, NEW_HASH, contentKind, List.of(group), List.of())));
	}

	private static ChangeSet.Change change(String path, ChangeSet.Kind kind, String contentKind, List<String> references) {
		return new ChangeSet.Change(path, kind, List.of(new ChangeSet.Occurrence("catalogue", path, 8, null, null, NEW_HASH, contentKind, List.of("main"), references)));
	}

	private static ChangeBrowserProjection.FileRow row(String path, ChangeSet.Kind kind) {
		ChangeSet.Change change = new ChangeSet.Change(path, kind, List.of(new ChangeSet.Occurrence("projection", path, 3, null, null, null, null, List.of(), List.of())));
		return new ChangeBrowserProjection.FileRow(change.logicalPath(), 0, change.kind(), change.occurrences());
	}

	private static List<String> paths(ChangeBrowserProjection.Projection projection) {
		return projection.rows().stream().map(ChangeBrowserProjection.Row::path).toList();
	}

	private static List<ChangeSet.Occurrence> occurrences(ChangeSet changes) {
		return changes.changes().get(0).occurrences();
	}
}
