package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;

/**
 * The shipped rc.1 and rc.7 runtime sidecars, loaded from the files those builds actually wrote, import into
 * {@code runtime.json}.
 */
class ProjectionMarkerMigrationTest {
	private static final String PACK = "abc1234";
	private static final String TOKEN = "a".repeat(40);
	private static final String SELECTION = "b".repeat(40);
	private static final String OBJECT = "c".repeat(40);

	@TempDir
	Path temporaryDirectory;

	@Test
	void theShippedRc7SidecarsBecomeOneRuntimeDocument() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}", StandardCharsets.UTF_8);
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"stuck-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":456}", StandardCharsets.UTF_8);
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE.getFileName()),
				"{\"schemaVersion\":1,\"states\":[{\"schemaVersion\":1,\"modpackId\":\"" + PACK + "\",\"contentToken\":\"" + TOKEN + "\",\"selectionDigest\":\"" + SELECTION + "\","
						+ "\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + OBJECT + "\",\"size\":7}]}]}",
				StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		ProjectionMarker marker = ProjectionMarker.read(storage);
		assertFalse(marker.dirty());
		assertEquals("restart-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
		assertEquals("stuck-fingerprint", storage.stateFiles().readRuntimeLenient().stuckTransactionLoop.fingerprint);
		assertEquals(1, storage.stateFiles().readRuntimeLenient().generatedCopies.size());
		assertEquals(OBJECT, storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSha1);
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE)));
	}

	@Test
	void theShippedRc1GeneratedCopyTreeImportsIntoTheRuntimeIndex() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path generation = Files.createDirectories(game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve(PACK).resolve(TOKEN));
		Files.writeString(generation.resolve(SELECTION + ".json"), "{\"schemaVersion\":1,\"modpackId\":\"" + PACK + "\",\"contentToken\":\"" + TOKEN + "\","
				+ "\"selectionDigest\":\"" + SELECTION + "\",\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + OBJECT + "\",\"size\":7}]}",
				StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertEquals(1, storage.stateFiles().readRuntimeLenient().generatedCopies.size());
		assertEquals(OBJECT, storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSha1);
		assertEquals(7, storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSize);
		assertFalse(Files.exists(generation.resolve(SELECTION + ".json")));
	}

	@Test
	void theShippedRc1SidecarShapeImportsToo() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"rc1-fingerprint\",\"allowedRestarts\":2,\"lastAllowedRestartMillis\":789}", StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertEquals("rc1-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
		assertEquals(2, storage.stateFiles().readRuntimeLenient().restartLoop.allowedRestarts);
	}
}
