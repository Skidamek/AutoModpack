package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.DurableFiles;

/** {@code state.json} holds every unique client section in one file, so no writer of one section may drop another's write. */
class ClientStateFilesTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void concurrentWritersOfDifferentSectionsKeepEveryWrite() throws Exception {
		ClientStorage storage = storage();
		int writes = 60;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			List<Future<?>> futures = new ArrayList<>();
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = 0; i < writes; i++) RelayConsent.setRelayed(storage, String.format("relay%02d", i), true);
				return null;
			}));
			futures.add(pool.submit(() -> {
				start.await();
				for (int i = 0; i < writes; i++) storage.selections().put(String.format("selec%02d", i), SelectionIntent.ofEnabled(Set.of("group")));
				return null;
			}));
			start.countDown();
			for (Future<?> future : futures) future.get();
		} finally {
			pool.shutdownNow();
		}
		ClientStorageJsons.ClientStateFields state = storage.stateFiles().read();
		assertEquals(writes, state.relayedPacks.size(), "every relay consent survives the concurrent selection writes");
		assertEquals(writes, state.selections.size(), "every selection survives the concurrent relay writes");
	}

	@Test
	void migratesEveryRc7SectionAndRemovesOnlyWhatItImported() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE), ClientStateFilesActiveStateTest.RC7_ACTIVE_STATE, StandardCharsets.UTF_8);
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE), """
				{"schemaVersion": 2, "selections": {"abc1234": {"enabled": ["shaders"], "disabled": ["lowspec"], "platform": "linux"}}}
				""", StandardCharsets.UTF_8);
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE), """
				{"schemaVersion": 1, "modpackIds": ["abc1234", "def5678"]}
				""", StandardCharsets.UTF_8);
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE), """
				{"modpackId": "def5678"}
				""", StandardCharsets.UTF_8);
		Path overlays = Files.createDirectories(client.resolve("overlays"));
		Files.writeString(overlays.resolve("abc1234.json"), """
				{"modpackId": "abc1234", "deletedPaths": ["config/b.txt", "config/a.txt"]}
				""", StandardCharsets.UTF_8);
		Path compaction = Files.createDirectories(client.resolve("history").resolve("abc1234")).resolve("compaction.json");
		Files.writeString(compaction, """
				{"modpackId": "abc1234", "boundarySeq": 4, "compactedAt": "2026-11-01T00:00:00Z", "reclaimedObjectCount": 3}
				""", StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		ClientStorageJsons.ClientStateFields state = storage.stateFiles().read();
		assertNotNull(state.active, "the active pointer is unique state and must survive the upgrade");
		assertEquals("abc1234", state.active.modpackId);
		assertEquals("b2f90cbc7787346c7ab724cc916237c306bf5cb5", state.active.contentToken);
		assertEquals(Set.of("shaders"), storage.selections().get("abc1234").orElseThrow().enabled());
		assertEquals(Set.of("lowspec"), storage.selections().get("abc1234").orElseThrow().disabled());
		assertEquals(new TreeSet<>(Set.of("abc1234", "def5678")), state.relayedPacks);
		assertEquals("def5678", storage.pendingInstallId());
		assertEquals(List.of("config/a.txt", "config/b.txt"), storage.readOverlayState("abc1234").deletedPaths);
		assertEquals(4, state.compactionReceipts.get("abc1234").boundarySeq);

		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE)));
		assertFalse(Files.exists(overlays.resolve("abc1234.json")));
		assertFalse(Files.exists(compaction));
	}

	@Test
	void aWrongShapeRc7SelectionKeepsItsSidecarAsEvidenceInsteadOfFailingTheBoot() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path active = game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE);
		Path selections = game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE);
		Files.writeString(active, """
				{"modpackId":"abc1234","contentToken":"b2f90cbc7787346c7ab724cc916237c306bf5cb5","selectedPlatform": 7}
				""", StandardCharsets.UTF_8);
		Files.writeString(selections, """
				{"DO_NOT_CHANGE_IT":1,"selections":{"abc1234":{"requestedGroups":[7],"requestedCategories":[],"excludedGroups":[],"platform":"linux"}}}
				""", StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));

		assertEquals("", storage.activeModpackId());
		assertFalse(Files.exists(active));
		assertFalse(Files.exists(selections));
		assertEquals(1, evidence(active).size(), "the malformed rc.7 active state is kept as evidence");
		assertEquals(1, evidence(selections).size(), "the malformed rc.7 selection is kept as evidence");

		ClientStorage.forget(game);
		assertEquals("", TestDataRoot.open(game, temporaryDirectory.resolve("data")).activeModpackId());
		assertEquals(1, evidence(active).size(), "a later boot leaves the evidence alone");
	}

	private static List<Path> evidence(Path file) throws IOException {
		try (Stream<Path> siblings = Files.list(file.getParent())) {
			return siblings.filter(path -> path.getFileName().toString().startsWith(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER)).toList();
		}
	}

	@Test
	void aSecondOpenNeverOverwritesMigratedStateWithLegacyLeftovers() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		ClientStorage first = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		RelayConsent.setRelayed(first, "abc1234", true);
		first.writePendingInstall("abc1234");

		// A leftover legacy file (an interrupted delete) must not win over the newer consolidated state.
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE), "{\"modpackId\": \"def5678\"}", StandardCharsets.UTF_8);
		ClientStateLegacyImport.state(first.stateFiles(), first);

		assertEquals("abc1234", first.pendingInstallId());
		assertTrue(RelayConsent.isRelayed(first, "abc1234"));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE)));
	}

	@Test
	void aRuntimeGuardWriteNeverErasesAConvergingProjection() throws Exception {
		ClientStorage storage = storage();
		ProjectionMarker.converging(storage, "txn", List.of(new ProjectionMarker.Row("mods/a.jar", "0".repeat(40), 1)));

		UpdateLoopDetector.forRestart(storage).clear();
		storage.stateFiles().writeStandardModsFingerprint("fingerprint");

		assertTrue(ProjectionMarker.read(storage).dirty(), "a guard write keeps the projection marker dirty");
	}

	@Test
	void unreadableRuntimeContentsAreNeverOverwrittenByAGuardWrite() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.runtimeFile().getParent());
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\": 1, \"projection\": {\"phase\": \"CONVER", StandardCharsets.UTF_8);

		assertThrows(ProjectionMarker.UnreadableException.class, () -> storage.stateFiles().writeStandardModsFingerprint("fingerprint"));

		assertEquals(ProjectionMarker.Standing.UNREADABLE, ProjectionMarker.inspect(storage).standing(), "the gates keep refusing until the projection repair sets it aside");
	}

	private ClientStorage storage() throws Exception {
		return TestDataRoot.open(Files.createDirectories(temporaryDirectory.resolve("game")), temporaryDirectory.resolve("data"));
	}
}
