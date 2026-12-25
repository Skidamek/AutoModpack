package pl.skidam.automodpack_core.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.l10n.LangCatalogFixture;

/** The packed build-time locale bundle must resolve every key exactly like the loose source JSON files. */
class L10nBundleTest {

	@Test
	void packedBundleMatchesLooseJsonForEveryLocaleAndFallbackChain() throws IOException {
		Path root = repoRoot();
		Path langDirectory = root.resolve("src/main/resources/assets/automodpack/lang");
		Path bundle = root.resolve("build/generated/lang/assets/automodpack/lang.zst");
		assertTrue(Files.isRegularFile(bundle), "Run :packLangBundle before this test: " + bundle);

		Map<String, Map<String, String>> locales = LangCatalogFixture.load().locales();
		L10n.Catalog loose = new L10n.Catalog(
				Set.copyOf(locales.keySet()), code -> locales.getOrDefault(code, Map.of()));
		L10n.Catalog packed;
		try (InputStream input = Files.newInputStream(bundle)) {
			packed = L10n.catalogFromBundle(input);
		}
		assertEquals(loose.shipped(), packed.shipped());
		try (Stream<Path> files = Files.list(langDirectory)) {
			assertEquals(
					files.filter(path -> path.getFileName().toString().endsWith(".json")).count(),
					loose.shipped().size());
		}

		Set<String> codes = new TreeSet<>(loose.shipped());
		for (String code : loose.shipped()) {
			int separator = code.indexOf('_');
			if (separator > 0) codes.add(code.substring(0, separator));
		}
		codes.addAll(
				Set.of(
						"pt", "es_uy", "de_at", "en_gb", "en_au", "zh", "zh_hans", "zh_hk", "zh_mo", "zh_hant", "zz_zz",
						"xx_yy"));
		Set<String> keys = new TreeSet<>();
		for (String code : loose.shipped()) keys.addAll(loose.language(code).keySet());
		keys.add("test.neverTranslated");

		for (String code : codes) {
			for (String key : keys) {
				assertEquals(loose.lookup(code, key), packed.lookup(code, key), () -> code + " " + key);
			}
		}

		assertEquals("Linha do tempo", packed.lookup("pt_br", "automodpack.stateHistory.title"));
		assertEquals("Cronologia", packed.lookup("pt_pt", "automodpack.stateHistory.title"));
	}

	private static Path repoRoot() {
		Path root = Path.of("").toAbsolutePath();
		while (root != null && !Files.isRegularFile(root.resolve("settings.gradle.kts"))) root = root.getParent();
		assertTrue(root != null, "run from the checkout");
		return root;
	}
}
