package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;

/** Pins reading and writing the schema-1 state.json that shipped in v5.0.0-rc.9, using bytes produced by that release. */
class StateFilesRc9CompatibilityTest {
	private static final Set<String> RC9_STATE_FIELDS = Set.of(
			"schemaVersion", "active", "selections", "relayedPacks", "pendingInstall", "overlays",
			"compactionReceipts");

	@TempDir
	Path temporaryDirectory;

	@Test
	void realRc9StateFixtureReadsMutatesAndStaysRc9Readable() throws Exception {
		byte[] fixture = fixtureBytes();
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path data = temporaryDirectory.resolve("data");
		Path stateFile = game.resolve(StoragePaths.CLIENT_STATE_FILE);
		Files.createDirectories(stateFile.getParent());
		Files.write(stateFile, fixture);
		ClientStorage storage = TestDataRoot.open(game, data);

		StateSnapshot snapshot = storage.stateSnapshot();
		assertNotNull(snapshot.active());
		assertEquals("abc1234", snapshot.active().modpackId());
		assertEquals("5.0.0-rc.9", snapshot.active().manifest().automodpackVersion());
		assertEquals("Representative Pack", snapshot.active().manifest().modpackName());
		assertEquals(
				Set.of("mods/example.jar", "shaderpacks/extra.zip"),
				snapshot.active()
						.manifest()
						.groups()
						.values()
						.stream()
						.flatMap(group -> group.files().keySet().stream())
						.collect(Collectors.toSet()));
		assertEquals(Set.of("shaders"), snapshot.active().selection().enabled());
		assertEquals("536ca0f4875ee136c4540e13633777621885c343", snapshot.active().bundleSha1());
		assertEquals(15, snapshot.active().bundleSize());
		assertTrue(snapshot.active().detached());
		assertEquals(Set.of("shaders"), snapshot.selections().get("def5678").enabled());
		assertEquals(Set.of("lowspec"), snapshot.selections().get("def5678").disabled());
		assertEquals(new TreeSet<>(Set.of("abc1234", "def5678")), snapshot.relayedPacks());
		assertEquals("def5678", snapshot.pendingInstall());
		assertEquals(2, snapshot.overlays().get("abc1234").size());
		assertEquals("config/example.txt", snapshot.overlays().get("abc1234").get(0).path());
		assertTrue(snapshot.overlays().get("abc1234").get(1).removal());
		assertEquals(7, snapshot.compactionReceipts().get("abc1234").boundarySeq());
		assertSame(snapshot, storage.stateSnapshot(), "the immutable snapshot is cached by state file fingerprint");
		assertSame(storage.activePointer(), storage.activePointer());
		ClientStorageJsons.ClientGenerationStateFields bootGate = ClientStateFiles.readActiveForBootGate(game);
		assertNotNull(bootGate);
		assertEquals("abc1234", bootGate.modpackId);
		assertEquals("5.0.0-rc.9", bootGate.manifest.automodpackVersion);

		storage.stateFiles().mutate(state -> {
			state.pendingInstall = "";
			state.relayedPacks.add("ghi9012");
			state.setDetached("abc1234", false);
			return null;
		});
		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, data);
		StateSnapshot updated = reopened.stateSnapshot();
		assertFalse(updated.active().detached());
		assertEquals("", updated.pendingInstall());
		assertEquals(new TreeSet<>(Set.of("abc1234", "def5678", "ghi9012")), updated.relayedPacks());
		assertEquals(snapshot.active().manifest(), updated.active().manifest());
		assertEquals(snapshot.active().ownershipLedger(), updated.active().ownershipLedger());
		assertEquals(snapshot.selections(), updated.selections());
		assertEquals(snapshot.overlays(), updated.overlays());
		assertEquals(snapshot.compactionReceipts(), updated.compactionReceipts());

		String writtenJson = Files.readString(stateFile, StandardCharsets.UTF_8);
		JsonObject written = JsonParser.parseString(writtenJson).getAsJsonObject();
		JsonObject expected = JsonParser.parseString(new String(fixture, StandardCharsets.UTF_8)).getAsJsonObject();
		assertEquals(1, written.get("schemaVersion").getAsInt());
		assertEquals(RC9_STATE_FIELDS, written.keySet());
		assertSameFieldNames(expected, written);
		assertEquals(List.of(), ConfigTools.unknownKeys(writtenJson, ClientStorageJsons.ClientStateFields.class));
		ClientStorageJsons.ClientStateFields parsed = ConfigTools
				.parse(writtenJson, ClientStorageJsons.ClientStateFields.class);
		assertEquals(1, parsed.schemaVersion);
		ClientStateFiles.validatedState(parsed);
		assertFalse(Files.exists(game.resolve(StoragePaths.CLIENT_DIR).resolve("state")));
	}

	@Test
	void mutatingStateBackToEmptyDeletesStateFile() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(Files.createDirectories(temporaryDirectory.resolve("game")), temporaryDirectory.resolve("data"));
		RelayConsent.setRelayed(storage, "pack111", true);
		assertTrue(Files.isRegularFile(storage.stateFile()));
		RelayConsent.setRelayed(storage, "pack111", false);
		assertFalse(Files.exists(storage.stateFile()));
		assertTrue(storage.stateSnapshot().relayedPacks().isEmpty());
	}

	private static byte[] fixtureBytes() throws IOException {
		try (InputStream stream = StateFilesRc9CompatibilityTest.class.getResourceAsStream("state-v5.0.0-rc.9.json")) {
			assertNotNull(stream, "missing rc.9 state fixture resource");
			return stream.readAllBytes();
		}
	}

	private static void assertSameFieldNames(JsonElement expected, JsonElement actual) {
		if (expected.isJsonObject()) {
			assertTrue(actual.isJsonObject(), () -> "expected object, got " + actual);
			JsonObject expectedObject = expected.getAsJsonObject();
			JsonObject actualObject = actual.getAsJsonObject();
			assertEquals(expectedObject.keySet(), actualObject.keySet());
			for (String key : expectedObject.keySet()) {
				assertSameFieldNames(expectedObject.get(key), actualObject.get(key));
			}
			return;
		}
		if (expected.isJsonArray()) {
			assertTrue(actual.isJsonArray(), () -> "expected array, got " + actual);
			JsonArray expectedArray = expected.getAsJsonArray();
			JsonArray actualArray = actual.getAsJsonArray();
			for (int i = 0; i < Math.min(expectedArray.size(), actualArray.size()); i++) {
				assertSameFieldNames(expectedArray.get(i), actualArray.get(i));
			}
			return;
		}
		assertEquals(expected.getAsJsonPrimitive().isNumber(), actual.getAsJsonPrimitive().isNumber());
		assertEquals(expected.getAsJsonPrimitive().isString(), actual.getAsJsonPrimitive().isString());
		assertEquals(expected.getAsJsonPrimitive().isBoolean(), actual.getAsJsonPrimitive().isBoolean());
	}
}
