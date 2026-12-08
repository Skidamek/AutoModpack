package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Plural categories for each language family the pack ships. */

class PluralCategoryTest {

	@Test
	void pluralCategoriesFollowEachLanguageFamily() {
		for (String language : List.of("en", "de", "es", "hu", "xx", "")) {
			assertCategory(language, 0, PluralCategory.OTHER);
			assertCategory(language, 1, PluralCategory.ONE);
			assertCategory(language, 2, PluralCategory.OTHER);
			assertCategory(language, 21, PluralCategory.OTHER);
		}
		assertCategory("pl", 1, PluralCategory.ONE);
		assertCategory("pl", 2, PluralCategory.FEW);
		assertCategory("pl", 4, PluralCategory.FEW);
		for (int count : List.of(5, 11, 12, 13, 14, 21, 112, 23423412, 23423413, 23423414)) {
			assertCategory("pl", count, PluralCategory.MANY);
		}
		assertCategory("pl", 22, PluralCategory.FEW);
		assertCategory("pl", 23423422, PluralCategory.FEW);
		assertCategory("szl", 3, PluralCategory.FEW);
		assertCategory("szl", 5, PluralCategory.MANY);
		assertCategory("ru", 1, PluralCategory.ONE);
		assertCategory("ru", 2, PluralCategory.FEW);
		assertCategory("ru", 5, PluralCategory.MANY);
		assertCategory("ru", 11, PluralCategory.MANY);
		assertCategory("ru", 21, PluralCategory.ONE);
		assertCategory("ru", 22, PluralCategory.FEW);
		assertCategory("ru", 111, PluralCategory.MANY);
		assertCategory("ru", 121, PluralCategory.ONE);
		assertCategory("ru", 23423411, PluralCategory.MANY);
		assertCategory("ru", 23423421, PluralCategory.ONE);
		assertCategory("uk", 2, PluralCategory.FEW);
		assertCategory("uk", 12, PluralCategory.MANY);
		assertCategory("uk", 21, PluralCategory.ONE);
		assertCategory("fr", 0, PluralCategory.ONE);
		assertCategory("fr", 2, PluralCategory.OTHER);
		assertCategory("pt", 0, PluralCategory.ONE);
		assertCategory("zh", 1, PluralCategory.OTHER);
		assertCategory("zh", 5, PluralCategory.OTHER);
		assertCategory("ko", 3, PluralCategory.OTHER);
		assertCategory("pl_PL", 3, PluralCategory.FEW);
		assertCategory("pt-BR", 0, PluralCategory.ONE);
		assertCategory("zh_CN", 2, PluralCategory.OTHER);
	}

	private static void assertCategory(String language, long count, PluralCategory expected) {
		assertEquals(expected, PluralCategory.select(language, count), language + " count " + count);
	}
}
