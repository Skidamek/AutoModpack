package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

class HostValidatorCacheTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aNonStringEntryIsSetAsideAndReadsAsEmpty() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		Path file = storage.dataLocation().layout().hostValidatorsFile();
		Files.writeString(file, "{\"k\":1}", StandardCharsets.UTF_8);

		HostValidatorCache cache = HostValidatorCache.load(storage);

		assertNull(
				cache.get(
						new InetSocketAddress("127.0.0.1", 25565), "", "modpack",
						"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"),
				"a non-string value must not reach a reader");
		assertFalse(Files.exists(file), "the corrupt cache is moved aside");
		assertTrue(hasAside(file), "the corrupt cache stays as evidence next to its live path");
	}

	@Test
	void bindsValidatorsToBothDocumentPrefixAndMirrorSha1() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game-prefix"));
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data-prefix"));
		HostValidatorCache cache = HostValidatorCache.load(storage);
		InetSocketAddress endpoint = InetSocketAddress.createUnresolved("cdn.example.org", 443);
		String shaV1 = "1111111111111111111111111111111111111111";
		String shaV2 = "2222222222222222222222222222222222222222";

		cache.put(endpoint, "", "head", shaV1, "\"root-etag\"");
		cache.put(endpoint, "/v/1", "head", shaV1, "\"v1-etag\"");
		cache.put(endpoint, "/v/2", "head", shaV2, "\"v2-etag\"");

		assertEquals("\"root-etag\"", cache.get(endpoint, "", "head", shaV1));
		assertEquals("\"v1-etag\"", cache.get(endpoint, "/v/1", "head", shaV1));
		assertEquals("\"v2-etag\"", cache.get(endpoint, "/v/2", "head", shaV2));
		// Rollback from /v/2 (mirror holds shaV2) back to /v/1 must not replay /v/1's ETag for shaV1.
		assertNull(cache.get(endpoint, "/v/1", "head", shaV2));
	}

	@Test
	void repeatedPublishesOnOneHostDoNotEvictOtherHosts() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game-evict"));
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data-evict"));
		HostValidatorCache cache = HostValidatorCache.load(storage);
		InetSocketAddress hostA = InetSocketAddress.createUnresolved("a.example.org", 443);
		InetSocketAddress hostB = InetSocketAddress.createUnresolved("b.example.org", 443);
		String shaB = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

		cache.put(hostB, "", "head", shaB, "\"b-etag\"");
		for (int i = 0; i < 40; i++) {
			String sha = String.format("%040x", i + 1);
			cache.put(hostA, "", "head", sha, "\"a-etag-" + i + "\"");
		}

		assertEquals("\"b-etag\"", cache.get(hostB, "", "head", shaB));
		assertEquals("\"a-etag-39\"", cache.get(hostA, "", "head", String.format("%040x", 40)));
		assertNull(cache.get(hostA, "", "head", String.format("%040x", 1)));
	}

	private static boolean hasAside(Path file) throws Exception {
		Path directory = file.getParent();
		try (var files = Files.list(directory)) {
			return files.anyMatch(
					candidate -> candidate.getFileName()
							.toString()
							.startsWith(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER));
		}
	}
}
