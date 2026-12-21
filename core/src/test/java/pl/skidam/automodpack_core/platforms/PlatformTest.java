package pl.skidam.automodpack_core.platforms;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI.TrustedEndpoint;
import pl.skidam.automodpack_core.protocol.NetUtils;

/** Both platform APIs over one scripted HTTP fixture, the platform cache, and the fetch manager's fan-out. */
class PlatformTest {
	private static final String SHA1 = "a".repeat(40);
	private static final String MURMUR = "12345";
	private static final String FINGERPRINTS_200 = """
			{"data":{"exactMatches":[{"file":{"releaseType":1,"hashes":[{"algo":1,"value":"%s"}],"downloadUrl":"http://cdn.example/a.jar","fileName":"a.jar","displayName":"A 1.2.3","fileLength":123,"modId":7}}]}}"""
			.formatted(SHA1);
	private static final String FINGERPRINTS_NO_DOWNLOAD = """
			{"data":{"exactMatches":[{"file":{"releaseType":1,"hashes":[{"algo":1,"value":"%s"}],"downloadUrl":null,"fileName":"a.jar","displayName":"A 1.2.3","fileLength":123,"modId":7}}]}}"""
			.formatted(SHA1);
	private static final String MODS_200 = "{\"data\":[{\"id\":7,\"isAvailable\":true,\"slug\":\"a-mod\",\"links\":{\"websiteUrl\":\"https://www.curseforge.com/minecraft/mc-mods/a-mod\"}}]}";
	private static final String VERSION_FILES_200 = """
			{"%s":{"project_id":"aaaa1111","version_number":"1.2.3","version_type":"release","status":"listed","files":[{"url":"http://cdn.example/a.jar","filename":"a.jar","size":123,"hashes":{"sha1":"%s"}}]}}"""
			.formatted(SHA1, SHA1);
	private static final String PROJECTS_200 = "[{\"id\":\"aaaa1111\",\"slug\":\"a-mod\",\"status\":\"approved\"}]";

	private static PlatformHttpFixture http;

	@BeforeAll
	static void startHttp() throws IOException {
		http = new PlatformHttpFixture();
	}

	@AfterAll
	static void stopHttp() {
		http.close();
	}

	@BeforeEach
	void resetHttp() {
		http.clear();
	}

	@Test
	void placeholderSlugsAndProjectPagesReadTheDeletedProjectForm() {
		assertTrue(CurseForgeAPI.isPlaceholderSlug("project-1318792"));
		assertTrue(CurseForgeAPI.isPlaceholderSlug("PROJECT-12"));
		assertFalse(CurseForgeAPI.isPlaceholderSlug("explosive-enhancement"));
		assertFalse(CurseForgeAPI.isPlaceholderSlug("project-"));
		assertFalse(CurseForgeAPI.isPlaceholderSlug("project-12a"));
		assertFalse(CurseForgeAPI.isPlaceholderSlug(null));
		assertTrue(
				CurseForgeAPI.isPlaceholderProjectPage("https://www.curseforge.com/minecraft/mc-mods/project-1318792"));
		assertTrue(
				CurseForgeAPI
						.isPlaceholderProjectPage("https://www.curseforge.com/minecraft/mc-mods/project-1318792/"));
		assertFalse(
				CurseForgeAPI.isPlaceholderProjectPage(
						"https://www.curseforge.com/minecraft/mc-mods/explosive-enhancement"));
		assertFalse(CurseForgeAPI.isPlaceholderProjectPage(null));
		assertFalse(CurseForgeAPI.isPlaceholderProjectPage(""));
		assertEquals(
				"https://www.curseforge.com/minecraft/mc-mods/sodium", CurseForgeAPI
						.publicProjectPageUrl("https://www.curseforge.com/minecraft/mc-mods/sodium", "project-394468"));
		assertEquals(
				"https://www.curseforge.com/minecraft/mc-mods/sodium",
				CurseForgeAPI.publicProjectPageUrl(null, "sodium"));
		assertNull(
				CurseForgeAPI.publicProjectPageUrl(
						"https://www.curseforge.com/minecraft/mc-mods/project-1318792", "project-1318792"));
	}

	@Test
	void listedProjectsRequireIsAvailable() {
		JsonObject listed = new JsonObject();
		listed.addProperty("isAvailable", true);
		assertTrue(CurseForgeAPI.isAvailable(listed));
		JsonObject deleted = new JsonObject();
		deleted.addProperty("isAvailable", false);
		assertFalse(CurseForgeAPI.isAvailable(deleted));
		assertFalse(CurseForgeAPI.isAvailable(new JsonObject()));
		assertFalse(CurseForgeAPI.isAvailable(null));
	}

	@Test
	void fingerprintsAndProjectPagesParseEndToEnd() {
		List<CurseForgeAPI> infos = CurseForgeAPI
				.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR));
		assertEquals(1, infos.size());
		CurseForgeAPI info = infos.get(0);
		assertEquals("http://cdn.example/a.jar", info.downloadUrl());
		assertEquals("a.jar", info.fileName());
		assertEquals("A 1.2.3", info.fileVersion());
		assertEquals("123", info.fileSize());
		assertEquals(SHA1, info.sha1Hash());
		assertEquals(7, info.modId());
		assertEquals("https://www.curseforge.com/minecraft/mc-mods/a-mod", info.projectPageUrl());
		List<Served> fingerprints = http.served("/v1/fingerprints");
		assertEquals(1, fingerprints.size());
		assertEquals(NetUtils.userAgent(), fingerprints.get(0).userAgent());
		assertEquals(CurseForgeAPI.summonKey(), fingerprints.get(0).apiKey());
		assertEquals(1, http.served("/v1/mods").size());
	}

	@Test
	void aListedFileWithoutADownloadUrlIsStillAnExactMatch() {
		http.body("/v1/fingerprints", FINGERPRINTS_NO_DOWNLOAD);
		List<CurseForgeAPI> infos = CurseForgeAPI
				.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR));
		assertEquals(1, infos.size(), "an author-disabled download must not drop the confirmed file");
		CurseForgeAPI info = infos.get(0);
		assertNull(info.downloadUrl());
		assertEquals("a.jar", info.fileName());
		assertEquals("A 1.2.3", info.fileVersion());
		assertEquals("123", info.fileSize());
		assertEquals(SHA1, info.sha1Hash());
		assertEquals(7, info.modId());
		assertEquals(
				"https://www.curseforge.com/minecraft/mc-mods/a-mod", info.projectPageUrl(),
				"the project page lookup still runs without a download url");
	}

	@Test
	void aFileOfAWithdrawnProjectIsKnownButOffersNothing() {
		for (String projects : List.of(MODS_200.replace("true", "false"), "{\"data\":[]}")) {
			http.clear();
			http.body("/v1/mods", projects);
			CurseForgeAPI info = CurseForgeAPI
					.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR))
					.get(0);
			assertTrue(info.projectWithdrawn());
			assertTrue(info.describesProject());
			assertNull(info.downloadUrl());
			assertNull(info.browserDownloadUrl());
		}
	}

	@Test
	void theKeyNeverLeavesItsPinnedEndpointAndRedirectsAreNotFollowed() {
		assertNull(
				CurseForgeAPI.getModInfosFromFingerPrints(
						http.base() + "/v1", TrustedEndpoint.PRODUCTION, Map.of(SHA1, MURMUR)));
		assertTrue(
				http.served("/v1/fingerprints").isEmpty(),
				"the pinned-endpoint refusal must happen before anything is sent");
		http.script("/v1/fingerprints", 302);
		assertNull(
				CurseForgeAPI.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR)),
				"a redirect answer is not a lookup result");
		assertEquals(1, http.served("/v1/fingerprints").size(), "the redirect must not be followed");
	}

	@Test
	void anUnauthorizedKeyIsLoggedOnceWithoutARetry() {
		http.script("/v1/fingerprints", 401, 200);
		assertNull(
				CurseForgeAPI.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR)),
				"a refused key must not read as an empty match set");
		assertEquals(1, http.served("/v1/fingerprints").size(), "a 401 verdict must not retry");
	}

	@Test
	void malformedCurseForgePayloadsAreAnUnavailableAnswer() {
		for (String malformed : List.of("{not json", "{\"data\":{\"exactMatches\":{}}}")) {
			http.clear();
			http.body("/v1/fingerprints", malformed);
			assertNull(
					CurseForgeAPI
							.getModInfosFromFingerPrints(http.base() + "/v1", http.endpoint(), Map.of(SHA1, MURMUR)),
					"a malformed payload must not crash the lookup: " + malformed);
		}
	}

	@Test
	void downloadableVersionsAndProjectsAreListedArchivedOrUnlisted() {
		for (String status : List.of("listed", "archived", "unlisted")) {
			assertTrue(ModrinthAPI.isDownloadableVersion(status(status)), status);
		}
		for (String status : List.of("draft", "scheduled", "unknown")) {
			assertFalse(ModrinthAPI.isDownloadableVersion(status(status)), status);
		}
		assertFalse(ModrinthAPI.isDownloadableVersion(new JsonObject()));
		assertFalse(ModrinthAPI.isDownloadableVersion(null));
		for (String status : List.of("approved", "archived", "unlisted")) {
			assertTrue(ModrinthAPI.isDownloadableProject(status(status)), status);
		}
		for (String status : List.of("draft", "private", "rejected", "withheld")) {
			assertFalse(ModrinthAPI.isDownloadableProject(status(status)), status);
		}
		assertFalse(ModrinthAPI.isDownloadableProject(new JsonObject()));
		assertFalse(ModrinthAPI.isDownloadableProject(null));
	}

	private static JsonObject status(String value) {
		JsonObject object = new JsonObject();
		object.addProperty("status", value);
		return object;
	}

	@Test
	void persistsModrinthAndCurseForgeEntriesAcrossRestarts(@TempDir Path temporaryDirectory) throws Exception {
		Path cacheFile = temporaryDirectory.resolve("platform-cache.bin");
		try (PlatformCache cache = new PlatformCache(cacheFile)) {
			cache.putModrinth(SHA1, modrinth("client_and_server"), "https://modrinth.com/mod/example");
			cache.putCurseForge(
					SHA1,
					new CurseForgeAPI("https://example/a.jar", "1.0", "a.jar", "1", SHA1, 1, 0, 0, "https://example"));
		}
		Path copied = temporaryDirectory.resolve("platform-cache-copy.bin");
		Files.copy(cacheFile, copied);
		try (PlatformCache cache = new PlatformCache(copied)) {
			PlatformCache.Record record = cache.getAll(List.of(SHA1)).get(SHA1);
			assertEquals("https://example/a.jar", record.curseforge().downloadUrl());
			assertEquals("https://cdn.example/a.jar", record.modrinth().downloadUrl());
			assertEquals("https://modrinth.com/mod/example", record.modrinth().mainPageUrl());
		}
		try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache"))) {
			cache.putModrinth(SHA1, modrinth("dedicated_server_only"), null);
			assertEquals(
					"dedicated_server_only",
					cache.getAll(List.of(SHA1.toUpperCase(Locale.ROOT))).get(SHA1).modrinth().environment());
		}
	}

	private static ModrinthAPI modrinth(String environment) {
		return modrinth(SHA1, environment);
	}

	private static ModrinthAPI modrinth(String sha1, String environment) {
		return new ModrinthAPI("mod", "https://cdn.example/a.jar", "1.0.0", "a.jar", 1L, sha1, environment);
	}

	@Test
	void puttingModrinthWithoutEnvironmentKeepsTheCachedVerdict(@TempDir Path temporaryDirectory) throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache"))) {
			cache.putModrinth(SHA1, modrinth("dedicated_server_only"), "https://modrinth.com/mod/example");
			cache.putModrinth(
					SHA1, new ModrinthAPI("mod", "https://cdn.example/b.jar", "2.0.0", "b.jar", 2L, SHA1), null);
			PlatformCache.ModrinthEntry entry = cache.getAll(List.of(SHA1)).get(SHA1).modrinth();
			assertEquals("dedicated_server_only", entry.environment());
			assertEquals("https://modrinth.com/mod/example", entry.mainPageUrl());
			assertEquals("https://cdn.example/b.jar", entry.downloadUrl());
		}
	}

	@Test
	void sideVerdictsFollowModrinthsCurrentAnswerAndFallBackToTheLastOne(@TempDir Path temporaryDirectory)
			throws IOException {
		String flagged = "b".repeat(40);
		String corrected = "c".repeat(40);
		Map<String, String> current = Map.of(flagged, "dedicated_server_only", corrected, "client_and_server");
		try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("platform-cache"))) {
			cache.putModrinth(corrected, modrinth(corrected, "dedicated_server_only"), null);
			Map<String, ModrinthAPI> listed = Map.of(
					flagged, modrinth(flagged, " Dedicated_Server_Only"), corrected,
					modrinth(corrected, "client_and_server"));

			PlatformSideVerdicts online = new PlatformSideVerdicts(
					cache, hashes -> hashes.stream().map(listed::get).filter(Objects::nonNull).toList());
			assertEquals(current, online.modrinthEnvironments(Set.of(flagged, corrected)));

			PlatformSideVerdicts unreachable = new PlatformSideVerdicts(cache, hashes -> null);
			assertEquals(current, unreachable.modrinthEnvironments(Set.of(flagged, corrected)));

			PlatformSideVerdicts unlisted = new PlatformSideVerdicts(cache, hashes -> List.of());
			assertEquals(Map.of(), unlisted.modrinthEnvironments(Set.of(flagged, corrected)));
		}
	}

	@Test
	void cancelledLookupIsAnAbortNotACompletedMiss(@TempDir Path temporaryDirectory) throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, null, "mod")), cache);
			manager.fetchAsync();
			manager.cancel();
			InterruptedException abort = assertThrows(InterruptedException.class, manager::fetch);
			assertTrue(abort.getMessage().contains("cancelled"));
			assertTrue(manager.isCancelled());
			assertFalse(Thread.interrupted(), "the clean-up that follows a cancel must be able to load classes");
		}
	}

	@Test
	void aCurseForgeListingWithoutADownloadUrlVerifiesWithoutBecomingASource(@TempDir Path temporaryDirectory)
			throws Exception {
		CurseForgeAPI listed = new CurseForgeAPI(
				null, "A 1.2.3", "a.jar", "123", SHA1, 7, 0, 0, "https://www.curseforge.com/minecraft/mc-mods/a-mod");
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				sha1s -> List.of(), ids -> Map.of(), hashes -> List.of(listed));
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, lookups);
			manager.fetchAsync().join();
			assertTrue(manager.hasListing(SHA1), "the CurseForge hit must verify the file");
			assertTrue(manager.sourcesFor(SHA1).isEmpty(), "a listing without a download url is not a download source");
			assertEquals(
					1, manager.resolvedFiles(), "the file counts as matched even though only the host can serve it");
			PlatformCache.Record record = cache.getAll(List.of(SHA1)).get(SHA1);
			assertTrue(
					record != null && record.curseforge() != null && record.curseforge().downloadUrl() == null,
					"the listing must persist for the next lookup");
		}
	}

	@Test
	void aCachedListingVerifiesTheNextLookupWithoutAskingThePlatforms(@TempDir Path temporaryDirectory)
			throws Exception {
		CurseForgeAPI listed = new CurseForgeAPI(
				null, "A 1.2.3", "a.jar", "123", SHA1, 7, 0, 0, "https://www.curseforge.com/minecraft/mc-mods/a-mod");
		FetchManager.Lookups listing = new FetchManager.Lookups(
				sha1s -> List.of(), ids -> Map.of(), hashes -> List.of(listed));
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			new FetchManager(List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, listing)
					.fetchAsync()
					.join();
			FetchManager.Lookups silent = new FetchManager.Lookups(
					sha1s -> List.of(), ids -> Map.of(), hashes -> List.of());
			FetchManager second = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, silent);
			second.fetchAsync().join();
			assertTrue(second.hasListing(SHA1), "the persisted listing must verify the next lookup");
			assertTrue(second.sourcesFor(SHA1).isEmpty());
		}
	}

	private record UnreachableCase(String name, FetchManager.Lookups lookups, DownloadSource.Provider provider) {}

	@Test
	void anUnreachablePlatformIsRecordedWithoutVerifyingTheFile(@TempDir Path temporaryDirectory) throws Exception {
		List<UnreachableCase> cases = List.of(
				new UnreachableCase(
						"modrinth", new FetchManager.Lookups(sha1s -> null, ids -> Map.of(), hashes -> List.of()),
						DownloadSource.Provider.MODRINTH),
				new UnreachableCase(
						"curseforge", new FetchManager.Lookups(sha1s -> List.of(), ids -> Map.of(), hashes -> null),
						DownloadSource.Provider.CURSEFORGE));
		for (UnreachableCase unreachable : cases) {
			try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve(unreachable.name()))) {
				FetchManager manager = new FetchManager(
						List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache,
						unreachable.lookups());
				manager.fetchAsync().join();
				assertEquals(Set.of(unreachable.provider()), manager.unreachableProviders(), unreachable.name());
				assertFalse(manager.hasListing(SHA1), "an unreachable platform is not a verified listing");
				assertTrue(manager.sourcesFor(SHA1).isEmpty());
			}
		}
		try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve("empty"))) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache,
					new FetchManager.Lookups(sha1s -> List.of(), ids -> Map.of(), hashes -> List.of()));
			manager.fetchAsync().join();
			assertTrue(manager.unreachableProviders().isEmpty());
			assertFalse(manager.hasListing(SHA1));
		}
	}

	@Test
	void aModrinthHitIsBothAListingAndASource(@TempDir Path temporaryDirectory) throws Exception {
		ModrinthAPI hit = new ModrinthAPI("aaaa1111", "http://cdn.example/a.jar", "1.2.3", "a.jar", 123, SHA1);
		FetchManager.Lookups lookups = new FetchManager.Lookups(
				sha1s -> List.of(hit), ids -> Map.of("aaaa1111", "a-mod"), hashes -> List.of());
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			FetchManager manager = new FetchManager(
					List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mod")), cache, lookups);
			manager.fetchAsync().join();
			assertTrue(manager.hasListing(SHA1));
			assertEquals(
					List.of(new DownloadSource("http://cdn.example/a.jar", DownloadSource.Provider.MODRINTH)),
					manager.sourcesFor(SHA1));
		}
	}

	@Test
	void aDeadPlatformRefetchLeavesTheOtherSourceIntact(@TempDir Path temporaryDirectory) throws Exception {
		for (String dead : List.of("modrinth", "curseforge")) {
			http.clear();
			http.fail("/modrinth/version_files", dead.equals("modrinth") ? 2 : 0);
			http.fail("/v1/fingerprints", dead.equals("curseforge") ? 2 : 0);
			try (PlatformCache cache = new PlatformCache(temporaryDirectory.resolve(dead))) {
				FetchManager manager = new FetchManager(
						List.of(new FetchManager.FetchData("mods/a.jar", SHA1, MURMUR, "mods")), cache, http.lookups());
				assertTrue(manager.markDeadPlatformLink(SHA1, MURMUR, "mods"));
				List<DownloadSource> sources = manager.awaitMetadataRefetch(SHA1);
				assertEquals(
						1, sources.size(),
						"the dead " + dead + " endpoint must not take the other source down with it");
				assertEquals(
						dead.equals("modrinth") ? DownloadSource.Provider.CURSEFORGE : DownloadSource.Provider.MODRINTH,
						sources.get(0).provider());
				assertEquals("http://cdn.example/a.jar", sources.get(0).url());
				assertEquals(
						dead.equals("modrinth") ? 2 : 1, http.served("/modrinth/version_files").size(),
						dead.equals("modrinth") ? "the failing call retried exactly once"
								: "the healthy call must not retry");
				assertEquals(
						dead.equals("curseforge") ? 2 : 1, http.served("/v1/fingerprints").size(),
						dead.equals("curseforge") ? "the failing call retried exactly once"
								: "the healthy call must not retry");
			}
		}
	}

	private record Served(String path, String userAgent, String apiKey) {}

	private static final class PlatformHttpFixture implements AutoCloseable {
		private final HttpServer server;
		private final Map<String, ConcurrentLinkedDeque<Integer>> scripted = new ConcurrentHashMap<>();
		private final Map<String, String> bodies = new ConcurrentHashMap<>();
		private final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();
		private final List<Served> served = new CopyOnWriteArrayList<>();

		PlatformHttpFixture() throws IOException {
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/", exchange -> {
				String path = exchange.getRequestURI().getPath();
				served.add(
						new Served(
								path, exchange.getRequestHeaders().getFirst("User-Agent"),
								exchange.getRequestHeaders().getFirst("x-api-key")));
				if (failures.getOrDefault(path, new AtomicInteger()).getAndDecrement() > 0) {
					exchange.sendResponseHeaders(500, -1);
					exchange.close();
					return;
				}
				ConcurrentLinkedDeque<Integer> script = scripted.get(path);
				int status = script == null || script.isEmpty() ? 200 : script.poll();
				if (status == 302) {
					exchange.getResponseHeaders().set("Location", "http://not-the-endpoint.example/steal");
					exchange.sendResponseHeaders(302, -1);
				} else {
					String body = status == 200 ? bodyFor(path) : "";
					exchange.sendResponseHeaders(status, body.isEmpty() ? -1 : body.length());
					if (!body.isEmpty()) {
						try (OutputStream out = exchange.getResponseBody()) {
							out.write(body.getBytes(StandardCharsets.UTF_8));
						}
					}
				}
				exchange.close();
			});
			server.start();
		}

		private String bodyFor(String path) {
			String scriptedBody = bodies.get(path);
			if (scriptedBody != null) return scriptedBody;
			if (path.endsWith("/mods")) return MODS_200;
			if (path.endsWith("/modrinth/version_files")) return VERSION_FILES_200;
			if (path.endsWith("/modrinth/projects")) return PROJECTS_200;
			return FINGERPRINTS_200;
		}

		void script(String path, int... statuses) {
			ConcurrentLinkedDeque<Integer> script = new ConcurrentLinkedDeque<>();
			for (int status : statuses) script.add(status);
			scripted.put(path, script);
		}

		void fail(String path, int count) {
			failures.put(path, new AtomicInteger(count));
		}

		void body(String path, String body) {
			bodies.put(path, body);
		}

		void clear() {
			scripted.clear();
			bodies.clear();
			failures.clear();
			served.clear();
		}

		List<Served> served(String path) {
			return served.stream().filter(hit -> hit.path().equals(path)).toList();
		}

		String base() {
			return "http://127.0.0.1:" + server.getAddress().getPort();
		}

		TrustedEndpoint endpoint() {
			return new TrustedEndpoint("http", "127.0.0.1", server.getAddress().getPort());
		}

		FetchManager.Lookups lookups() {
			return new FetchManager.Lookups(
					list -> ModrinthAPI.getModsInfosFromListOfSHA1(base() + "/modrinth/version_files", list),
					ids -> ModrinthAPI.getProjectSlugs(base() + "/modrinth/projects", ids),
					hashes -> CurseForgeAPI.getModInfosFromFingerPrints(base() + "/v1", endpoint(), hashes));
		}

		@Override
		public void close() {
			server.stop(0);
		}
	}
}
