package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.Availability;

/** A host may leave a file to the player's browser only when CurseForge has a page that downloads it, and the client must find that page. */
class ManualDownloadLookupTest {
	private static final String SHA1 = "a".repeat(40);
	private static final String PAGE = "https://www.curseforge.com/minecraft/mc-mods/optout";
	private static final String DOWNLOAD = PAGE + "/download/999";

	@TempDir
	Path root;

	@Test
	void theExactLinkSurvivesTheCache() throws Exception {
		Path file = root.resolve("cache.bin");
		try (PlatformCache cache = new PlatformCache(file)) {
			assertLink(DOWNLOAD, lookup(cache, List.of(optOut(999, 6, PAGE))));
			assertLink(DOWNLOAD, lookup(cache, null));
		}
		try (PlatformCache reopened = new PlatformCache(file)) {
			assertLink(DOWNLOAD, lookup(reopened, null));
		}
	}

	@Test
	void aMatchCachedWithoutItsProjectIsAskedAgain() throws Exception {
		try (PlatformCache cache = new PlatformCache(root.resolve("cache.bin"))) {
			assertLink(null, lookup(cache, List.of(optOut(999, 0, null))));
			FetchManager offline = lookup(cache, null);
			assertTrue(offline.listedOn(SHA1, DownloadSource.Provider.CURSEFORGE), "the cached match still counts");
			assertLink(DOWNLOAD, lookup(cache, List.of(optOut(999, 6, PAGE))));
		}
	}

	@Test
	void eachCurseForgeAnswerHasOneVerdict() throws Exception {
		assertEquals(Availability.BROWSER, verdict(null, List.of(), List.of(optOut(999, 6, PAGE))));
		assertEquals(Availability.WITHDRAWN, verdict(null, List.of(), List.of(optOut(0, 6, PAGE))));
		assertEquals(Availability.WITHDRAWN, verdict(null, List.of(), List.of(optOut(999, 6, null))));
		assertEquals(Availability.UNLISTED, verdict(null, List.of(), List.of()));
		assertNull(verdict(null, List.of(), List.of(optOut(999, 0, null))), "CurseForge did not describe the project");
		assertNull(verdict(null, List.of(), null));
		assertNull(verdict(null, null, List.of()), "Modrinth could still have it");
		assertEquals(Availability.BROWSER, verdict(null, null, List.of(optOut(999, 6, PAGE))));
	}

	@Test
	void anOutageKeepsTheLastVerdictUntilThePlatformsAnswerAgain() throws Exception {
		Path file = root.resolve("cache.bin");
		try (PlatformCache cache = new PlatformCache(file)) {
			assertNull(verdict(cache, null, null));
			assertEquals(Availability.UNLISTED, verdict(cache, List.of(), List.of()));
		}
		try (PlatformCache reopened = new PlatformCache(file)) {
			assertEquals(Availability.UNLISTED, verdict(reopened, null, null));
			assertEquals(Availability.WITHDRAWN, verdict(reopened, List.of(), List.of(optOut(0, 6, PAGE))));
			assertEquals(Availability.WITHDRAWN, verdict(reopened, List.of(), null));
			assertEquals(Availability.UNLISTED, verdict(reopened, List.of(), List.of()));
		}
	}

	private Availability verdict(PlatformCache cache, List<ModrinthAPI> modrinth, List<CurseForgeAPI> curseForge)
			throws Exception {
		Path object = Files.writeString(root.resolve("object"), "0123456789");
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				sha1s -> modrinth, ids -> Map.of(), murmurs -> curseForge);
		return PlatformSourceLookup.resolving(cache, lookups)
				.availability(List.of(new PlatformSourceLookup.Query(SHA1, 10, object, "111")))
				.bySha1()
				.get(SHA1);
	}

	private static void assertLink(String url, FetchManager manager) {
		assertEquals(url, manager.manualDownloadUrlFor(SHA1));
		assertEquals("optout.jar", manager.curseForgeFileNameFor(SHA1));
	}

	private static FetchManager lookup(PlatformCache cache, List<CurseForgeAPI> curseForge) throws Exception {
		FetchManager manager = new FetchManager(
				List.of(new FetchManager.FetchData("mods/renamed.jar", SHA1, "111", "mod")), cache,
				lookups(curseForge));
		manager.fetch();
		return manager;
	}

	/** A null answer is an outage. */
	private static FetchManager.Lookups lookups(List<CurseForgeAPI> curseForge) {
		return new FetchManager.Lookups(sha1s -> List.of(), ids -> Map.of(), murmurs -> curseForge);
	}

	private static CurseForgeAPI optOut(int fileId, int classId, String page) {
		return new CurseForgeAPI(null, "1.0", "optout.jar", "10", SHA1, 42, fileId, classId, page);
	}
}
