package pl.skidam.automodpack_core.modpack.generation;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.Sha1CollisionFixture;
import pl.skidam.automodpack_core.identity.Identity;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.GroupFileFields;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.ModpackGroupFields;
import pl.skidam.automodpack_core.modpack.candidate.CandidateBuildException;
import pl.skidam.automodpack_core.modpack.candidate.CandidateSource;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ServerObjectStore;
import pl.skidam.automodpack_core.modpack.candidate.StableSourceSnapshotter;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.RelayHosting;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

class HeadSha512Test {

	@TempDir
	Path tempDir;

	@Test
	void validatesMapAndRefusesPartialOrMalformedEntries() throws Exception {
		GroupManifest manifest = TestPacks.manifest("sha512 map", "config/example.txt", "hello");
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		String fileSha1 = manifest.groups().values().iterator().next().files().get("config/example.txt").sha1();
		String fileSha512 = HashUtils.sha512("hello".getBytes(StandardCharsets.UTF_8));

		assertNull(HeadSha512.validateMap(head), "an absent map represents an rc.12 or older server");

		head.sha512 = Map.of(fileSha1, fileSha512);
		assertEquals(Map.of(fileSha1, fileSha512), HeadSha512.validateMap(head));

		head.sha512 = Map.of();
		assertThrows(IOException.class, () -> HeadSha512.validateMap(head), "empty map is partial");

		head.waitingMusicSha1 = Sha1CollisionFixture.SHA1;
		head.sha512 = Map.of(fileSha1, fileSha512);
		assertThrows(IOException.class, () -> HeadSha512.validateMap(head), "waiting track must be covered");

		head.sha512 = Map.of(fileSha1, "not-a-sha512", Sha1CollisionFixture.SHA1, Sha1CollisionFixture.SHA512_A);
		assertThrows(IOException.class, () -> HeadSha512.validateMap(head), "malformed sha512 value");

		Map<String, String> badKey = new LinkedHashMap<>();
		badKey.put(fileSha1, fileSha512);
		badKey.put("bad-sha1", Sha1CollisionFixture.SHA512_A);
		head.sha512 = badKey;
		assertThrows(IOException.class, () -> HeadSha512.validateMap(head), "malformed sha1 key");
	}

	@Test
	void serverUpgradesLegacyProjectionInPlaceWithoutAdvancingSequence() throws Exception {
		Path serverRoot = tempDir.resolve("server");
		Path dataRoot = tempDir.resolve("data");
		Path objects = dataRoot.resolve("objects");
		DataRootResolver.Location location = new DataRootResolver.Location(
				dataRoot, HashUtils.sha1("server-test"), dataRoot);
		GenerationStore store = new GenerationStore(serverRoot, objects, location, null);

		byte[] alpha = "alpha".getBytes(StandardCharsets.UTF_8);
		String fileSha1 = HashUtils.sha1(alpha);
		String expectedSha512 = HashUtils.sha512(alpha);
		Path staging = Files.createDirectories(serverRoot.resolve("staging"));
		Path staged = staging.resolve("alpha.staged");
		Files.write(staged, alpha);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = ModpackId.generate();
		fields.modpackName = "Upgraded Pack";
		ModpackGroupFields group = new ModpackGroupFields();
		group.selection = GroupSelectionMode.REQUIRED;
		group.files = Map.of("config/a.txt", new GroupFileFields(String.valueOf(alpha.length), false, fileSha1, null));
		fields.groups = Map.of("main", group);
		ModpackCandidate candidate = new ModpackCandidate(
				GroupManifestValidator.validate(fields),
				new TreeMap<>(Map.of(fileSha1, new StagedObject(fileSha1, alpha.length, staged, expectedSha512))),
				List.of());

		GenerationStore.Publication published = store.publish(candidate, "initial", Identity.of(dataRoot).files);
		assertEquals(1L, published.entry().seq());

		Path projection = serverRoot.resolve(StoragePaths.SERVER_PROJECTION_FILE.getFileName());
		GenerationJsons.HeadDocumentFields written = ConfigTools
				.read(projection, GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertTrue(HeadSha512.hasCompleteMap(written));
		assertEquals(expectedSha512, written.sha512.get(fileSha1));
		assertNull(written.requires, "requires is omitted when empty");

		// Simulate an rc.12 projection without sha512; policySha1 remains valid across both shapes.
		String policySha1 = written.policySha1;
		written.sha512 = null;
		Files.writeString(projection, ConfigTools.COMPACT.toJson(written), StandardCharsets.UTF_8);

		GenerationStore reopened = new GenerationStore(serverRoot, objects, location, null);
		GenerationStore.Current loaded = reopened.loadPinned().orElseThrow();
		assertEquals(1L, loaded.seq(), "upgrade must keep the same sequence number");
		assertEquals(policySha1, loaded.policySha1(), "policy hash must stay untouched");
		assertEquals(1, reopened.history(10).size(), "no new journal entry may be appended");

		GenerationJsons.HeadDocumentFields upgraded = ConfigTools
				.read(projection, GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals(1L, upgraded.journalHead);
		assertEquals(expectedSha512, upgraded.sha512.get(fileSha1));
		assertEquals(
				policySha1, HashUtils.sha1(ConfigTools.GSON.toJson(upgraded.policy).getBytes(StandardCharsets.UTF_8)),
				"rc.12 policySha1 check still passes when sha512 is outside policy");
	}

	@Test
	void serverObjectStoreAndSnapshotterRefuseSha1Twin() throws Exception {
		Path dataRoot = tempDir.resolve("collision-data");
		Path objects = dataRoot.resolve("objects");
		Path staging = tempDir.resolve("collision-staging");
		Files.createDirectories(staging);
		Identity identity = Identity.of(dataRoot);
		ServerObjectStore store = new ServerObjectStore(objects, staging, () -> identity.sha512);

		Path stagedA = staging.resolve("a.bin");
		Files.write(stagedA, Sha1CollisionFixture.A);
		NavigableMap<String, StagedObject> first = new TreeMap<>();
		first.put(
				Sha1CollisionFixture.SHA1,
				new StagedObject(
						Sha1CollisionFixture.SHA1, Sha1CollisionFixture.A.length, stagedA,
						Sha1CollisionFixture.SHA512_A));
		store.promoteAll(first, identity.files);

		Path stagedB = staging.resolve("b.bin");
		Files.write(stagedB, Sha1CollisionFixture.B);
		NavigableMap<String, StagedObject> second = new TreeMap<>();
		second.put(
				Sha1CollisionFixture.SHA1,
				new StagedObject(
						Sha1CollisionFixture.SHA1, Sha1CollisionFixture.B.length, stagedB,
						Sha1CollisionFixture.SHA512_B));
		assertThrows(Sha1CollisionException.class, () -> store.promoteAll(second, identity.files));
		assertArrayEquals(
				Sha1CollisionFixture.A,
				Files.readAllBytes(DataRootResolver.objectFile(objects, Sha1CollisionFixture.SHA1)));

		// Snapshotter must also refuse to pair the existing object A with a new source file B of the same SHA-1.
		Path sourceB = tempDir.resolve("mods/twin.jar");
		Files.createDirectories(sourceB.getParent());
		Files.write(sourceB, Sha1CollisionFixture.B);
		StableSourceSnapshotter snapshotter = new StableSourceSnapshotter();
		CandidateSource source = new CandidateSource(
				"main", "mods/twin.jar", CandidateSource.SourceKind.GROUP_DIRECTORY, sourceB, null);
		CandidateBuildException thrown = assertThrows(
				CandidateBuildException.class,
				() -> snapshotter.snapshot(source, false, staging, identity.files, null, objects, true));
		assertInstanceOf(Sha1CollisionException.class, thrown.getCause());
		assertTrue(thrown.getCause().getMessage().contains("mods/twin.jar"));
	}

	@Test
	void relayTrimmedKeepsSha512ForServedObjectsAndRequires() throws Exception {
		ClientStorage storage = ClientStorage.open(tempDir.resolve("client"));
		byte[] keepBytes = "keep".getBytes(StandardCharsets.UTF_8);
		byte[] dropBytes = "drop".getBytes(StandardCharsets.UTF_8);
		String keepSha1 = HashUtils.sha1(keepBytes);
		String keepSha512 = HashUtils.sha512(keepBytes);
		String dropSha1 = HashUtils.sha1(dropBytes);
		String dropSha512 = HashUtils.sha512(dropBytes);

		ModpackJsons.CompleteModpackContentFields policyFields = new ModpackJsons.CompleteModpackContentFields();
		policyFields.modpackId = ModpackId.generate();
		policyFields.modpackName = "Relay Pack";
		ModpackGroupFields keepGroup = new ModpackGroupFields();
		keepGroup.selection = GroupSelectionMode.REQUIRED;
		keepGroup.files = Map
				.of("mods/keep.jar", new GroupFileFields(String.valueOf(keepBytes.length), false, keepSha1, null));
		ModpackGroupFields dropGroup = new ModpackGroupFields();
		dropGroup.selection = GroupSelectionMode.OPTIONAL;
		dropGroup.files = Map
				.of("mods/drop.jar", new GroupFileFields(String.valueOf(dropBytes.length), false, dropSha1, null));
		policyFields.groups = new LinkedHashMap<>(Map.of("keep", keepGroup, "drop", dropGroup));
		GroupManifest manifest = GroupManifestValidator.validate(policyFields);
		GenerationJsons.HeadDocumentFields head = TestPacks.head(manifest);
		head.sha512 = new TreeMap<>(Map.of(keepSha1, keepSha512, dropSha1, dropSha512));
		head.requires = List.of("future-feature");

		byte[] policyBytes = ConfigTools.GSON.toJson(head.policy).getBytes(StandardCharsets.UTF_8);
		Files.createDirectories(storage.objectFile(head.policySha1).getParent());
		Files.write(storage.objectFile(head.policySha1), policyBytes);
		Files.createDirectories(storage.objectFile(keepSha1).getParent());
		Files.write(storage.objectFile(keepSha1), keepBytes);

		Path headFile = tempDir.resolve("head.json");
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		new PackMirror(storage).replaceHeadFrom(headFile);
		Path journalFile = tempDir.resolve("journal.jsonl");
		Journal journal = Journal.open(journalFile);
		journal.append(
				new JournalEntry(
						1, head.contentToken, head.policySha1, TestPacks.CREATED, "", JournalEntry.NO_RESTORE,
						List.of()));
		new PackMirror(storage).replaceJournalFrom(manifest.modpackId(), journalFile);
		storage.writeActiveState(new ActivePointer(PackDocument.fromFields(head), null));

		RelayHosting.Relayed relayed = RelayHosting.of(storage, manifest.modpackId());
		assertNotNull(relayed.trimmed(), "group missing its object must be trimmed");
		GenerationJsons.HeadDocumentFields trimmed = ConfigTools.read(
				relayed.hosting().get(GenerationHosting.HEAD_DOCUMENT_KEY), GenerationJsons.HeadDocumentFields.class)
				.orElseThrow();
		assertEquals(Map.of(keepSha1, keepSha512), trimmed.sha512);
		assertEquals(List.of("future-feature"), trimmed.requires);
	}
}
