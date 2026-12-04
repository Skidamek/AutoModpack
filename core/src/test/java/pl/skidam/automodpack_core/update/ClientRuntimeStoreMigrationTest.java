package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.DurableFiles;

class ClientRuntimeStoreMigrationTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void anInterruptedFirstPublishDefersTheRc7MigrationToTheNextOpen() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path sidecar = client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName());
		Files.writeString(sidecar, "{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}", StandardCharsets.UTF_8);
		Path interrupted = client.resolve(".runtime.json.interrupted" + DurableFiles.TEMPORARY_SUFFIX);
		Files.writeString(interrupted, "{\"schemaVersion\":1,\"projection\":{\"dirty", StandardCharsets.UTF_8);

		TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertTrue(Files.exists(sidecar), "an interrupted first publish leaves the rc.7 sidecar as the only copy");
		assertTrue(Files.exists(interrupted), "the interrupted temporary stays for BootRecovery");

		Files.delete(interrupted);
		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertFalse(Files.exists(sidecar), "the next open migrates the sidecar once runtime.json can be written");
		assertEquals("restart-fingerprint", ClientRuntimeStore.readLenient(reopened.runtimeFile()).restartLoop.fingerprint);
	}

	@Test
	void aSidecarWhoseSectionIsAlreadyInTheRuntimeDocumentIsNotParsed() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(client.resolve(StoragePaths.CLIENT_RUNTIME_FILE.getFileName()),
				"{\"schemaVersion\":1,\"restartLoop\":{\"schemaVersion\":1,\"fingerprint\":\"kept\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":1}}", StandardCharsets.UTF_8);
		Path sidecar = client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName());
		Files.writeString(sidecar, "{ not json", StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertFalse(Files.exists(sidecar), "a sidecar for a present section is cleanup, not an import");
		try (var listing = Files.list(client)) {
			assertEquals(0, listing.filter(path -> path.getFileName().toString().startsWith(sidecar.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER)).count(),
					"the sidecar is never parsed, so it never becomes evidence");
		}
		assertEquals("kept", ClientRuntimeStore.readLenient(storage.runtimeFile()).restartLoop.fingerprint);
	}
}
