package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.LegacyGroupSelectionMigration;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

/** {@code state.json} and {@code runtime.json} own every unique client section; sidecars migrate once and never overwrite newer state. */
class StateFilesTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aStateFileWithAnEmptyMergeEntryIsRefusedWhenItIsRead() {
		String packId = ModpackId.generate();
		for (String merges : List.of("null", "{\"options.txt\": null}")) {
			var state = ConfigTools.GSON.fromJson(
					"{\"schemaVersion\": 1, \"merges\": {\"" + packId + "\": " + merges + "}}",
					ClientStorageJsons.ClientStateFields.class);
			var refused = assertThrows(IllegalArgumentException.class, () -> ClientStateFiles.validatedState(state));
			assertTrue(refused.getMessage().contains(packId), refused.getMessage());
		}
	}

	// ---- one state file, concurrent sections ----

	@Test
	void oneReadCannotMutateTheCachedActiveDocumentsThroughNestedGraphs() throws Exception {
		ClientStorage storage = storage();
		GroupManifest manifest = TestPacks.manifest("nested documents", "mods/pack.jar", "pack body");
		PackDocument document = TestPacks.document(manifest);
		storage.writeActiveState(new ActivePointer(document, null));

		ClientStorageJsons.ClientGenerationStateFields first = storage.readActiveState();
		String originalFileHash = first.manifest.groups.get("main").files.get("mods/pack.jar").sha1;
		first.manifest.modpackName = "mutated";
		first.manifest.groups.get("main").description = "mutated";
		first.manifest.groups.get("main").files.get("mods/pack.jar").sha1 = "0".repeat(40);
		first.manifest.groups.get("main").requires.add("mutated-group");
		first.ownershipLedger.entries.get(0).historicalGroupIds.add("mutated-group");
		first.ownershipLedger.entries.get(0).historicalHashes.get(0).sha1 = "1".repeat(40);

		ClientStorageJsons.ClientGenerationStateFields second = storage.readActiveState();
		assertEquals(document.manifest().modpackName(), second.manifest.modpackName);
		assertNotEquals("mutated", second.manifest.groups.get("main").description);
		assertEquals(originalFileHash, second.manifest.groups.get("main").files.get("mods/pack.jar").sha1);
		assertTrue(second.manifest.groups.get("main").requires.isEmpty());
		assertFalse(second.ownershipLedger.entries.get(0).historicalGroupIds.contains("mutated-group"));
		assertEquals(
				document.ownershipLedger().entries().get("mods/pack.jar").historicalHashes().first().sha1(),
				second.ownershipLedger.entries.get(0).historicalHashes.get(0).sha1);
	}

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
				for (int i = 0; i < writes; i++) {
					storage.selections().put(String.format("selec%02d", i), SelectionIntent.ofEnabled(Set.of("group")));
				}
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
		Files.writeString(
				game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE), "{\"modpackId\": \"def5678\"}",
				StandardCharsets.UTF_8);
		ClientStateLegacyImport.state(first.stateFiles(), first);
		assertEquals("abc1234", first.pendingInstallId());
		assertTrue(RelayConsent.isRelayed(first, "abc1234"));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE)));
	}

	@Test
	void aRuntimeGuardWriteKeepsTheOtherRebuildableSections() throws Exception {
		ClientStorage storage = storage();
		UpdateLoopDetector.forRestart(storage).clear();
		storage.stateFiles().updateRuntime(runtime -> runtime.standardModsFingerprint = "fingerprint");
		assertEquals("fingerprint", storage.stateFiles().readRuntimeLenient().standardModsFingerprint);
	}

	// ---- rc.7 state migration ----

	@Test
	void migratesEveryRc7SectionAndRemovesOnlyWhatItImported() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(
				game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE), RC7_ACTIVE_STATE, StandardCharsets.UTF_8);
		Files.writeString(
				game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE),
				"""
						{"schemaVersion": 2, "selections": {"abc1234": {"enabled": ["shaders"], "disabled": ["lowspec"], "platform": "linux"}}}
						""",
				StandardCharsets.UTF_8);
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
		Path compaction = Files.createDirectories(client.resolve("history").resolve("abc1234"))
				.resolve("compaction.json");
		Files.writeString(
				compaction,
				"""
						{"modpackId": "abc1234", "boundarySeq": 4, "compactedAt": "2026-11-01T00:00:00Z", "reclaimedObjectCount": 3}
						""",
				StandardCharsets.UTF_8);

		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		ClientStorageJsons.ClientStateFields state = storage.stateFiles().read();
		assertNotNull(state.active);
		assertEquals("abc1234", state.active.modpackId);
		assertEquals("b2f90cbc7787346c7ab724cc916237c306bf5cb5", state.active.contentToken);
		assertEquals(Set.of("shaders"), storage.selections().get("abc1234").orElseThrow().enabled());
		assertEquals(Set.of("lowspec"), storage.selections().get("abc1234").orElseThrow().disabled());
		assertEquals(new TreeSet<>(Set.of("abc1234", "def5678")), state.relayedPacks);
		assertEquals("def5678", storage.pendingInstallId());
		assertEquals(List.of("config/a.txt", "config/b.txt"), List.copyOf(OverlayRows.removals(storage, "abc1234")));
		for (Path legacy : List.of(
				game.resolve(StoragePaths.LEGACY_CLIENT_ACTIVE_STATE_FILE),
				game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE),
				game.resolve(StoragePaths.LEGACY_CLIENT_RELAY_FILE),
				game.resolve(StoragePaths.LEGACY_CLIENT_PENDING_INSTALL_FILE), overlays.resolve("abc1234.json"),
				compaction)) {
			assertFalse(Files.exists(legacy));
		}
	}

	@Test
	void aWrongShapeRc7SelectionKeepsItsSidecarAsEvidenceInsteadOfFailingTheBoot() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path selections = game.resolve(StoragePaths.LEGACY_CLIENT_SELECTION_FILE);
		Files.writeString(
				selections,
				"""
						{"DO_NOT_CHANGE_IT":1,"selections":{"abc1234":{"requestedGroups":[7],"requestedCategories":[],"excludedGroups":[],"platform":"linux"}}}
						""",
				StandardCharsets.UTF_8);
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

		assertThrows(
				ConfigTools.ConfigException.class, () -> TestDataRoot.open(game, temporaryDirectory.resolve("data")));

		assertTrue(Files.exists(active));
		assertArrayEquals(before, Files.readAllBytes(active));
		assertEquals(0, evidence(active).size());
	}

	@Test
	void anInterruptedRuntimePublishDoesNotBlockTheRc7Migration() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Path sidecar = client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName());
		Files.writeString(
				sidecar,
				"{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}",
				StandardCharsets.UTF_8);
		Path interrupted = client.resolve(".runtime.json.interrupted" + DurableFiles.TEMPORARY_SUFFIX);
		Files.writeString(interrupted, "{\"schemaVersion\":1,\"projection\":{\"dirty", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		// The runtime document is rebuildable now, so a leftover temporary is harmless evidence, not a blocker.
		assertFalse(Files.exists(sidecar));
		assertTrue(Files.exists(interrupted));
		assertEquals("restart-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
	}

	@Test
	void aSidecarWhoseSectionIsAlreadyInTheRuntimeDocumentIsNotParsed() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(
				client.resolve(StoragePaths.CLIENT_RUNTIME_FILE.getFileName()),
				"{\"schemaVersion\":1,\"restartLoop\":{\"schemaVersion\":1,\"fingerprint\":\"kept\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":1}}",
				StandardCharsets.UTF_8);
		Path sidecar = client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName());
		Files.writeString(sidecar, "{ not json", StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertFalse(Files.exists(sidecar));
		try (var listing = Files.list(client)) {
			assertEquals(
					0, listing
							.filter(
									path -> path.getFileName()
											.toString()
											.startsWith(sidecar.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER))
							.count());
		}
		assertEquals("kept", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
	}

	@Test
	void readsTheActiveStateV5Rc7LeftBehind() throws Exception {
		Path stateFile = temporaryDirectory.resolve("active-state.json");
		Files.writeString(stateFile, RC7_ACTIVE_STATE, StandardCharsets.UTF_8);
		LegacyGroupSelectionMigration.migrateActiveState(stateFile, new LegacyGroupSelectionMigration.PolicyLookup() {
			@Override
			public GroupManifest generation(String modpackId, String contentToken) {
				throw new AssertionError("The pointer embeds its catalogue");
			}

			@Override
			public GroupManifest latest(String modpackId) {
				throw new AssertionError("Active state migration does not read the desire store");
			}
		});
		ClientStorageJsons.ClientGenerationStateFields state = Durable
				.unique(
						stateFile, ClientStorageJsons.ClientGenerationStateFields.class, "Client active state",
						ClientStateFiles::validatedActive)
				.readUnlocked()
				.orElse(null);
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
	void theShippedRc7LoopSidecarsBecomeOneRuntimeDocument() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(
				client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"restart-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":123}",
				StandardCharsets.UTF_8);
		Files.writeString(
				client.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"stuck-fingerprint\",\"allowedRestarts\":1,\"lastAllowedRestartMillis\":456}",
				StandardCharsets.UTF_8);
		Files.writeString(
				client.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE.getFileName()),
				"{\"schemaVersion\":1,\"states\":[{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\""
						+ "a".repeat(40) + "\",\"selectionDigest\":\"" + "b".repeat(40)
						+ "\",\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + "c".repeat(40)
						+ "\",\"size\":7}]}]}",
				StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertEquals("restart-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
		assertEquals("stuck-fingerprint", storage.stateFiles().readRuntimeLenient().stuckTransactionLoop.fingerprint);
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE)));
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_STUCK_TRANSACTION_STATE_FILE)));
		// Rebuildable legacy generated-copy sidecar is cleaned up after one import.
		assertFalse(Files.exists(game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_FILE)));
	}

	@Test
	void anUnownedRc1GeneratedCopyTreeIsCleanedUpAfterOneImport() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path generation = Files.createDirectories(
				game.resolve(StoragePaths.LEGACY_CLIENT_GENERATED_COPIES_DIR)
						.resolve("abc1234")
						.resolve("a".repeat(40)));
		Path record = generation.resolve("b".repeat(40) + ".json");
		Files.writeString(
				record,
				"{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\"" + "a".repeat(40)
						+ "\",\"selectionDigest\":\"" + "b".repeat(40)
						+ "\",\"entries\":[{\"logicalPath\":\"mods/generated-nested.jar\",\"sha1\":\"" + "c".repeat(40)
						+ "\",\"size\":7}]}",
				StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertTrue(storage.readOverlayRows("abc1234").isEmpty());
		assertFalse(Files.exists(record));
	}

	@Test
	void theShippedRc1SidecarShapeImportsToo() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path client = Files.createDirectories(game.resolve(StoragePaths.CLIENT_DIR));
		Files.writeString(
				client.resolve(StoragePaths.LEGACY_CLIENT_RESTART_LOOP_STATE_FILE.getFileName()),
				"{\"version\":1,\"fingerprint\":\"rc1-fingerprint\",\"allowedRestarts\":2,\"lastAllowedRestartMillis\":789}",
				StandardCharsets.UTF_8);
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		assertEquals("rc1-fingerprint", storage.stateFiles().readRuntimeLenient().restartLoop.fingerprint);
		assertEquals(2, storage.stateFiles().readRuntimeLenient().restartLoop.allowedRestarts);
	}

	// ---- overlay snapshots ----

	@Test
	void identicalOverlayRowsDoNotReplaceStateFile() throws Exception {
		ClientStorage storage = storage();
		OverlayRows.removeLegacy(storage, "abcdefg", "config/deleted.txt");
		Path stateFile = storage.stateFile();
		BasicFileAttributes before = Files.readAttributes(stateFile, BasicFileAttributes.class);
		byte[] contents = Files.readAllBytes(stateFile);
		OverlayRows.removeLegacy(storage, "abcdefg", "config/deleted.txt");
		BasicFileAttributes after = Files.readAttributes(stateFile, BasicFileAttributes.class);
		if (before.fileKey() != null && after.fileKey() != null) assertEquals(before.fileKey(), after.fileKey());
		assertArrayEquals(contents, Files.readAllBytes(stateFile));
	}

	@Test
	void snapshotReadsCASRefsWithoutTouchingTheFileCache() throws Exception {
		ClientStorage storage = storage();
		String hash = ClientStoreFixtures.store(storage, "overlay");
		OverlayRows.putLegacy(
				storage, "abcdefg", "config/example.txt", hash, "overlay".getBytes(StandardCharsets.UTF_8).length);
		OverlayRows.removeLegacy(storage, "abcdefg", "config/deleted.txt");
		ClientOverlaySnapshot first = storage.overlaySnapshot("abcdefg");
		ClientOverlaySnapshot second = storage.overlaySnapshot("abcdefg");
		assertEquals(first, second);
		assertEquals(first.digest(), storage.overlayDigest("abcdefg"));
		assertEquals(hash, first.row("config/example.txt", "", -1).state().sha1());
		assertFalse(Files.exists(storage.fileCacheFile()));
	}

	@Test
	void digestIsOrderIndependent() throws Exception {
		ClientStorage storage = storage();
		String hash = ClientStoreFixtures.store(storage, "physical");
		OverlayRows.putLegacy(
				storage, "abcdefg", "config/physical.txt", hash, "physical".getBytes(StandardCharsets.UTF_8).length);
		OverlayRows.remove(storage, "abcdefg", "config/other.txt", hash, 8);
		ClientOverlaySnapshot snapshot = storage.overlaySnapshot("abcdefg");
		List<ClientOverlaySnapshot.Row> reversed = new ArrayList<>(snapshot.list());
		Collections.reverse(reversed);
		assertEquals(snapshot.digest(), ClientOverlaySnapshot.of(reversed).digest());
	}

	@Test
	void aRowAnswersOnlyTheVersionItWasMadeAgainstAndALegacyRowAnswersAny() throws Exception {
		ClientStorage storage = storage();
		String edit = ClientStoreFixtures.store(storage, "edit");
		String base = "a".repeat(40);
		String other = "b".repeat(40);
		OverlayRows.put(storage, "abcdefg", "config/exact.txt", base, 4, edit, 4);
		ClientOverlaySnapshot exact = storage.overlaySnapshot("abcdefg");
		assertEquals(edit, exact.intent("config/exact.txt", base, 4).sha1());
		assertNull(exact.intent("config/exact.txt", other, 4), "a changed server version is not answered");
		assertNull(exact.intent("config/exact.txt", base, 5), "the size is part of the version");
		assertEquals(edit, exact.intent("CONFIG/Exact.txt", base, 4).sha1(), "paths match case-folded");

		OverlayRows.removeLegacy(storage, "abcdefg", "config/exact.txt");
		ClientOverlaySnapshot both = storage.overlaySnapshot("abcdefg");
		assertEquals(edit, both.intent("config/exact.txt", base, 4).sha1(), "the exact row wins over a legacy one");
		assertFalse(both.intent("config/exact.txt", other, 4).regularFile(), "a legacy row answers any version");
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
		new PackLifecycle(storage).forgetModpack("pack111");
		assertFalse(RelayConsent.isRelayed(storage, "pack111"));
	}

	@Test
	void anUnreadableStateFileFailsLoudly() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.stateFile().getParent());
		Files.writeString(storage.stateFile(), "{\"schemaVersion\": 7, \"relayedPacks\": [\"pack111\"]}");
		assertThrows(Exception.class, () -> RelayConsent.isRelayed(storage, "pack111"));
	}

	@Test
	void legacyRc7RepairJournalIsDiscardedLoudlyWhenStorageOpens() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path legacy = game.resolve(StoragePaths.CLIENT_REPAIR_FILE);
		Files.createDirectories(legacy.getParent());
		Files.writeString(
				legacy,
				"{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\""
						+ HashUtils.sha1("rc7".getBytes(StandardCharsets.UTF_8)) + "\",\"selectionDigest\":\""
						+ HashUtils.sha1("selection".getBytes(StandardCharsets.UTF_8))
						+ "\",\"editableResets\":[],\"unownedMods\":[]}",
				StandardCharsets.UTF_8);
		try (LogCapture capture = LogCapture.attach(ClientStateLegacyImport.class)) {
			TestDataRoot.open(game, temporaryDirectory.resolve("data"));
			assertFalse(Files.exists(legacy), "the second repair journal is stale intent now");
			assertTrue(
					capture.messages().stream().anyMatch(message -> message.contains("legacy offline repair journal")),
					() -> "storage open did not say why it deleted the rc.7 journal: " + capture.messages());
		}
	}

	@Test
	void legacyRc7RepairJournalRecoversArchivedBytesBeforeTheReceiptDropsThem() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("recover-game"));
		Path data = temporaryDirectory.resolve("recover-data");
		ClientStorage storage = TestDataRoot.open(game, data);
		byte[] bytes = "archived player mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		Path object = storage.objectFile(hash);
		Files.createDirectories(object.getParent());
		Files.write(object, bytes);
		ClientStorage.forget(game);
		Path legacy = game.resolve(StoragePaths.CLIENT_REPAIR_FILE);
		Files.createDirectories(legacy.getParent());
		Files.writeString(
				legacy,
				"{\"schemaVersion\":1,\"modpackId\":\"abc1234\",\"contentToken\":\""
						+ HashUtils.sha1("rc7".getBytes(StandardCharsets.UTF_8)) + "\",\"selectionDigest\":\""
						+ HashUtils.sha1("selection".getBytes(StandardCharsets.UTF_8))
						+ "\",\"editableResets\":[],\"unownedMods\":[{\"logicalPath\":\"mods/player-archived.jar\",\"objectHash\":\""
						+ hash + "\",\"size\":" + bytes.length + "}]}",
				StandardCharsets.UTF_8);
		ClientStorage reopened = TestDataRoot.open(game, data);
		Path recovered = RecoveredFiles.path(reopened, "mods/player-archived.jar", hash);
		assertFalse(Files.exists(legacy), "the legacy journal is gone");
		assertArrayEquals(bytes, Files.readAllBytes(recovered), "the bytes the legacy journal archived survive");
	}

	@Test
	void aCommittedPointerKeepsADetachmentDeclaredAfterItWasBuilt() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file"));
		TestPacks.stageGeneration(storage, document);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		ActivePointer next = ActivePointer.committed(document, selection, List.of(), ActivePointer.Detachment.KEEP);
		new ProjectionOwnership(storage).declareDetached(document.manifest().modpackId());
		storage.writeActiveState(next);
		assertTrue(storage.readActiveState().detached);
		PackDocument other = otherPack();
		TestPacks.stageGeneration(storage, other);
		storage.writeActiveState(ActivePointer.committed(other, selection, List.of(), ActivePointer.Detachment.KEEP));
		assertFalse(storage.readActiveState().detached);
	}

	@Test
	void aVisitAndItsWayBackSurviveARestartOfTheGame() throws Exception {
		ClientStorage storage = storage();
		PackDocument home = TestPacks.document(TestPacks.manifest("home", "config/home.txt", "home-file"));
		PackDocument visited = otherPack();
		TestPacks.stageGeneration(storage, home);
		TestPacks.stageGeneration(storage, visited);
		storage.writeActiveState(new ActivePointer(home, null));
		new ProjectionOwnership(storage).declareDetached(home.manifest().modpackId());
		storage.noteVisit(visited.manifest().modpackId());
		storage.writeActiveState(new ActivePointer(visited, null));

		PackVisit afterRestart = new ClientStateFiles(
				storage.stateFile(), storage.gameDirectory().resolve(StoragePaths.CLIENT_RUNTIME_FILE),
				storage.gameDirectory().resolve(StoragePaths.CLIENT_MUTATION_LOCK_FILE)).snapshot().openVisit();

		assertEquals(
				new PackVisit(visited.manifest().modpackId(), home.manifest().modpackId(), home.contentToken(), true),
				afterRestart);
		assertNull(
				ClientStateFiles.readActiveForBootGate(storage.gameDirectory()),
				"The boot ends the visit, so its gates must not see the visited pack as active");
	}

	// ---- helpers ----

	private ClientStorage storage() throws Exception {
		return TestDataRoot
				.open(Files.createDirectories(temporaryDirectory.resolve("game")), temporaryDirectory.resolve("data"));
	}

	private static PackDocument otherPack() {
		ModpackJsons.CompleteModpackContentFields otherFields = new ModpackJsons.CompleteModpackContentFields();
		otherFields.modpackId = "def5678";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields otherGroup = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		otherGroup.selection = GroupSelectionMode.OPTIONAL;
		otherGroup.files = Map.of(
				"config/pack.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						"9", false, HashUtils.sha1("pack-file".getBytes(StandardCharsets.UTF_8)), null));
		otherFields.groups = Map.of("main", otherGroup);
		return TestPacks.document(GroupManifestValidator.validate(otherFields));
	}

	private static List<Path> evidence(Path file) throws IOException {
		try (Stream<Path> siblings = Files.list(file.getParent())) {
			return siblings
					.filter(
							path -> path.getFileName()
									.toString()
									.startsWith(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER))
					.toList();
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
			return paths.filter(path -> Files.isRegularFile(path))
					.collect(Collectors.toMap(path -> path, path -> readAttributes(path)));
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

	private static final class LogCapture extends AbstractAppender implements AutoCloseable {
		private final List<String> messages = new CopyOnWriteArrayList<>();
		private final Logger logger;

		private LogCapture(Logger logger) {
			super("legacy-repair-capture", null, null, true, null);
			this.logger = logger;
		}

		static LogCapture attach(Class<?> type) {
			LoggerContext context = (LoggerContext) LogManager.getContext(false);
			Logger logger = context.getLogger(type.getName());
			LogCapture capture = new LogCapture(logger);
			capture.start();
			logger.addAppender(capture);
			return capture;
		}

		@Override
		public void append(LogEvent event) {
			if (event.getLevel().intLevel() <= Level.WARN.intLevel()) {
				messages.add(event.getMessage().getFormattedMessage());
			}
		}

		List<String> messages() {
			return List.copyOf(messages);
		}

		@Override
		public void close() {
			logger.removeAppender(this);
			stop();
		}
	}
}
