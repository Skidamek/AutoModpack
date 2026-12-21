package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which platform links an export may write into a file that outlives this process. */
class PlatformDownloadUrlsTest {
	private static final String SHA1 = "a".repeat(40);
	private static final String MODRINTH_URL = "https://cdn.modrinth.com/data/p/versions/v/a.jar";
	private static final String CURSEFORGE_URL = "https://edge.forgecdn.net/files/1/2/a.jar";

	@TempDir
	Path directory;

	@Test
	void modrinthComesFirstWheneverBothServeTheFile() throws Exception {
		try (PlatformCache cache = cache("both")) {
			// The download path shuffles its sources, so one lucky order proves nothing.
			for (int attempt = 0; attempt < 32; attempt++) {
				assertEquals(
						Map.of(SHA1, List.of(MODRINTH_URL, CURSEFORGE_URL)),
						urls(cache, lookups(List.of(modrinth()), List.of(curseForge(CURSEFORGE_URL)))));
			}
		}
	}

	@Test
	void aFileItsCurseForgeAuthorKeepsOutOfOtherAppsHasNoLink() throws Exception {
		try (PlatformCache cache = cache("opted-out")) {
			assertEquals(Map.of(), urls(cache, lookups(List.of(), List.of(curseForge(null)))));
			assertEquals(
					Map.of(), urls(cache, lookups(List.of(), List.of(curseForge("https://edge.forgecdn.net/a b.jar")))),
					"a launcher could not parse the address either");
		}
	}

	@Test
	void aLiveAnswerBeatsTheCacheAndOnlyAnUnreachablePlatformFallsBackToIt() throws Exception {
		try (PlatformCache cache = cache("cached")) {
			cache.putModrinth(SHA1, modrinth(), null);
			cache.putCurseForge(SHA1, curseForge(CURSEFORGE_URL));
			assertEquals(
					Map.of(), urls(cache, lookups(List.of(), List.of())),
					"both platforms answered that the file is gone, whatever the cache remembers");
			assertEquals(Map.of(SHA1, List.of(CURSEFORGE_URL)), urls(cache, lookups(List.of(), null)));
			assertEquals(Map.of(SHA1, List.of(MODRINTH_URL, CURSEFORGE_URL)), urls(cache, lookups(null, null)));
		}
		assertEquals(Map.of(), urls(null, lookups(null, null)), "offline without a cache, everything is embedded");
	}

	private Map<String, List<String>> urls(PlatformCache cache, FetchManager.Lookups lookups) {
		return PlatformSourceLookup.resolving(cache, lookups)
				.downloadUrls(List.of(new PlatformSourceLookup.Query(SHA1, 3, directory.resolve("absent"), "12345")));
	}

	private PlatformCache cache(String name) throws Exception {
		return new PlatformCache(directory.resolve(name + ".bin"));
	}

	private static FetchManager.Lookups lookups(List<ModrinthAPI> modrinth, List<CurseForgeAPI> curseForge) {
		return new FetchManager.Lookups(sha1s -> modrinth, ids -> Map.of("project", "slug"), hashes -> curseForge);
	}

	private static ModrinthAPI modrinth() {
		return new ModrinthAPI("project", MODRINTH_URL, "1.0.0", "a.jar", 3, SHA1);
	}

	private static CurseForgeAPI curseForge(String url) {
		return new CurseForgeAPI(url, "1.0.0", "a.jar", "3", SHA1, 7, "https://www.curseforge.com/minecraft/mc-mods/a");
	}
}
