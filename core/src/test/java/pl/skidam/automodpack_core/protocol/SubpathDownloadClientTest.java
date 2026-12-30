package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/** End-to-end TLS request-target and wire/storage round-trip tests for HTTP endpoint subpaths. */
class SubpathDownloadClientTest {

	@Test
	void sendsBasePathAndDocumentsPathTargetsAcrossDocumentsAndObjects(@TempDir Path tempDir) throws Exception {
		List<String> seenPaths = new CopyOnWriteArrayList<>();
		byte[] objectBytes = "subpath-object-payload".getBytes(StandardCharsets.UTF_8);
		String sha1 = HashUtils.sha1(objectBytes);
		byte[] headBytes = "{\"head\":\"ok\"}".getBytes(StandardCharsets.UTF_8);

		try (TlsPeer peer = new TlsPeer(request -> {
			seenPaths.add(request.path());
			if (request.path().endsWith("/objects/" + sha1)) return TlsPeer.Response.ok(objectBytes);
			if (request.path().endsWith("/head")) return TlsPeer.Response.ok(headBytes);
			return TlsPeer.Response.status("404 Not Found");
		})) {
			peer.plainTls = true;
			// Case 1: General subpath (objects + documents under /my-pack)
			seenPaths.clear();
			try (DownloadClient client = openClient(peer, "/my-pack", null)) {
				Path doc = tempDir.resolve("head-1");
				client.downloadDocument("head".getBytes(StandardCharsets.UTF_8), doc, null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				Path obj = tempDir.resolve("obj-1");
				client.downloadSmallObject(sha1.getBytes(StandardCharsets.UTF_8), obj, 1024, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(headBytes, Files.readAllBytes(doc));
				assertArrayEquals(objectBytes, Files.readAllBytes(obj));
			}
			assertEquals(List.of("/my-pack/head", "/my-pack/objects/" + sha1), seenPaths);

			// Case 2: Multi-version at domain root (documents under /v/1.4.0-12, objects at /objects/)
			seenPaths.clear();
			try (DownloadClient client = openClient(peer, null, "/v/1.4.0-12")) {
				Path doc = tempDir.resolve("head-2");
				client.downloadDocument("head".getBytes(StandardCharsets.UTF_8), doc, null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				Path obj = tempDir.resolve("obj-2");
				client.downloadSmallObject(sha1.getBytes(StandardCharsets.UTF_8), obj, 1024, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(headBytes, Files.readAllBytes(doc));
				assertArrayEquals(objectBytes, Files.readAllBytes(obj));
			}
			assertEquals(List.of("/v/1.4.0-12/head", "/objects/" + sha1), seenPaths);

			// Case 3: Multi-version under subpath (documents under /my-pack/v/1.4.0-12, objects at /my-pack/objects/)
			seenPaths.clear();
			try (DownloadClient client = openClient(peer, "/my-pack", "/v/1.4.0-12")) {
				Path doc = tempDir.resolve("head-3");
				client.downloadDocument("head".getBytes(StandardCharsets.UTF_8), doc, null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				Path obj = tempDir.resolve("obj-3");
				client.downloadSmallObject(sha1.getBytes(StandardCharsets.UTF_8), obj, 1024, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertArrayEquals(headBytes, Files.readAllBytes(doc));
				assertArrayEquals(objectBytes, Files.readAllBytes(obj));
			}
			assertEquals(List.of("/my-pack/v/1.4.0-12/head", "/my-pack/objects/" + sha1), seenPaths);
		}
	}

	@Test
	void routeFieldsAndConnectionInfoPreservePathsInHttpModeAndOmitWhenEmpty() {
		ServerConfigJsons.ServerConfigFieldsV3 rootConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		rootConfig.connectionMode = ModpackConnectionMode.HTTP;
		rootConfig.advertisedEndpointHost = "cdn.example.org";
		rootConfig.advertisedEndpointPort = 443;
		WireJsons.RouteFields rootRoute = WireJsons.RouteFields.fromServerConfig(rootConfig);
		String rootJson = ConfigTools.COMPACT.toJson(rootRoute);
		assertFalse(rootJson.contains("\"path\""), "empty path must be omitted for wire compatibility");
		assertFalse(
				rootJson.contains("\"documentsPath\""), "empty documentsPath must be omitted for wire compatibility");

		ServerConfigJsons.ServerConfigFieldsV3 subpathConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		subpathConfig.connectionMode = ModpackConnectionMode.HTTP;
		subpathConfig.advertisedEndpointHost = "cdn.example.org";
		subpathConfig.advertisedEndpointPort = 443;
		subpathConfig.advertisedEndpointPath = "my-pack/";
		subpathConfig.advertisedDocumentsPath = "/v/1.4.0-12/";
		WireJsons.RouteFields subpathRoute = WireJsons.RouteFields.fromServerConfig(subpathConfig);
		assertEquals("/my-pack", subpathRoute.path);
		assertEquals("/v/1.4.0-12", subpathRoute.documentsPath);

		InetSocketAddress origin = InetSocketAddress.createUnresolved("play.example.org", 25565);
		ConnectionJsons.ConnectionInfo resolved = AdvertiseFetcher
				.resolveAdvertisedConnection(origin, origin, null, null, subpathRoute);
		assertEquals("cdn.example.org", resolved.endpoint.getHostString());
		assertEquals(443, resolved.endpoint.getPort());
		assertEquals("/my-pack", resolved.path);
		assertEquals("/v/1.4.0-12", resolved.documentsPath);
		assertEquals("/my-pack/v/1.4.0-12", resolved.documentPrefix());

		String storedJson = ConfigTools.COMPACT.toJson(resolved);
		ConnectionJsons.ConnectionInfo roundTripped = ConfigTools
				.parse(storedJson, ConnectionJsons.ConnectionInfo.class);
		assertEquals("/my-pack", roundTripped.path);
		assertEquals("/v/1.4.0-12", roundTripped.documentsPath);
		assertEquals("cdn.example.org", roundTripped.endpoint.getHostString());
		assertEquals(443, roundTripped.endpoint.getPort());

		WireJsons.RouteFields nonHttpWithPath = new WireJsons.RouteFields(
				ModpackConnectionMode.HOLEPUNCH, "play.example.org", 25565, "/my-pack", null);
		assertThrows(
				IllegalArgumentException.class,
				() -> AdvertiseFetcher.resolveAdvertisedConnection(origin, origin, null, null, nonHttpWithPath));

		ServerConfigJsons.ServerConfigFieldsV3 holepunchWithPath = new ServerConfigJsons.ServerConfigFieldsV3();
		holepunchWithPath.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		holepunchWithPath.advertisedEndpointPath = "/ignored";
		WireJsons.RouteFields holepunchRoute = WireJsons.RouteFields.fromServerConfig(holepunchWithPath);
		assertNull(holepunchRoute.path);
		assertNull(holepunchRoute.documentsPath);
	}

	@Test
	void rollbackAcrossVersionFoldersDoesNotReplayStaleEtag(@TempDir Path tempDir) throws Exception {
		GroupManifest manifestV12 = TestPacks.manifest("Pack v12", "config/example.txt", "version-12");
		GenerationJsons.HeadDocumentFields headV12 = TestPacks.head(manifestV12);
		byte[] headV12Bytes = ConfigTools.GSON.toJson(headV12).getBytes(StandardCharsets.UTF_8);
		byte[] journalV12Bytes = journalBytes(tempDir, headV12.contentToken, manifestV12, 1);

		GroupManifest manifestV13 = TestPacks.manifest("Pack v13", "config/example.txt", "version-13");
		GenerationJsons.HeadDocumentFields headV13 = TestPacks.head(manifestV13);
		byte[] headV13Bytes = ConfigTools.GSON.toJson(headV13).getBytes(StandardCharsets.UTF_8);
		byte[] journalV13Bytes = journalBytes(tempDir, headV13.contentToken, manifestV13, 1);

		Map<String, byte[]> bodies = Map.of(
				"/v/12/head", headV12Bytes, "/v/12/journal", journalV12Bytes, "/v/13/head", headV13Bytes,
				"/v/13/journal", journalV13Bytes);
		Map<String, String> etags = Map.of(
				"/v/12/head", "\"etag-v12-head\"", "/v/12/journal", "\"etag-v12-journal\"", "/v/13/head",
				"\"etag-v13-head\"", "/v/13/journal", "\"etag-v13-journal\"");
		List<String> headStatuses = new CopyOnWriteArrayList<>();

		try (TlsPeer peer = new TlsPeer(request -> {
			byte[] body = bodies.get(request.path());
			if (body == null) return TlsPeer.Response.status("404 Not Found");
			String etag = etags.get(request.path());
			boolean matched = request.ifNoneMatch() != null && request.ifNoneMatch().contains(etag);
			if (request.path().endsWith("/head")) headStatuses.add(matched ? "304" : "200");
			if (matched) return TlsPeer.Response.status("304 Not Modified", "ETag: " + etag);
			return TlsPeer.Response.ok(body, "ETag: " + etag);
		})) {
			peer.plainTls = true;
			ClientStorage storage = TestDataRoot.open(tempDir.resolve("game"), tempDir.resolve("data"));
			Files.createDirectories(storage.modsDirectory());
			String modpackId = headV12.policy.modpackId;

			// 1. Sync /v/12 -> 200, mirror now holds v12 and caches etag-v12 under v12's SHA-1.
			ManifestFetcher.ManifestFetchResult r1 = fetch(storage, peer, "/v/12", modpackId);
			assertTrue(r1.successful());
			assertEquals(headV12.contentToken, r1.content().contentToken);
			r1.transport().close();

			// 2. Sync /v/13 -> 200, mirror now holds v13 and caches etag-v13 under v13's SHA-1.
			ManifestFetcher.ManifestFetchResult r2 = fetch(storage, peer, "/v/13", modpackId);
			assertTrue(r2.successful());
			assertEquals(headV13.contentToken, r2.content().contentToken);
			r2.transport().close();

			// 3. Roll back to /v/12 -> must NOT replay etag-v12 against the v13 mirror (must get 200 and v12!).
			ManifestFetcher.ManifestFetchResult r3 = fetch(storage, peer, "/v/12", modpackId);
			assertTrue(r3.successful());
			assertEquals(headV12.contentToken, r3.content().contentToken);
			r3.transport().close();

			// 4. Subsequent sync on /v/12 -> mirror now holds v12 again, so etag-v12 replays cleanly and answers 304.
			ManifestFetcher.ManifestFetchResult r4 = fetch(storage, peer, "/v/12", modpackId);
			assertTrue(r4.successful());
			assertEquals(headV12.contentToken, r4.content().contentToken);
			r4.transport().close();

			assertEquals(List.of("200", "200", "200", "304"), headStatuses);
		}
	}

	private static ManifestFetcher.ManifestFetchResult fetch(
			ClientStorage storage,
			TlsPeer peer,
			String documentsPath,
			String modpackId) {
		InetSocketAddress endpoint = InetSocketAddress.createUnresolved("127.0.0.1", peer.port());
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				endpoint, endpoint, ModpackConnectionMode.HTTP, peer.fingerprint());
		info.documentsPath = documentsPath;
		return ManifestFetcher.requestServerModpackContent(storage, info, null, false, modpackId);
	}

	private static byte[] journalBytes(Path tempDir, String headToken, GroupManifest manifest, long seq)
			throws IOException {
		Path file = Files.createTempFile(tempDir, "journal-", ".jsonl");
		Journal journal = Journal.open(file);
		journal.append(
				new JournalEntry(
						seq, headToken,
						HashUtils.sha1(ConfigTools.GSON.toJson(manifest.toFields()).getBytes(StandardCharsets.UTF_8)),
						TestPacks.CREATED, "v" + seq, JournalEntry.NO_RESTORE,
						List.of(JournalEntry.Change.added("config/example.txt", headToken, 1))));
		byte[] bytes = Files.readAllBytes(file);
		Files.delete(file);
		return bytes;
	}

	private static DownloadClient openClient(TlsPeer peer, String basePath, String documentsPath) throws Exception {
		InetSocketAddress endpoint = InetSocketAddress.createUnresolved("127.0.0.1", peer.port());
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				endpoint, endpoint, ModpackConnectionMode.HTTP, peer.fingerprint());
		info.path = basePath;
		info.documentsPath = documentsPath;
		return DownloadClient.createAsync(info, null, null).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
	}
}
