package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.Rc7ClientSelectionMigration;
import pl.skidam.automodpack_core.modpack.group.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** {@code state.json} and {@code runtime.json} own every unique client section; sidecars migrate once and never overwrite newer state. */
class StateFilesTest {
	@TempDir
	Path temporaryDirectory;

	// ---- one state file, concurrent sections ----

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
		assertEquals(writes, state.relayedPacks.size());
		assertEquals(writes, state.selections.size());
	}

	@Test
	void aSecondOpenNeverOverwritesMigratedStateWithLegacyLeftovers() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		ClientStorage first = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		RelayConsent.setRelayed(first, "abc1234", true);
		first.writePendingInstall("abc1234");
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
		assertTrue(ProjectionMarker.read(storage).dirty());
	}

	@Test
	void unreadableRuntimeContentsAreNeverOverwrittenByAGuardWrite() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.runtimeFile().getParent());
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\": 1, \"projection\": {\"phase\": \"CONVER", StandardCharsets.UTF_8);
		assertThrows(ProjectionMarker.UnreadableException.class, () -> storage.stateFiles().writeStandardModsFingerprint("fingerprint"));
		assertEquals(ProjectionMarker.Standing.UNREADABLE, ProjectionMarker.inspect(storage).standing());
	}

	// ---- rc.7 state migration ----

	@Test
	void migratesEveryRc7SectionAndRemovesOnlyWhatItImported() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE), RC7_ACTIVE_STATE, StandardCharsets.UTF_8);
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
		assertNotNull(state.active);
		assertEquals("abc1234", state.active.modpackId);
		assertEquals("b2f90cbc7787346c7ab724cc916237c306bf5cb5", state.active.contentToken);
		assertEquals(Set.of("shaders"), storage.selections().get("abc1234").orElseThrow().enabled());
		assertEquals(Set.of("lowspec"), storage.selections().get("abc1234").orElseThrow().disabled());
		assertEquals(new TreeSet<>(Set.of("abc1234", "def5678")), state.relayedPacks);
		assertEquals("def5678", storage.pendingInstallId());
		assertEquals(List.of("config/a.txt", "config/b.txt"), storage.readOverlayState("abc1234").deletedPaths);
		assertEquals(4, state.compactionReceipts.get("abc1234").boundarySeq);
		for (Path legacy : List.of(game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE), game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE),
				game.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE), game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE), overlays.resolve("abc1234.json"), compaction))
			assertFalse(Files.exists(legacy));
	}

	@Test
	void aWrongShapeRc7SelectionKeepsItsSidecarAsEvidenceInsteadOfFailingTheBoot() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path selections = game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE);
		Files.writeString(selections, """
				{"DO_NOT_CHANGE_IT":1,"selections":{"abc1234":{"requestedGroups":[7],"requestedCategories":[],"excludedGroups":[],"platform":"linux"}}}
				""", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertEquals("", storage.activeModpackId());
		assertFalse(Files.exists(selections));
		assertEquals(1, evidence(selections).size());
		ClientStorage.forget(game);
		assertEquals("", TestDataRoot.open(game, temporaryDirectory.resolve("data")).activeModpackId());
		assertEquals(1, evidence(selections).size());
	}

	@Test
	void legacyActiveStateThatCannotMigrateFailsAndStaysInPlace() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path active = game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE);
		Files.writeString(active, """
				{"modpackId":"abc1234","contentToken":"b2f90cbc7787346c7ab724cc916237c306bf5cb5","selectedPlatform": 7}
				""", StandardCharsets.UTF_8);
		byte[] before = Files.readAllBytes(active);

		assertThrows(ConfigTools.ConfigException.class, () -> TestDataRoot.open(game, temporaryDirectory.resolve("data")));

		assertTrue(Files.exists(active));
		assertArrayEquals(before, Files.readAllBytes(active));
		assertEquals(0, evidence(active).size());
	}

	@Test
	void anInterruptedFirstPublishDefersTheRc7MigrationToTheNextOpen() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path sidecar = client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName());
		Files.writeString(sidecar, "{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}", StandardCharsets.UTF_8);
		Path interrupted = client.resolve(".runtime.json.interrupted" + DurableFiles.TEMPORARY_SUFFIX);
		Files.writeString(interrupted, "{\"schemaVersion\":1,\"projection\":{\"dirty", StandardCharsets.UTF_8);
		TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertTrue(Files.exists(sidecar));
		assertTrue(Files.exists(interrupted));
		Files.delete(interrupted);
		ClientStorage.forget(game);
		ClientStorage reopened = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertFalse(Files.exists(sidecar));
		assertEquals("restart-fingerprint", reopened.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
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
		assertFalse(Files.exists(sidecar));
		try (var listing = Files.list(client)) {
			assertEquals(0, listing.filter(path -> path.getFileName().toString().startsWith(sidecar.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER)).count());
		}
		assertEquals("kept", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
	}

	@Test
	void readsTheActiveStateV5Rc7LeftBehind() throws Exception {
		Path stateFile = temporaryDirectory.resolve("active-state.json");
		Files.writeString(stateFile, RC7_ACTIVE_STATE, StandardCharsets.UTF_8);
		Rc7ClientSelectionMigration.migrateActiveState(stateFile, new Rc7ClientSelectionMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) {
				throw new AssertionError("The pointer embeds its catalogue");
			}

			@Override
			public GroupManifest latest(String modpackId) {
				throw new AssertionError("Active state migration does not read the desire store");
			}
		});
		ClientStorageJsons.ClientGenerationStateFields state = ConfigTools.readUnique(stateFile, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
				ClientStateFiles::validatedActive).orElse(null);
		assertNotNull(state);
		assertEquals("abc1234", state.modpackId);
		assertEquals("b2f90cbc7787346c7ab724cc916237c306bf5cb5", state.contentToken);
		assertEquals("ACTIVE", state.status);
		ModpackJsons.CompleteModpackContentFields manifest = state.manifest;
		assertEquals("5.0.0-rc.7", manifest.automodpackVersion);
		assertEquals(Set.of("core", "extras"), manifest.categories.keySet());
		assertEquals("Core", manifest.categories.get("core").name);
		assertEquals(CategoryPickMode.ANY, manifest.categories.get("core").pick);
		assertEquals(Set.of("main", "shaders", "lowspec"), manifest.groups.keySet());
		assertEquals("core", manifest.groups.get("main").category);
		assertEquals(GroupSelectionMode.REQUIRED, manifest.groups.get("main").selection);
		assertEquals(Set.of("mods/core.jar"), manifest.groups.get("main").files.keySet());
		assertEquals(Set.of("lowspec"), manifest.groups.get("shaders").conflicts);
		assertEquals(List.of("lowspec", "shaders"), state.selection.enabled);
		assertEquals(List.of(), state.selection.disabled);
		assertEquals("linux", state.selection.platform);
		assertFalse(Files.readString(stateFile, StandardCharsets.UTF_8).contains("selectedGroups"));
	}

	// ---- runtime sidecars from rc.1 / rc.7 ----

	@Test
	void theShippedRc7SidecarsBecomeOneRuntimeDocument() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}", StandardCharsets.UTF_8);
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"stuck-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":456}", StandardCharsets.UTF_8);
		Files.writeString(client.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE.getFileName()),
				"{\"schemaVersion\":1,\"states\":[{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\"" + "a".repeat(40) + "\",\"selectionDigest\":\""
						+ "b".repeat(40) + "\",\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + "c".repeat(40) + "\",\"size\":7}]}]}",
				StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		ProjectionMarker marker = ProjectionMarker.read(storage);
		assertFalse(marker.dirty());
		assertEquals("restart-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
		assertEquals("stuck-fingerprint", storage.stateFiles().readRuntimeLenient().stuckTransactionLoop.fingerprint);
		assertEquals(1, storage.stateFiles().readRuntimeLenient().generatedCopies.size());
		assertEquals("c".repeat(40), storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSha1);
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE)));
	}

	@Test
	void theShippedRc1GeneratedCopyTreeImportsIntoTheRuntimeIndex() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path generation = Files.createDirectories(game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR).resolve("abc1234").resolve("a".repeat(40)));
		Files.writeString(generation.resolve("b".repeat(40) + ".json"), "{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\"" + "a".repeat(40)
				+ "\",\"selectionDigest\":\"" + "b".repeat(40) + "\",\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + "c".repeat(40) + "\",\"size\":7}]}",
				StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertEquals(1, storage.stateFiles().readRuntimeLenient().generatedCopies.size());
		assertEquals("c".repeat(40), storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSha1);
		assertEquals(7, storage.stateFiles().readRuntimeLenient().generatedCopies.get(0).bundleSize);
		assertFalse(Files.exists(generation.resolve("b".repeat(40) + ".json")));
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

	// ---- overlay snapshots ----

	@Test
	void identicalOverlayTombstonesDoNotReplaceStateFile() throws Exception {
		ClientStorage storage = storage();
		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));
		Path stateFile = storage.stateFile();
		BasicFileAttributes before = Files.readAttributes(stateFile, BasicFileAttributes.class);
		byte[] contents = Files.readAllBytes(stateFile);
		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));
		BasicFileAttributes after = Files.readAttributes(stateFile, BasicFileAttributes.class);
		if (before.fileKey() != null && after.fileKey() != null) assertEquals(before.fileKey(), after.fileKey());
		assertArrayEquals(contents, Files.readAllBytes(stateFile));
	}

	@Test
	void snapshotReusesFileCacheAndPreservesDigestSemantics() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/example.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "overlay", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/deleted.txt"));
		Files.setLastModifiedTime(overlay, FileTime.from(Instant.now().minusSeconds(86400)));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientOverlaySnapshot first = storage.overlaySnapshot("abcdefg", cache);
			cache.flush();
			BasicFileAttributes metadataBefore = readAttributes(storage.fileCacheFile());
			ClientOverlaySnapshot second = storage.overlaySnapshot("abcdefg", cache);
			cache.flush();
			BasicFileAttributes metadataAfter = readAttributes(storage.fileCacheFile());
			assertEquals(first, second);
			assertEquals(first.digest(), storage.overlayDigest("abcdefg"));
			assertEquals(metadataBefore.lastModifiedTime(), metadataAfter.lastModifiedTime());
		}
	}

	@Test
	void digestIsOrderIndependent() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/physical.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "physical", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/other.txt"));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			ClientOverlaySnapshot snapshot = storage.overlaySnapshot("abcdefg", cache);
			LinkedHashMap<String, UpdatePlan.FileState> unsorted = new LinkedHashMap<>();
			snapshot.files().entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.reverseOrder())).forEach(entry -> unsorted.put(entry.getKey(), entry.getValue()));
			assertEquals(snapshot.digest(), ClientOverlaySnapshot.of(unsorted).digest());
		}
	}

	@Test
	void aTombstoneWinsOverAFileOnDisk() throws Exception {
		ClientStorage storage = storage();
		Path overlay = storage.overlayFile("abcdefg", "config/tombstoned.txt");
		Files.createDirectories(overlay.getParent());
		Files.writeString(overlay, "still here", StandardCharsets.UTF_8);
		storage.writeOverlayState("abcdefg", Set.of("config/tombstoned.txt"));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertFalse(storage.overlaySnapshot("abcdefg", cache).files().get("config/tombstoned.txt").regularFile());
		}
	}

	// ---- relay consent ----

	@Test
	void packsAreNotSharedUntilThePlayerSaysSo() throws Exception {
		ClientStorage storage = storage();
		assertFalse(RelayConsent.isRelayed(storage, "pack111"));
		assertFalse(Files.exists(storage.stateFile()));
		RelayConsent.setRelayed(storage, "pack111", true);
		assertTrue(RelayConsent.isRelayed(storage, "pack111"));
		assertFalse(RelayConsent.isRelayed(storage, "pack222"));
		RelayConsent.setRelayed(storage, "pack111", false);
		assertFalse(RelayConsent.isRelayed(storage, "pack111"));
	}

	@Test
	void forgettingAPackWithdrawsItsSharing() throws Exception {
		ClientStorage storage = storage();
		RelayConsent.setRelayed(storage, "pack111", true);
		new ClientGenerationStore(storage).forgetModpack("pack111");
		assertFalse(RelayConsent.isRelayed(storage, "pack111"));
	}

	@Test
	void anUnreadableStateFileFailsLoudly() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.stateFile().getParent());
		Files.writeString(storage.stateFile(), "{\"schemaVersion\": 7, \"relayedPacks\": [\"pack111\"]}");
		assertThrows(Exception.class, () -> RelayConsent.isRelayed(storage, "pack111"));
	}

	// ---- helpers ----

	private ClientStorage storage() throws Exception {
		return TestDataRoot.open(Files.createDirectories(temporaryDirectory.resolve("game")), temporaryDirectory.resolve("data"));
	}

	private static List<Path> evidence(Path file) throws IOException {
		try (Stream<Path> siblings = Files.list(file.getParent())) {
			return siblings.filter(path -> path.getFileName().toString().startsWith(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER)).toList();
		}
	}

	private static BasicFileAttributes readAttributes(Path path) {
		try {
			return Files.readAttributes(path, BasicFileAttributes.class);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	private static Map<Path, BasicFileAttributes> metadataRecords(Path root) throws Exception {
		try (var paths = Files.walk(root)) {
			return paths.filter(path -> Files.isRegularFile(path)).collect(Collectors.toMap(path -> path, path -> readAttributes(path)));
		}
	}

	/**
	 * One v5.0.0-rc.7 active state: groups nested inside {@code categories}, and the applied selection as flat fields.
	 * The content token and the ledger digest are the ones rc.7 wrote for exactly these files.
	 */
	static final String RC7_ACTIVE_STATE = """
			{
			  "modpackId": "abc1234",
			  "contentToken": "b2f90cbc7787346c7ab724cc916237c306bf5cb5",
			  "status": "ACTIVE",
			  "ownershipLedger": {
			    "modpackId": "abc1234",
			    "entries": [],
			    "digest": "fda88dc787178ee1fa60f880e82e0cf65faeaf24"
			  },
			  "manifest": {
			    "modpackId": "abc1234",
			    "modpackName": "Test Pack",
			    "automodpackVersion": "5.0.0-rc.7",
			    "loader": "fabric",
			    "loaderVersion": "0.16.9",
			    "mcVersion": "1.21.1",
			    "categories": {
			      "Core": {
			        "main": {
			          "displayName": "Core",
			          "description": "Always installed",
			          "required": true,
			          "defaultSelected": true,
			          "breaksWith": [],
			          "requires": [],
			          "compatiblePlatforms": [],
			          "files": {
			            "mods/core.jar": {
			              "size": "4",
			              "editable": false,
			              "sha1": "94a0426e8d3203da5468ccf0c624f93cb37601e2",
			              "murmur": null
			            }
			          }
			        }
			      },
			      "Extras": {
			        "shaders": {
			          "displayName": "Shaders",
			          "description": "Optional visuals",
			          "required": false,
			          "defaultSelected": false,
			          "breaksWith": ["lowspec"],
			          "requires": [],
			          "compatiblePlatforms": ["windows"],
			          "files": {
			            "shaderpacks/extra.zip": {
			              "size": "7",
			              "editable": false,
			              "sha1": "68477749788526fe4e350828be11ee864ef26548",
			              "murmur": null
			            }
			          }
			        },
			        "lowspec": {
			          "displayName": "Low Spec",
			          "description": "",
			          "required": false,
			          "defaultSelected": false,
			          "breaksWith": [],
			          "requires": [],
			          "compatiblePlatforms": [],
			          "files": {}
			        }
			      }
			    }
			  },
			  "manifestSha1": "",
			  "createdAt": "2026-01-02T03:04:05Z",
			  "selectedGroups": ["shaders"],
			  "selectedCategories": ["Extras"],
			  "excludedGroups": [],
			  "selectedPlatform": "linux",
			  "detached": false
			}
			""";
}
