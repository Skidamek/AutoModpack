package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.CurseForgeFile;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.PublicFile;

/** Which platform references an export may write into a file that outlives this process. */
class PublicFilesTest {
	private static final String SHA1 = "a".repeat(40);
	private static final String MODRINTH_URL = "https://cdn.modrinth.com/data/p/versions/v/a.jar";
	private static final String CURSEFORGE_URL = "https://edge.forgecdn.net/files/1/2/a.jar";
	private static final CurseForgeFile CURSEFORGE_FILE = new CurseForgeFile(7, 70, 6, "a.jar");

	@TempDir
	Path directory;

	@Test
	void modrinthsLinkWinsWheneverBothServeTheFile() throws Exception {
		try (PlatformCache cache = cache("both")) {
			// The download path shuffles its sources, so one lucky order proves nothing.
			for (int attempt = 0; attempt < 32; attempt++) {
				assertEquals(
						Map.of(SHA1, new PublicFile(MODRINTH_URL, CURSEFORGE_FILE)),
						files(cache, lookups(List.of(modrinth()), List.of(curseForge(CURSEFORGE_URL)))));
			}
		}
	}

	@Test
	void aFileItsCurseForgeAuthorKeepsOutOfOtherAppsHasNoLinkButKeepsItsIds() throws Exception {
		try (PlatformCache cache = cache("opted-out")) {
			Map<String, PublicFile> onlyIds = Map.of(SHA1, new PublicFile(null, CURSEFORGE_FILE));
			assertEquals(onlyIds, files(cache, lookups(List.of(), List.of(curseForge(null)))));
			assertEquals(
					onlyIds, files(cache, lookups(List.of(), List.of(curseForge("https://edge.forgecdn.net/a b.jar")))),
					"a launcher could not parse the address either");
		}
	}

	@Test
	void aFileCurseForgeWithdrewOrDidNotDescribeHasNoIds() {
		for (CurseForgeAPI match : List.of(
				new CurseForgeAPI(CURSEFORGE_URL, "1.0.0", "a.jar", "3", SHA1, 7, 0, 6, null),
				new CurseForgeAPI(CURSEFORGE_URL, "1.0.0", "a.jar", "3", SHA1, 7, 70, 0, null))) {
			assertEquals(
					Map.of(SHA1, new PublicFile(CURSEFORGE_URL, null)),
					files(null, lookups(List.of(), List.of(match))));
		}
	}

	@Test
	void aLiveAnswerBeatsTheCacheAndOnlyAnUnreachablePlatformFallsBackToIt() throws Exception {
		try (PlatformCache cache = cache("cached")) {
			cache.putModrinth(SHA1, modrinth(), null);
			cache.putCurseForge(SHA1, curseForge(CURSEFORGE_URL));
			assertEquals(
					Map.of(), files(cache, lookups(List.of(), List.of())),
					"both platforms answered that the file is gone, whatever the cache remembers");
			assertEquals(
					Map.of(SHA1, new PublicFile(CURSEFORGE_URL, null)), files(cache, lookups(List.of(), null)),
					"the cache holds no ids");
			assertEquals(Map.of(SHA1, new PublicFile(MODRINTH_URL, null)), files(cache, lookups(null, null)));
		}
		assertEquals(Map.of(), files(null, lookups(null, null)), "offline without a cache, everything is embedded");
	}

	private Map<String, PublicFile> files(PlatformCache cache, FetchManager.Lookups lookups) {
		return PlatformSourceLookup.resolving(cache, lookups)
				.publicFiles(List.of(new PlatformSourceLookup.Query(SHA1, 3, directory.resolve("absent"), "12345")));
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
		return new CurseForgeAPI(
				url, "1.0.0", "a.jar", "3", SHA1, 7, 70, 6, "https://www.curseforge.com/minecraft/mc-mods/a");
	}
}
