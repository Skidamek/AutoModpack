package pl.skidam.automodpack_core.modpack.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.client.ManifestFetcher;
import pl.skidam.automodpack_core.update.ClientStorage;

class HeadRequiresTest {

	@TempDir
	Path tempDir;

	@Test
	void checksUnknownRequiresBeforeBindingAnyPolicyEnum() throws Exception {
		// Policy contains an unknown enum value that would fail Gson binding if requires were not checked first.
		String json = """
				{
				  "contentToken": "0000000000000000000000000000000000000000",
				  "policySha1": "0000000000000000000000000000000000000000",
				  "createdAt": "2026-01-01T00:00:00Z",
				  "journalHead": 1,
				  "requires": ["future-pack-feature"],
				  "policy": {
				    "modpackId": "abc1234",
				    "modpackName": "Future Pack",
				    "automodpackVersion": "5.1.0",
				    "groups": {
				      "main": {
				        "selection": "UNKNOWN_FUTURE_MODE",
				        "files": {}
				      }
				    }
				  }
				}
				""";
		Path head = tempDir.resolve("head.json");
		Files.writeString(head, json, StandardCharsets.UTF_8);

		HeadRequirementsException thrown = assertThrows(
				HeadRequirementsException.class, () -> ModpackContentTools.readFetchedHead(head));
		assertEquals(List.of("future-pack-feature"), thrown.unknownFeatures());
		assertEquals("5.1.0", thrown.serverAutomodpackVersion());
		assertEquals("Future Pack", thrown.modpackName());
	}

	@Test
	void onlyOffersNewerServerVersion() {
		assertTrue(HeadRequires.isNewer("5.1.0", "5.0.0"));
		assertFalse(HeadRequires.isNewer("5.0.0", "5.0.0"));
		assertFalse(HeadRequires.isNewer("4.9.9", "5.0.0"));
		assertFalse(HeadRequires.isNewer("", "5.0.0"));
		assertFalse(HeadRequires.isNewer("not-a-version", "5.0.0"));
	}

	@Test
	void unknownRequiresWritesNothingToClientStorage() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client"));
		String json = """
				{
				  "contentToken": "0000000000000000000000000000000000000000",
				  "policySha1": "0000000000000000000000000000000000000000",
				  "createdAt": "2026-01-01T00:00:00Z",
				  "journalHead": 1,
				  "requires": ["future-pack-feature"],
				  "policy": {
				    "modpackId": "abc1234",
				    "modpackName": "Future Pack",
				    "automodpackVersion": "5.1.0"
				  }
				}
				""";
		Path head = tempDir.resolve("head.json");
		Files.writeString(head, json, StandardCharsets.UTF_8);
		assertThrows(HeadRequirementsException.class, () -> ModpackContentTools.readFetchedHead(head));
		assertFalse(Files.exists(storage.historyHeadFile("abc1234")));
		assertFalse(Files.exists(storage.historyJournalFile("abc1234")));
		assertNotNull(ManifestFetcher.class);
	}
}
