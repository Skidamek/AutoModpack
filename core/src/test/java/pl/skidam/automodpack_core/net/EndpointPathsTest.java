package pl.skidam.automodpack_core.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class EndpointPathsTest {

	@ParameterizedTest
	@CsvSource({"'', ''", "'   ', ''", "'/', ''", "'my-pack', '/my-pack'", "'/my-pack', '/my-pack'",
			"'/my-pack/', '/my-pack'", "'v/1.4.0-12', '/v/1.4.0-12'",
			"'/v/1.4.0-mc1.21_1~rc1/', '/v/1.4.0-mc1.21_1~rc1'"})
	void normalizesValidPaths(String input, String expected) {
		assertEquals(expected, EndpointPaths.normalize(input));
	}

	@Test
	void normalizeOrNullReturnsNullForRoot() {
		assertNull(EndpointPaths.normalizeOrNull(null));
		assertNull(EndpointPaths.normalizeOrNull(""));
		assertNull(EndpointPaths.normalizeOrNull("/"));
		assertEquals("/pack", EndpointPaths.normalizeOrNull("pack/"));
	}

	@ParameterizedTest
	@ValueSource(strings = {"//", "//pack", "/pack//sub", "/pack//", "/.", "/..", "/a/../b", "/a/./b", "/a\\b",
			"/my pack", "/pack?a=1", "/pack#frag", "/pack%20name", "/pack\r\nX-Injected: 1", "/pack:80",
			"/v/1.4.0+mc1.21"})
	void rejectsUnsafePaths(String invalid) {
		assertThrows(IllegalArgumentException.class, () -> EndpointPaths.normalize(invalid));
	}

	@Test
	void rejectsOverlongPaths() {
		String tooLong = "/" + "a".repeat(256);
		assertThrows(IllegalArgumentException.class, () -> EndpointPaths.normalize(tooLong));
	}

	@Test
	void requiresHttpModeForNonEmptyPaths() {
		EndpointPaths.requireHttpForPaths(ModpackConnectionMode.HTTP, "/pack", "/v/1");
		EndpointPaths.requireHttpForPaths(ModpackConnectionMode.HOLEPUNCH, null, "");
		EndpointPaths.requireHttpForPaths(ModpackConnectionMode.MAGIC, "", null);
		assertThrows(
				IllegalArgumentException.class,
				() -> EndpointPaths.requireHttpForPaths(ModpackConnectionMode.HOLEPUNCH, "/pack", null));
		assertThrows(
				IllegalArgumentException.class,
				() -> EndpointPaths.requireHttpForPaths(ModpackConnectionMode.MAGIC, null, "/v/1"));
	}

	@Test
	void composesRequestPathsForAllFourLayouts() {
		String sha1 = "0123456789abcdef0123456789abcdef01234567";
		// 1. Root
		assertEquals("/objects/" + sha1, EndpointPaths.objectRequestPath("", sha1));
		assertEquals("/head", EndpointPaths.documentRequestPath("", "", "head"));
		// 2. General subpath (e.g. GitHub Pages project site)
		assertEquals("/my-pack/objects/" + sha1, EndpointPaths.objectRequestPath("/my-pack", sha1));
		assertEquals("/my-pack/head", EndpointPaths.documentRequestPath("/my-pack", "", "head"));
		// 3. Multi-version at domain root
		assertEquals("/objects/" + sha1, EndpointPaths.objectRequestPath("", sha1));
		assertEquals("/v/1.4.0-12/head", EndpointPaths.documentRequestPath("", "/v/1.4.0-12", "head"));
		// 4. Multi-version under subpath
		assertEquals("/my-pack/objects/" + sha1, EndpointPaths.objectRequestPath("/my-pack", sha1));
		assertEquals("/my-pack/v/1.4.0-12/head", EndpointPaths.documentRequestPath("/my-pack", "/v/1.4.0-12", "head"));
	}
}
