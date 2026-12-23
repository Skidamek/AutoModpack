package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.OwnershipLedger;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

class OfflineRepairTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void rebuildsCorruptCasFromVerifiedProjectionBeforeRepairingMaterialization() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", false, hash, expectedBytes.length));
		write(storage.activePath("config/settings.json"), expectedBytes);
		write(storage.objectFile(hash), "broken-object".getBytes(StandardCharsets.UTF_8));
		write(storage.gamePath("config/settings.json"), "broken-live".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair.apply(before);

		assertEquals(2, before.findings().size());
		assertEquals(1, receipt.repairedCasObjects());
		assertEquals(1, receipt.repairedMaterializedFiles());
		assertTrue(receipt.complete());
		assertTrue(FileIntegrity.matches(storage.objectFile(hash), expectedBytes.length, hash));
		assertTrue(FileIntegrity.matches(storage.gamePath("config/settings.json"), expectedBytes.length, hash));
	}

	/** A repair relinks the exact damaged projection path to its CAS object without touching the live tree. */
	@Test
	void relinkingTheProjectionRepairsTheMaterializedFile() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "mod-bytes".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(storage, new FileSpec("mods/a.jar", false, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("mods/a.jar"), "damaged".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Receipt receipt = repair
				.apply(repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of())));

		assertEquals(1, receipt.repairedMaterializedFiles());
		assertTrue(FileIntegrity.matches(storage.activePath("mods/a.jar"), expectedBytes.length, hash));
	}

	/** A repair's journal names only what it repairs, also one rc.10 left waiting, so every other pack file stays. */
	@Test
	void repairingOneProjectionFileLeavesTheOthersInPlace() throws Exception {
		ClientStorage storage = storage();
		byte[] kept = "kept".getBytes(StandardCharsets.UTF_8);
		byte[] repaired = "repaired".getBytes(StandardCharsets.UTF_8);
		SelectedModpackTarget target = install(
				storage, new FileSpec("mods/kept.jar", false, HashUtils.sha1(kept), kept.length),
				new FileSpec("mods/lost.jar", false, "0".repeat(40), 4),
				new FileSpec("mods/repaired.jar", false, HashUtils.sha1(repaired), repaired.length));
		write(storage.objectFile(HashUtils.sha1(kept)), kept);
		write(storage.objectFile(HashUtils.sha1(repaired)), repaired);
		write(storage.activePath("mods/kept.jar"), kept);
		write(storage.activePath("mods/lost.jar"), "damaged, and stored nowhere".getBytes(StandardCharsets.UTF_8));
		write(storage.activePath("mods/repaired.jar"), "damaged".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Receipt receipt = repair
				.apply(repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of())));

		assertEquals(1, receipt.repairedMaterializedFiles());
		assertEquals("kept", Files.readString(storage.activePath("mods/kept.jar")));
		assertEquals("repaired", Files.readString(storage.activePath("mods/repaired.jar")));
		assertEquals("damaged, and stored nowhere", Files.readString(storage.activePath("mods/lost.jar")));
	}

	/** A held live reset only lands the live stage; the projection stage it never reached stays owed and its replay repairs the jar. */
	@Test
	void aHeldResetLeavesTheUnrunProjectionRepairOwedForTheReplay() throws Exception {
		ClientStorage storage = storage();
		byte[] configBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String configHash = HashUtils.sha1(configBytes);
		byte[] jarBytes = "mod-bytes".getBytes(StandardCharsets.UTF_8);
		String jarHash = HashUtils.sha1(jarBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, configHash, configBytes.length),
				new FileSpec("mods/a.jar", false, jarHash, jarBytes.length));
		write(storage.objectFile(configHash), configBytes);
		write(storage.objectFile(jarHash), jarBytes);
		write(storage.activePath("config/settings.json"), configBytes);
		write(storage.activePath("mods/a.jar"), "damaged".getBytes(StandardCharsets.UTF_8));
		Path liveConfig = write(
				storage.gamePath("config/settings.json"), "my-local-edit".getBytes(StandardCharsets.UTF_8));
		Path normalizedLiveConfig = liveConfig.toAbsolutePath().normalize();
		OfflineRepair.Prepared prepared = new OfflineRepair(storage)
				.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair repair = new OfflineRepair(storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path path) throws FileSystemException {
				if (path.equals(normalizedLiveConfig)) {
					throw new FileSystemException(
							path.toString(), null,
							"The process cannot access the file because it is being used by another process");
				}
			}
		});

		OfflineRepair.Receipt receipt = repair.apply(prepared, Set.of("config/settings.json"), Set.of());
		assertTrue(receipt.waiting());
		assertTrue(receipt.complete(), "a file waiting to be written is not damaged");
		UpdateJournal.Cursor owed = new UpdateJournal(storage).read();
		assertNotNull(owed);
		assertEquals(UpdateTransaction.Phase.LANDING, owed.phase());
		assertTrue(
				owed.transaction()
						.plan()
						.files()
						.stream()
						.filter(row -> row.root() == UpdatePlan.Root.PROJECTION)
						.anyMatch(row -> !row.landed()),
				"the unrun projection repair must stay owed after the live row is held");
		assertEquals("damaged", Files.readString(storage.activePath("mods/a.jar"), StandardCharsets.UTF_8));

		assertInstanceOf(UpdateCommit.Applied.class, new UpdateCommit(storage).run(new UpdateCommit.Recover()));

		assertTrue(
				FileIntegrity.matches(storage.activePath("mods/a.jar"), jarBytes.length, jarHash),
				"the replay repairs the projection jar whose stage had not run");
		assertEquals("server-default", Files.readString(liveConfig, StandardCharsets.UTF_8));
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void editableModCopiesAreNotOfferedForArchive() throws Exception {
		ClientStorage storage = storage();
		byte[] packBytes = "pack-mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(packBytes);
		SelectedModpackTarget target = install(storage, new FileSpec("mods/edit.jar", true, hash, packBytes.length));
		write(storage.activePath("mods/edit.jar"), packBytes);
		byte[] edited = "player-mod".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath("mods/edit.jar"), edited);
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));

		// The live copy of an editable mod belongs to the pack until the player removes it; its divergence is a reset candidate, not unowned clutter.
		assertTrue(before.unownedModPaths().isEmpty());
		assertEquals(
				Set.of("mods/edit.jar"),
				before.editableResetCandidates()
						.stream()
						.map(OfflineRepair.EditableResetCandidate::logicalPath)
						.collect(Collectors.toSet()));
	}

	@Test
	void reportsUnavailableBytesWithoutChangingDamagedFiles() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "unavailable".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", false, hash, expectedBytes.length));
		byte[] corrupt = "damaged".getBytes(StandardCharsets.UTF_8);
		write(storage.objectFile(hash), corrupt);
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair.apply(before);

		assertTrue(before.requiresUpdate());
		assertEquals(0, receipt.repairedCasObjects());
		assertEquals(0, receipt.repairedMaterializedFiles());
		assertFalse(receipt.complete());
		assertEquals("damaged", Files.readString(storage.objectFile(hash), StandardCharsets.UTF_8));
	}

	@Test
	void treatsEditableDifferenceAsResetCandidateWithoutResettingIt() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		Path live = storage.gamePath("config/settings.json");
		write(live, "my-local-edit".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared prepared = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair.apply(prepared);

		assertTrue(prepared.healthy());
		assertEquals(
				Set.of("config/settings.json"),
				prepared.editableResetCandidates()
						.stream()
						.map(OfflineRepair.EditableResetCandidate::logicalPath)
						.collect(Collectors.toSet()));
		assertEquals("my-local-edit", Files.readString(live, StandardCharsets.UTF_8));
		assertEquals(0, receipt.repairedMaterializedFiles());
	}

	@Test
	void appliesOnlySelectedEditableResetsAndUnownedModArchival() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		Path live = write(storage.gamePath("config/settings.json"), "my-local-edit".getBytes(StandardCharsets.UTF_8));
		Path protectedJar = write(
				storage.modsDirectory().resolve("automodpack.jar"), "self".getBytes(StandardCharsets.UTF_8));
		Path extra = write(storage.modsDirectory().resolve("extra.jar"), "extra".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared prepared = repair
				.inspect(new OfflineRepair.Request(target, Set.of(), protectedJar, Set.of()));
		OfflineRepair.Receipt receipt = repair
				.apply(prepared, Set.of("config/settings.json"), Set.of("mods/extra.jar"));

		assertEquals(1, receipt.resetEditableFiles());
		assertEquals(1, receipt.archivedUnownedMods());
		assertTrue(FileIntegrity.matches(live, expectedBytes.length, hash));
		assertFalse(Files.exists(extra));
		assertTrue(Files.exists(protectedJar));
		assertFalse(ClientStateJournal.open(storage).entries().isEmpty());
		assertEquals(ClientStateJournal.Kind.REPAIR, ClientStateJournal.open(storage).head().kind());
	}

	@Test
	void aResetFileNoLongerNeedsTheStoredCopyOfTheEditItReplaced() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		byte[] editBytes = "my-local-edit".getBytes(StandardCharsets.UTF_8);
		String editHash = HashUtils.sha1(editBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		write(storage.gamePath("config/settings.json"), "my-newer-edit".getBytes(StandardCharsets.UTF_8));
		storage.applyOverlayRows(
				target.manifest().modpackId(),
				List.of(
						new ClientOverlaySnapshot.Row(
								"config/settings.json", hash, expectedBytes.length,
								new UpdatePlan.FileState(editHash, editBytes.length, true))),
				Set.of());
		assertNotNull(
				OverlayRows.row(
						storage, target.manifest().modpackId(), "config/settings.json", hash, expectedBytes.length));

		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Prepared prepared = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		assertTrue(
				prepared.requiresUpdate(), "the saved edit's stored copy is gone and nothing on disk holds its bytes");
		OfflineRepair.Receipt receipt = repair.apply(prepared, Set.of("config/settings.json"), Set.of());

		assertTrue(receipt.complete());
		assertEquals("server-default", Files.readString(storage.gamePath("config/settings.json")));

		// The next plan forgets the edit, whether or not the game was closed right after the repair.
		PlannerTableFixtures.read(storage, target);
		assertNull(
				OverlayRows.row(
						storage, target.manifest().modpackId(), "config/settings.json", hash, expectedBytes.length));
	}

	@Test
	void repairDetectsAndRemovesUnexpectedExtraFilesInActiveProjection() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "expected-mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("mods/expected.jar", false, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("mods/expected.jar"), expectedBytes);
		Path stray = write(storage.activePath("mods/stray-extra.jar"), "stray".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared prepared = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		assertFalse(prepared.healthy());
		assertTrue(
				prepared.findings()
						.stream()
						.anyMatch(
								finding -> finding.place() == OfflineRepair.Place.PROJECTION
										&& finding.logicalPath().equals("mods/stray-extra.jar")
										&& finding.condition() == OfflineRepair.Condition.UNEXPECTED
										&& finding.locallyRepairable()));

		OfflineRepair.Receipt receipt = repair.apply(prepared, Set.of(), Set.of());
		assertTrue(receipt.after().healthy());
		assertFalse(Files.exists(stray));
		assertTrue(Files.exists(storage.activePath("mods/expected.jar")));
	}

	@Test
	void repairCheckpointCapturesReplacedBytesWhenATimelineExists() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		byte[] editedBytes = "my-local-edit".getBytes(StandardCharsets.UTF_8);
		write(storage.gamePath("config/settings.json"), editedBytes);
		Path extra = write(storage.modsDirectory().resolve("extra.jar"), "extra".getBytes(StandardCharsets.UTF_8));
		String extraHash = HashUtils.getHash(extra);
		String editedHash = HashUtils.sha1(editedBytes);
		ClientObjectStore.storeObject(storage, hash, expectedBytes);
		ClientObjectStore.storeObject(storage, editedHash, editedBytes);
		ClientObjectStore.storeObject(storage, extraHash, "extra".getBytes(StandardCharsets.UTF_8));
		InstanceTree tree = InstanceTree.of(
				InstanceTree.LiveIdentity.empty(),
				List.of(
						new InstanceTree.TrackedFile(
								UpdatePlan.Root.GAME_DIR, "", "config/settings.json", hash, expectedBytes.length)));
		ClientStateJournal.open(storage)
				.append(tree, ClientStateJournal.Kind.INSTALL, target.manifest().modpackId(), "txn-1");
		OfflineRepair repair = new OfflineRepair(storage);

		repair.apply(
				repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of())),
				Set.of("config/settings.json"), Set.of("mods/extra.jar"));

		assertEquals(ClientStateJournal.Kind.REPAIR, ClientStateJournal.open(storage).head().kind());
		assertEquals(0, ClientObjectStore.pruneUnreachableObjects(storage).deletedObjectCount());
		assertTrue(Files.exists(storage.objectFile(editedHash)));
		assertTrue(Files.exists(storage.objectFile(extraHash)));
	}

	@Test
	void interruptedRepairResumesThroughTheUpdateTransactionJournal() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		Path live = write(storage.gamePath("config/settings.json"), "my-local-edit".getBytes(StandardCharsets.UTF_8));
		Path extra = write(storage.modsDirectory().resolve("extra.jar"), "extra".getBytes(StandardCharsets.UTF_8));
		OfflineRepair.Request request = new OfflineRepair.Request(target, Set.of(), null, Set.of());
		OfflineRepair.Prepared prepared = new OfflineRepair(storage).inspect(request);
		OfflineRepair repair = new OfflineRepair(storage, new UpdateCommit.Probe() {
			@Override
			public void beforeWrite(Path target) {
				if (target.equals(extra.toAbsolutePath().normalize())) {
					throw new IllegalStateException("simulated power loss");
				}
			}
		});

		assertThrows(
				IllegalStateException.class,
				() -> repair.apply(prepared, Set.of("config/settings.json"), Set.of("mods/extra.jar")));

		assertTrue(FileIntegrity.matches(live, expectedBytes.length, hash), "the operation before the crash landed");
		assertTrue(Files.exists(extra), "the operation after the crash stays owed");
		assertTrue(Files.exists(storage.transactionFile()));
		UpdateJournal.Cursor pending = new UpdateJournal(storage).read();
		assertEquals(UpdateTransaction.Purpose.REPAIR, pending.transaction().purpose);
		assertEquals(UpdateTransaction.Phase.LANDING, pending.phase());

		assertInstanceOf(UpdateCommit.Applied.class, new UpdateCommit(storage).run(new UpdateCommit.Recover()));

		assertFalse(Files.exists(extra));
		assertFalse(Files.exists(storage.transactionFile()));
		String extraHash = HashUtils.sha1("extra".getBytes(StandardCharsets.UTF_8));
		assertTrue(
				Files.exists(
						storage.recoveredDirectory()
								.resolve("mods")
								.resolve("extra-" + extraHash.substring(0, 8) + ".jar")),
				"an archived unowned mod keeps a human-facing copy");
	}

	@Test
	void aRepairCrashAfterItsLiveWritesNeverRewritesThemOnReplay() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-default".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		Path live = write(storage.gamePath("config/settings.json"), "my-local-edit".getBytes(StandardCharsets.UTF_8));
		OfflineRepair.Prepared prepared = new OfflineRepair(storage)
				.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair repair = new OfflineRepair(storage, new UpdateCommit.Probe() {
			@Override
			public void reached(UpdateCommit.Step step) {
				if (step == UpdateCommit.Step.FINALIZED) throw new IllegalStateException("simulated power loss");
			}
		});

		assertThrows(
				IllegalStateException.class, () -> repair.apply(prepared, Set.of("config/settings.json"), Set.of()));
		assertTrue(FileIntegrity.matches(live, expectedBytes.length, hash), "the live reset landed before the crash");
		assertEquals(UpdateTransaction.Phase.LANDING, new UpdateJournal(storage).read().phase());

		byte[] editedAfterCrash = "edited-after-the-crash".getBytes(StandardCharsets.UTF_8);
		Files.write(live, editedAfterCrash);
		assertInstanceOf(UpdateCommit.Applied.class, new UpdateCommit(storage).run(new UpdateCommit.Recover()));

		assertEquals(
				"edited-after-the-crash", Files.readString(live, StandardCharsets.UTF_8),
				"a replay never writes a landed file again");
		assertFalse(Files.exists(storage.transactionFile()));
	}

	@Test
	void reportsUnownedModsButProtectsOnlyTheExactLoadedJar() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "server-mod".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("mods/server.jar", false, hash, expectedBytes.length));
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("mods/server.jar"), expectedBytes);
		Path protectedJar = write(
				storage.modsDirectory().resolve("automodpack.jar"), "self".getBytes(StandardCharsets.UTF_8));
		write(storage.modsDirectory().resolve("extra.jar"), "extra".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);
		boolean fileCacheExistedBefore = Files.exists(storage.fileCacheFile());
		boolean modCacheExistedBefore = Files.exists(storage.modCacheFile());

		OfflineRepair.Prepared prepared = repair
				.inspect(new OfflineRepair.Request(target, Set.of(), protectedJar, Set.of()));

		assertEquals(List.of("mods/extra.jar"), prepared.unownedModPaths());
		assertTrue(prepared.healthy());
		assertEquals(fileCacheExistedBefore, Files.exists(storage.fileCacheFile()));
		assertEquals(modCacheExistedBefore, Files.exists(storage.modCacheFile()));
	}

	@Test
	void repairsTheActiveDetachedGenerationByteExactWhileSyncStaysGated() throws Exception {
		ClientStorage storage = storage();
		byte[] expectedBytes = "detached-generation".getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(expectedBytes);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", false, hash, expectedBytes.length));
		storage.setDetached(target.manifest().modpackId(), true);
		write(storage.objectFile(hash), expectedBytes);
		write(storage.activePath("config/settings.json"), expectedBytes);
		write(storage.gamePath("config/settings.json"), "damaged-live".getBytes(StandardCharsets.UTF_8));
		List<JournalEntry> journalBefore = new PackMirror(storage).journalEntries(target.manifest().modpackId());
		// The repair request is built the way ClientOfflineRepair builds it: the mirror + CAS + active-state reconstruction.
		SelectedModpackTarget active = new ClientGenerationStore(storage).readActiveTarget(ClientPlatform.current())
				.orElseThrow();
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared prepared = repair.inspect(new OfflineRepair.Request(active, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair.apply(prepared);

		assertEquals(
				target.document().contentToken(), prepared.contentToken(),
				"the repair target is the active detached generation");
		assertTrue(receipt.complete());
		assertTrue(FileIntegrity.matches(storage.gamePath("config/settings.json"), expectedBytes.length, hash));
		assertTrue(FileIntegrity.matches(storage.activePath("config/settings.json"), expectedBytes.length, hash));
		assertTrue(storage.isDetached(target.manifest().modpackId()), "repair keeps the pack detached");
		assertEquals(target.document().contentToken(), storage.readActiveState().contentToken);
		assertEquals(
				journalBefore, new PackMirror(storage).journalEntries(target.manifest().modpackId()),
				"repair never rewrites the mirror");
	}

	@Test
	void leavesOnlyUnavailableFindingsAfterApplyingEveryLocalRepair() throws Exception {
		ClientStorage storage = storage();
		byte[] alpha = "amp-autotest-alpha-v2\n".getBytes(StandardCharsets.UTF_8);
		byte[] beta = "{\"id\":\"beta\",\"value\":43}".getBytes(StandardCharsets.UTF_8);
		byte[] delta = "delta-v2\n".getBytes(StandardCharsets.UTF_8);
		byte[] shared = "pack-a-default\n".getBytes(StandardCharsets.UTF_8);
		byte[] edited = "pack-a-local\n".getBytes(StandardCharsets.UTF_8);
		String alphaHash = HashUtils.sha1(alpha);
		String betaHash = HashUtils.sha1(beta);
		String deltaHash = HashUtils.sha1(delta);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/alpha.txt", false, alphaHash, alpha.length),
				new FileSpec("config/beta.json", false, betaHash, beta.length),
				new FileSpec("config/delta.txt", false, deltaHash, delta.length),
				new FileSpec("config/shared.txt", true, HashUtils.sha1(shared), shared.length));
		String modpackId = target.manifest().modpackId();
		for (byte[] content : List.of(alpha, beta, delta, shared)) {
			String hash = HashUtils.sha1(content);
			write(storage.objectFile(hash), content);
		}
		link(storage.objectFile(alphaHash), storage.activePath("config/alpha.txt"));
		link(storage.objectFile(betaHash), storage.activePath("config/beta.json"));
		link(storage.objectFile(deltaHash), storage.activePath("config/delta.txt"));
		link(storage.objectFile(HashUtils.sha1(shared)), storage.activePath("config/shared.txt"));
		write(storage.gamePath("config/alpha.txt"), alpha);
		write(storage.gamePath("config/beta.json"), beta);
		write(storage.gamePath("config/delta.txt"), delta);
		write(storage.gamePath("config/shared.txt"), shared);
		Path unowned = write(
				storage.modsDirectory().resolve("local-unowned.jar"), "unowned".getBytes(StandardCharsets.UTF_8));
		StateHistory.snapshotIfDirty(storage, Set.of(), ClientStateJournal.Kind.INSTALL, modpackId, "install");
		write(storage.gamePath("config/shared.txt"), edited);
		String editedHash = HashUtils.sha1(edited);
		ClientObjectStore.storeObject(storage, editedHash, edited);
		OverlayRows.putLegacy(storage, modpackId, "config/shared.txt", editedHash, edited.length);
		byte[] corrupt = "AutoModpack autotester deliberate corruption\n".getBytes(StandardCharsets.UTF_8);
		corruptInPlace(storage.objectFile(alphaHash), corrupt);
		corruptInPlace(storage.gamePath("config/beta.json"), corrupt);
		Files.deleteIfExists(storage.objectFile(deltaHash));
		Files.deleteIfExists(storage.activePath("config/delta.txt"));
		Files.deleteIfExists(storage.gamePath("config/delta.txt"));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair
				.apply(before, Set.of("config/shared.txt"), Set.of("mods/local-unowned.jar"));

		assertEquals(List.of("mods/local-unowned.jar"), before.unownedModPaths());
		OfflineRepair.Prepared after = receipt.after();
		Set<String> repairable = after.findings()
				.stream()
				.filter(OfflineRepair.Finding::locallyRepairable)
				.map(finding -> finding.place() + " " + finding.logicalPath())
				.collect(Collectors.toSet());
		assertEquals(Set.of(), repairable, "every locally repairable byte must be repaired");
		assertTrue(
				after.findings()
						.stream()
						.allMatch(
								finding -> finding.condition() == OfflineRepair.Condition.MISSING
										&& finding.logicalPath().equals("config/delta.txt")),
				() -> "only the unavailable delta may remain: " + after.findings());
		assertTrue(after.editableResetCandidates().isEmpty());
		assertTrue(after.unownedModPaths().isEmpty());
		assertTrue(after.requiresUpdate());
		assertFalse(Files.exists(unowned));
		assertEquals(
				"pack-a-default\n", Files.readString(storage.gamePath("config/shared.txt"), StandardCharsets.UTF_8));
		assertEquals(
				"amp-autotest-alpha-v2\n",
				Files.readString(storage.gamePath("config/alpha.txt"), StandardCharsets.UTF_8));
		assertEquals(
				"{\"id\":\"beta\",\"value\":43}",
				Files.readString(storage.gamePath("config/beta.json"), StandardCharsets.UTF_8));
	}

	@Test
	void repairCleansALongDeletedConfigThatUpdatesLeaveAlone() throws Exception {
		ClientStorage storage = storage();
		byte[] kept = "kept".getBytes(StandardCharsets.UTF_8);
		byte[] old = "old-config".getBytes(StandardCharsets.UTF_8);
		byte[] crash = "crash".getBytes(StandardCharsets.UTF_8);
		Map<String, byte[]> earlier = new LinkedHashMap<>();
		earlier.put("config/kept.toml", kept);
		earlier.put("config/old.toml", old);
		earlier.put("crash-reports/crash.txt", crash);
		OwnershipLedger parent = TestPacks.document(manifest(earlier)).ownershipLedger();
		PackDocument document = TestPacks
				.document(manifest(Map.of("config/kept.toml", kept)), parent, TestPacks.CREATED);
		SelectedModpackTarget target = installDocument(storage, document);
		write(storage.activePath("config/kept.toml"), kept);
		write(storage.gamePath("config/kept.toml"), kept);
		Path oldConfig = write(storage.gamePath("config/old.toml"), old);
		Path crashReport = write(storage.gamePath("crash-reports/crash.txt"), crash);
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		OfflineRepair.Receipt receipt = repair.apply(before, Set.of(), Set.of());

		assertEquals(List.of("config/old.toml"), before.ledgerTombstonePaths());
		assertEquals(1, receipt.archivedUnownedMods());
		assertFalse(Files.exists(oldConfig));
		assertTrue(Files.exists(crashReport));
		assertTrue(
				FileIntegrity.matches(storage.objectFile(HashUtils.sha1(old)), old.length, HashUtils.sha1(old)),
				"the deleted config stays recoverable");
		assertTrue(receipt.after().ledgerTombstonePaths().isEmpty());
	}

	/** A case-only rename leaves a tombstone that folds onto the shipped path; repair never treats it as a file to delete, on any disk. */
	@Test
	void repairNeverDeletesThroughATombstoneThatFoldsOntoAShippedPath() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "same-bytes".getBytes(StandardCharsets.UTF_8);
		OwnershipLedger parent = TestPacks.document(manifest(Map.of("config/Foo.toml", bytes))).ownershipLedger();
		PackDocument document = TestPacks
				.document(manifest(Map.of("config/foo.toml", bytes)), parent, TestPacks.CREATED);
		SelectedModpackTarget target = installDocument(storage, document);
		write(storage.activePath("config/foo.toml"), bytes);
		Path shipped = write(storage.gamePath("config/foo.toml"), bytes);
		Path otherSpelling = storage.gamePath("config/Foo.toml");
		if (!Files.exists(otherSpelling)) write(otherSpelling, bytes);

		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		repair.apply(before, Set.of(), Set.of());

		assertEquals(List.of(), before.ledgerTombstonePaths());
		assertTrue(Files.exists(shipped));
	}

	/** On a case-insensitive disk (NTFS, default APFS) a case-only rename names one file under both spellings: repair must not delete what the pack ships. */
	@Test
	void repairKeepsTheShippedFileAfterACaseOnlyRenameOnACaseInsensitiveDisk() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "same-bytes".getBytes(StandardCharsets.UTF_8);
		OwnershipLedger parent = TestPacks.document(manifest(Map.of("config/Foo.toml", bytes))).ownershipLedger();
		PackDocument document = TestPacks
				.document(manifest(Map.of("config/foo.toml", bytes)), parent, TestPacks.CREATED);
		SelectedModpackTarget target = installDocument(storage, document);
		write(storage.activePath("config/foo.toml"), bytes);
		Path shipped = write(storage.gamePath("config/foo.toml"), bytes);
		assumeTrue(Files.exists(storage.gamePath("config/Foo.toml")), "needs a case-insensitive filesystem");

		OfflineRepair repair = new OfflineRepair(storage);
		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		repair.apply(before, Set.of(), Set.of());

		assertEquals(List.of(), before.ledgerTombstonePaths(), "the tombstoned spelling is the shipped file");
		assertTrue(Files.exists(shipped));
	}

	@Test
	void aDirectoryAtAnEditablePathIsReportedUnsupportedAndOtherRepairsContinue() throws Exception {
		ClientStorage storage = storage();
		byte[] editableDefault = "server-config".getBytes(StandardCharsets.UTF_8);
		String editableHash = HashUtils.sha1(editableDefault);
		byte[] mod = "pack-mod".getBytes(StandardCharsets.UTF_8);
		String modHash = HashUtils.sha1(mod);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, editableHash, editableDefault.length),
				new FileSpec("mods/a.jar", false, modHash, mod.length));
		write(storage.objectFile(editableHash), editableDefault);
		write(storage.objectFile(modHash), mod);
		write(storage.activePath("config/settings.json"), editableDefault);
		write(storage.activePath("mods/a.jar"), "damaged".getBytes(StandardCharsets.UTF_8));
		Path editableLive = storage.gamePath("config/settings.json");
		Files.createDirectories(editableLive);
		Path kept = write(editableLive.resolve("kept.txt"), "kept".getBytes(StandardCharsets.UTF_8));
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		assertUnsupportedEditableFinding(before, editableHash);
		OfflineRepair.Receipt receipt = repair.apply(before);

		assertEquals(1, receipt.repairedMaterializedFiles());
		assertTrue(FileIntegrity.matches(storage.activePath("mods/a.jar"), mod.length, modHash));
		assertTrue(Files.isDirectory(editableLive, LinkOption.NOFOLLOW_LINKS));
		assertEquals("kept", Files.readString(kept, StandardCharsets.UTF_8));
		assertTrue(
				receipt.after()
						.findings()
						.stream()
						.allMatch(finding -> finding.condition() == OfflineRepair.Condition.UNSUPPORTED_PATH));
	}

	@Test
	void aSymlinkAtAnEditablePathIsReportedUnsupportedAndOtherRepairsContinue() throws Exception {
		ClientStorage storage = storage();
		byte[] editableDefault = "server-config".getBytes(StandardCharsets.UTF_8);
		String editableHash = HashUtils.sha1(editableDefault);
		byte[] mod = "pack-mod".getBytes(StandardCharsets.UTF_8);
		String modHash = HashUtils.sha1(mod);
		SelectedModpackTarget target = install(
				storage, new FileSpec("config/settings.json", true, editableHash, editableDefault.length),
				new FileSpec("mods/a.jar", false, modHash, mod.length));
		write(storage.objectFile(editableHash), editableDefault);
		write(storage.objectFile(modHash), mod);
		write(storage.activePath("config/settings.json"), editableDefault);
		write(storage.activePath("mods/a.jar"), "damaged".getBytes(StandardCharsets.UTF_8));
		Path editableLive = storage.gamePath("config/settings.json");
		Files.createDirectories(editableLive.getParent());
		Path playerFile = write(
				temporaryDirectory.resolve("player-settings.json"), "player-owned".getBytes(StandardCharsets.UTF_8));
		try {
			Files.createSymbolicLink(editableLive, playerFile);
		} catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
			assumeTrue(false, "symbolic links are unavailable here: " + unavailable.getMessage());
		}
		OfflineRepair repair = new OfflineRepair(storage);

		OfflineRepair.Prepared before = repair.inspect(new OfflineRepair.Request(target, Set.of(), null, Set.of()));
		assertUnsupportedEditableFinding(before, editableHash);
		OfflineRepair.Receipt receipt = repair.apply(before);

		assertEquals(1, receipt.repairedMaterializedFiles());
		assertTrue(FileIntegrity.matches(storage.activePath("mods/a.jar"), mod.length, modHash));
		assertTrue(Files.isSymbolicLink(editableLive), "the symlink stays untouched");
		assertEquals("player-owned", Files.readString(playerFile, StandardCharsets.UTF_8));
		assertTrue(
				receipt.after()
						.findings()
						.stream()
						.allMatch(finding -> finding.condition() == OfflineRepair.Condition.UNSUPPORTED_PATH));
	}

	private static void assertUnsupportedEditableFinding(OfflineRepair.Prepared prepared, String expectedHash) {
		assertTrue(
				prepared.findings()
						.stream()
						.anyMatch(
								finding -> finding.place() == OfflineRepair.Place.LIVE
										&& finding.logicalPath().equals("config/settings.json")
										&& finding.condition() == OfflineRepair.Condition.UNSUPPORTED_PATH
										&& !finding.locallyRepairable() && finding.expectedHash().equals(expectedHash)),
				() -> "expected an unsupported editable finding: " + prepared.findings());
		assertTrue(
				prepared.editableResetCandidates().isEmpty(),
				"an unsupported path cannot be offered as an editable reset candidate");
	}

	private void link(Path existing, Path linkPath) throws Exception {
		Files.createDirectories(linkPath.getParent());
		Files.createLink(linkPath, existing);
	}

	private void corruptInPlace(Path path, byte[] payload) throws Exception {
		PosixFileAttributeView posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
		DosFileAttributeView dos = Files.getFileAttributeView(path, DosFileAttributeView.class);
		Set<PosixFilePermission> original = posix == null ? null : posix.readAttributes().permissions();
		boolean readOnly = dos != null && dos.readAttributes().isReadOnly();
		if (posix != null) {
			Set<PosixFilePermission> writable = EnumSet.copyOf(original);
			writable.add(PosixFilePermission.OWNER_WRITE);
			posix.setPermissions(writable);
		} else if (readOnly) {
			dos.setReadOnly(false);
		}
		try {
			Files.write(path, payload);
		} finally {
			if (posix != null) {
				posix.setPermissions(original);
			} else if (readOnly) {
				dos.setReadOnly(true);
			}
		}
	}

	private ClientStorage storage() throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static long regularFileCount(Path root) throws Exception {
		try (var paths = Files.walk(root)) {
			return paths.filter(Files::isRegularFile).count();
		}
	}

	private static GroupManifest manifest(Map<String, byte[]> contents) {
		List<FileSpec> specs = new ArrayList<>();
		contents.forEach((path, bytes) -> specs.add(new FileSpec(path, false, HashUtils.sha1(bytes), bytes.length)));
		return manifest(specs.toArray(FileSpec[]::new));
	}

	private static GroupManifest manifest(FileSpec... specs) {
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		fields.modpackName = "Test";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		for (FileSpec spec : specs) {
			files.put(
					spec.path(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(spec.size()), spec.editable(), spec.hash(), "0"));
		}
		group.files = files;
		fields.groups = Map.of("main", group);
		return GroupManifestValidator.validate(fields);
	}

	private static SelectedModpackTarget install(ClientStorage storage, FileSpec... specs) throws Exception {
		return installDocument(storage, TestPacks.document(manifest(specs)));
	}

	private static SelectedModpackTarget installDocument(ClientStorage storage, PackDocument document)
			throws Exception {
		TestPacks.stageGeneration(storage, document);
		SelectedModpackTarget target = SelectedModpackTarget
				.prepare(document, null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		storage.selections().put(document.manifest().modpackId(), target.selection().intent());
		storage.writeActiveState(new ActivePointer(document, null));
		return target;
	}

	private static Path write(Path path, byte[] bytes) throws Exception {
		Files.createDirectories(path.getParent());
		if (Files.exists(path) && ImmutableFiles.isProtected(path)) Files.delete(path);
		return Files.write(path, bytes);
	}

	private record FileSpec(String path, boolean editable, String hash, long size) {}
}
