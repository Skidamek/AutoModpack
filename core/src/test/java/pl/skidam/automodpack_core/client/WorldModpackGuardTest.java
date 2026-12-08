package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

class WorldModpackGuardTest {
	private static final String PACK_A = "aaa1111";
	private static final String PACK_B = "bbb2222";
	private static final String STAMP = WorldModpackGuard.STAMP_FILE_NAME;

	@TempDir
	Path temporaryDirectory;

	@Test
	void unstampedWorldIsAllowed() throws Exception {
		ClientStorage storage = storage();
		Path world = world("fresh");
		assertFalse(Files.exists(world.resolve(STAMP)));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);

		assertFalse(decision.warn());
		assertNull(decision.mismatch());
	}

	@Test
	void recordsAndRoundTripsAnAttachedWorldStamp() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("main-content"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));

		Path world = world("attached");
		WorldModpackGuard.recordWorldOpened(world, storage);

		WorldModpackGuard.WorldStamp stamp = WorldModpackGuard.readStamp(world).orElseThrow();
		assertEquals(PACK_A, stamp.modpackId());
		assertEquals("Alpha", stamp.modpackName());
		assertEquals(document.contentToken(), stamp.contentToken());
		assertEquals(1, stamp.packSeq());
		assertEquals(List.of("main"), stamp.enabledGroups());
		assertFalse(stamp.updatedAt().isBlank());
		assertFalse(WorldModpackGuard.evaluate(world, storage).warn());
	}

	@Test
	void recordsAndRoundTripsADetachedWorldStamp() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("main-content"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));
		storage.setDetached(PACK_A, true);

		Path world = world("detached");
		WorldModpackGuard.recordWorldOpened(world, storage);

		assertTrue(storage.isDetached(PACK_A));
		WorldModpackGuard.WorldStamp stamp = WorldModpackGuard.readStamp(world).orElseThrow();
		assertEquals(document.contentToken(), stamp.contentToken());
		assertFalse(WorldModpackGuard.evaluate(world, storage).warn());
	}

	@Test
	void samePackAndSameContentTokenAreAllowed() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("main-content"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));

		Path world = world("same");
		WorldModpackGuard.recordWorldOpened(world, storage);

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertFalse(decision.warn());
	}

	@Test
	void samePackForwardUpdateIsAllowed() throws Exception {
		ClientStorage storage = storage();
		PackDocument first = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("one"), null);
		PackDocument second = pack(storage, PACK_A, "Alpha", TestPacks.CREATED.plusSeconds(1), mainGroup("two"), first);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(first, selection));

		Path world = world("forward");
		WorldModpackGuard.recordWorldOpened(world, storage);
		assertEquals(1, WorldModpackGuard.readStamp(world).orElseThrow().packSeq());

		storage.writeActiveState(new ActivePointer(second, selection));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertFalse(decision.warn());
	}

	@Test
	void samePackDowngradeWarnsAboutTheOlderGeneration() throws Exception {
		ClientStorage storage = storage();
		PackDocument first = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("one"), null);
		PackDocument second = pack(storage, PACK_A, "Alpha", TestPacks.CREATED.plusSeconds(1), mainGroup("two"), first);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(second, selection));

		Path world = world("downgrade");
		WorldModpackGuard.recordWorldOpened(world, storage);
		assertEquals(2, WorldModpackGuard.readStamp(world).orElseThrow().packSeq());

		storage.writeActiveState(new ActivePointer(first, selection));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertTrue(decision.warn());
		assertEquals(WorldModpackGuard.MismatchKind.OLDER_GENERATION, decision.mismatch().kind());
		assertEquals(second.contentToken(), decision.mismatch().world().contentToken());
		WorldModpackGuard.SwitchTarget target = decision.mismatch().switchTarget();
		assertNotNull(target);
		assertEquals(second.contentToken(), target.document().contentToken());
	}

	@Test
	void differentPackWarnsAndOffersTheStampedPack() throws Exception {
		ClientStorage storage = storage();
		PackDocument packA = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("alpha"), null);
		PackDocument packB = pack(storage, PACK_B, "Beta", TestPacks.CREATED, mainGroup("beta"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(packA, selection));

		Path world = world("different");
		WorldModpackGuard.recordWorldOpened(world, storage);
		storage.writeActiveState(new ActivePointer(packB, selection));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertTrue(decision.warn());
		assertEquals(WorldModpackGuard.MismatchKind.DIFFERENT_MODPACK, decision.mismatch().kind());
		assertEquals(PACK_B, decision.mismatch().currentModpackId());
		WorldModpackGuard.SwitchTarget target = decision.mismatch().switchTarget();
		assertNotNull(target);
		assertEquals(PACK_A, target.modpackId());
		assertEquals(packA.contentToken(), target.document().contentToken());
	}

	@Test
	void moddedWorldOpenedInVanillaWarnsAboutTheMissingPack() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("alpha"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));

		Path world = world("vanilla");
		WorldModpackGuard.recordWorldOpened(world, storage);
		storage.clearActiveState();

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertTrue(decision.warn());
		assertEquals(WorldModpackGuard.MismatchKind.NO_ACTIVE_MODPACK, decision.mismatch().kind());
		assertEquals("", decision.mismatch().currentModpackId());
		WorldModpackGuard.SwitchTarget target = decision.mismatch().switchTarget();
		assertNotNull(target);
		assertEquals(document.contentToken(), target.document().contentToken());
	}

	@Test
	void continuingIntoVanillaDeletesTheWorldStamp() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("alpha"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, selection));

		Path world = world("vanilla-continue");
		WorldModpackGuard.recordWorldOpened(world, storage);
		Path stamp = world.resolve(STAMP);
		assertTrue(Files.exists(stamp));

		storage.clearActiveState();
		WorldModpackGuard.recordWorldOpened(world, storage);

		assertFalse(Files.exists(stamp));
		assertTrue(WorldModpackGuard.readStamp(world).isEmpty());
	}

	@Test
	void disabledOptionalGroupWarnsAndTheSwitchReenablesIt() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainAndOptionalGroup(), null);
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(document, applied));

		Path world = world("optional-disabled");
		writeStamp(world, PACK_A, "Alpha", document.contentToken(), 1, List.of("main", "extra"));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertTrue(decision.warn());
		assertEquals(WorldModpackGuard.MismatchKind.MISSING_OPTIONAL_GROUPS, decision.mismatch().kind());
		assertEquals(List.of("extra"), decision.mismatch().missingGroups());
		WorldModpackGuard.SwitchTarget target = decision.mismatch().switchTarget();
		assertNotNull(target);
		assertEquals(document.contentToken(), target.document().contentToken());
		assertTrue(target.selection().enabled().containsAll(Set.of("main", "extra")));
	}

	@Test
	void disabledRecommendedDefaultGroupWarnsAndSwitchReenablesIt() throws Exception {
		ClientStorage storage = storage();
		Map<String, GroupFixture> groups = Map.of(
				"main", new GroupFixture(GroupSelectionMode.REQUIRED, Map.of("mods/main.jar", "main-content")), "rec",
				new GroupFixture(GroupSelectionMode.RECOMMENDED, Map.of("mods/rec.jar", "rec-content")));
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, groups, null);
		storage.writeActiveState(new ActivePointer(document, SelectionIntent.DEFAULTS));

		Path world = world("recommended-disabled");
		WorldModpackGuard.recordWorldOpened(world, storage);
		assertEquals(List.of("main", "rec"), WorldModpackGuard.readStamp(world).orElseThrow().enabledGroups());

		SelectionIntent disabledRec = new SelectionIntent(Set.of(), Set.of("rec"));
		storage.writeActiveState(new ActivePointer(document, disabledRec));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertTrue(decision.warn());
		assertEquals(WorldModpackGuard.MismatchKind.MISSING_OPTIONAL_GROUPS, decision.mismatch().kind());
		assertEquals(List.of("rec"), decision.mismatch().missingGroups());
		WorldModpackGuard.SwitchTarget target = decision.mismatch().switchTarget();
		assertNotNull(target);
		assertFalse(target.selection().disabled().contains("rec"));
	}

	@Test
	void newlyAddedOptionalGroupIsAllowed() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainAndOptionalGroup(), null);
		SelectionIntent applied = SelectionIntent.ofEnabled(Set.of("main", "extra"));
		storage.writeActiveState(new ActivePointer(document, applied));

		Path world = world("optional-added");
		writeStamp(world, PACK_A, "Alpha", document.contentToken(), 1, List.of("main"));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertFalse(decision.warn());
	}

	@Test
	void corruptStampIsIgnoredAndTheWorldIsAllowed() throws Exception {
		ClientStorage storage = storage();
		Path world = world("corrupt");
		Files.writeString(world.resolve(STAMP), "{not-json", StandardCharsets.UTF_8);

		assertTrue(WorldModpackGuard.readStamp(world).isEmpty());
		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertFalse(decision.warn());
	}

	@Test
	void invalidModpackIdInStampIsIgnoredAndTheWorldIsAllowed() throws Exception {
		ClientStorage storage = storage();
		Path world = world("invalid-id");
		writeStamp(world, "not-a-valid-id", "Broken", "0".repeat(40), 1, List.of());

		assertTrue(WorldModpackGuard.readStamp(world).isEmpty());
		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertFalse(decision.warn());
	}

	@Test
	void switchTargetPrefersTheLatestLocallyCachedGenerationAtOrAheadOfTheWorld() throws Exception {
		ClientStorage storage = storage();
		PackDocument first = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("one"), null);
		PackDocument second = pack(storage, PACK_A, "Alpha", TestPacks.CREATED.plusSeconds(1), mainGroup("two"), first);
		PackDocument packB = pack(storage, PACK_B, "Beta", TestPacks.CREATED, mainGroup("beta"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(packB, selection));

		Path world = world("prefer-latest");
		writeStamp(world, PACK_A, "Alpha", first.contentToken(), 1, List.of("main"));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertEquals(WorldModpackGuard.MismatchKind.DIFFERENT_MODPACK, decision.mismatch().kind());
		assertNotNull(decision.mismatch().switchTarget());
		assertEquals(second.contentToken(), decision.mismatch().switchTarget().document().contentToken());
	}

	@Test
	void switchTargetFallsBackToTheExactWorldGenerationWhenNoNewerOneQualifies() throws Exception {
		ClientStorage storage = storage();
		PackDocument first = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("one"), null);
		pack(storage, PACK_A, "Alpha", TestPacks.CREATED.plusSeconds(1), mainGroup("two"), first);
		PackDocument packB = pack(storage, PACK_B, "Beta", TestPacks.CREATED, mainGroup("beta"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(packB, selection));

		Path world = world("fallback");
		writeStamp(world, PACK_A, "Alpha", first.contentToken(), 5, List.of("main"));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertEquals(WorldModpackGuard.MismatchKind.DIFFERENT_MODPACK, decision.mismatch().kind());
		assertNotNull(decision.mismatch().switchTarget());
		assertEquals(first.contentToken(), decision.mismatch().switchTarget().document().contentToken());
	}

	@Test
	void switchTargetIsNullWhenTheLocalCasIsMissingContent() throws Exception {
		ClientStorage storage = storage();
		PackDocument document = pack(storage, PACK_A, "Alpha", TestPacks.CREATED, mainGroup("alpha"), null);
		PackDocument packB = pack(storage, PACK_B, "Beta", TestPacks.CREATED, mainGroup("beta"), null);
		SelectionIntent selection = SelectionIntent.ofEnabled(Set.of("main"));
		storage.writeActiveState(new ActivePointer(packB, selection));

		Path world = world("missing-cas");
		writeStamp(world, PACK_A, "Alpha", document.contentToken(), 1, List.of("main"));

		String contentHash = HashUtils.sha1("alpha".getBytes(StandardCharsets.UTF_8));
		assertTrue(ImmutableFiles.deleteIfExists(storage.objectFile(contentHash)));

		WorldModpackGuard.Decision decision = WorldModpackGuard.evaluate(world, storage);
		assertEquals(WorldModpackGuard.MismatchKind.DIFFERENT_MODPACK, decision.mismatch().kind());
		assertNull(decision.mismatch().switchTarget());
	}

	private ClientStorage storage() throws Exception {
		return TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
	}

	private Path world(String name) throws IOException {
		return Files.createDirectories(temporaryDirectory.resolve("worlds").resolve(name));
	}

	private static Map<String, GroupFixture> mainGroup(String content) {
		return Map.of("main", new GroupFixture(GroupSelectionMode.REQUIRED, Map.of("mods/main.jar", content)));
	}

	private static Map<String, GroupFixture> mainAndOptionalGroup() {
		return Map.of(
				"main", new GroupFixture(GroupSelectionMode.REQUIRED, Map.of("mods/main.jar", "main-content")), "extra",
				new GroupFixture(GroupSelectionMode.OPTIONAL, Map.of("mods/extra.jar", "extra-content")));
	}

	private static PackDocument pack(
			ClientStorage storage,
			String modpackId,
			String modpackName,
			Instant createdAt,
			Map<String, GroupFixture> groups,
			PackDocument parent) throws IOException {
		TreeMap<String, GroupManifest.Group> built = new TreeMap<>();
		for (var entry : groups.entrySet()) {
			TreeMap<String, GroupManifest.GroupFile> files = new TreeMap<>();
			for (var file : entry.getValue().files().entrySet()) {
				byte[] bytes = file.getValue().getBytes(StandardCharsets.UTF_8);
				ClientObjectStore.storeObject(storage, HashUtils.sha1(bytes), bytes);
				files.put(file.getKey(), new GroupManifest.GroupFile(bytes.length, false, HashUtils.sha1(bytes), null));
			}
			built.put(
					entry.getKey(), new GroupManifest.Group(
							entry.getKey(), "", "", entry.getValue().mode(), new TreeSet<>(), Set.of(), files));
		}
		GroupManifest manifest = new GroupManifest(modpackId, modpackName, "", "", "", "", Map.of(), built);
		PackDocument document = PackDocument.create(
				manifest, TestPacks.policySha1(manifest), createdAt, parent == null ? null : parent.ownershipLedger());
		TestPacks.stageGeneration(storage, document);
		return document;
	}

	private static void writeStamp(
			Path world,
			String modpackId,
			String modpackName,
			String contentToken,
			long packSeq,
			List<String> enabledGroups) throws IOException {
		WorldModpackGuard.WorldStampFields fields = new WorldModpackGuard.WorldStampFields();
		fields.schemaVersion = 1;
		fields.modpackId = modpackId;
		fields.modpackName = modpackName;
		fields.contentToken = contentToken;
		fields.packSeq = packSeq;
		fields.enabledGroups = new ArrayList<>(enabledGroups);
		fields.updatedAt = Instant.now().toString();
		DurableFiles
				.writeAtomic(world.resolve(STAMP), ConfigTools.GSON.toJson(fields).getBytes(StandardCharsets.UTF_8));
	}

	private record GroupFixture(GroupSelectionMode mode, Map<String, String> files) {}
}
