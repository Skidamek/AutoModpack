package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.Journal;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.update.ActivePointer;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageJsons;
import pl.skidam.automodpack_core.update.GenerationHistory;
import pl.skidam.automodpack_core.update.MissingGenerationContentException;
import pl.skidam.automodpack_core.update.PackLifecycle;
import pl.skidam.automodpack_core.update.PackMirror;
import pl.skidam.automodpack_core.update.StateHistory;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Pack history offers a restore exactly when the rollback plan would accept it. Restoring a pack version applies that
 * version under the player's kept selection, so groups the player never picked are not needed on this computer.
 */
class PackHistoryRestoreTest {
	private static final String PACK = "skyward";

	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	private record Group(GroupSelectionMode mode, String path, String content) {}

	private static Map<String, Group> atlasV1() {
		Map<String, Group> groups = new LinkedHashMap<>();
		groups.put("main", new Group(GroupSelectionMode.REQUIRED, "config/main.txt", "main-content\n"));
		groups.put(
				"complementary",
				new Group(GroupSelectionMode.RECOMMENDED, "config/complementary.txt", "complementary-content\n"));
		groups.put("bsl", new Group(GroupSelectionMode.OPTIONAL, "config/bsl.txt", "bsl-content\n"));
		groups.put("minimap", new Group(GroupSelectionMode.RECOMMENDED, "config/minimap.txt", "minimap-content\n"));
		groups.put("zoom", new Group(GroupSelectionMode.RECOMMENDED, "config/zoom.txt", "zoom-content\n"));
		groups.put("audio", new Group(GroupSelectionMode.OPTIONAL, "config/audio.txt", "audio-content\n"));
		return groups;
	}

	/** The atlas-manage repro: install, then v2 changes one config file and adds one OPTIONAL group. */
	@Test
	void anUpdateThatAddsAnOptionalGroupKeepsTheInstalledVersionRestorableFromPackHistory() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		Map<String, Group> v1Groups = atlasV1();
		SelectedModpackTarget v1 = client.apply(generation(client.storage, null, 0, v1Groups));
		Map<String, Group> v2Groups = new LinkedHashMap<>(v1Groups);
		v2Groups.put("main", new Group(GroupSelectionMode.REQUIRED, "config/main.txt", "main-content-v2\n"));
		v2Groups.put("sky", new Group(GroupSelectionMode.OPTIONAL, "config/sky.txt", "sky-content\n"));
		client.apply(generation(client.storage, v1, 1, v2Groups));
		StateHistory.autoPrune(client.storage);

		StateHistory.SnapshotView installed = StateHistory.views(client.storage)
				.stream()
				.filter(view -> view.snapshot().kind() == ClientStateJournal.Kind.INSTALL)
				.findFirst()
				.orElseThrow();
		assertEquals(StateHistory.Restorability.READY, installed.restorability(), "the instance timeline keeps v1");
		assertEquals(64, installed.treeBytes(), "the four selected v1 files, as the timeline reports them");

		JournalEntry v1Entry = journal(client.storage).get(0);
		PackWorkspace.HistoryView history = workspace(client.storage).history(PACK);
		assertTrue(
				history.restorableSeqs().contains(v1Entry.seq()),
				"pack history must offer v1: every file its selected groups need is kept");
		assertTrue(planRollback(client, v1Entry).isPresent(), "the offered restore must plan");
		assertEquals("main-content-v2\n", client.read("config/main.txt"), "planning must not touch the game");
	}

	/**
	 * Property: for random group layouts, selections, updates, and lost objects, pack history marks an older
	 * generation restorable exactly when {@code planRollback} accepts it.
	 */
	@Test
	void generationHistoryViewMatchesPerEntryRollbackKeptAcrossWitnessHolesAndLiveCopies() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("history-holes"));
		SelectedModpackTarget previous = client.apply(stableGeneration(client.storage, null, 0));
		for (int version = 1; version <= 3; version++) {
			previous = client.apply(stableGeneration(client.storage, previous, version));
		}
		List<JournalEntry> entries = new PackMirror(client.storage).journalEntries(PACK);
		assertEquals(4, entries.size());
		// A missing middle policy is skipped without tombstoning the ledger for later generations.
		assertTrue(ImmutableFiles.deleteIfExists(client.storage.objectFile(entries.get(1).policySha1())));
		assertHistoryViewMatchesPerEntry(client.storage);

		ClientScenario corrupt = ClientScenario.open(temporaryDirectory.resolve("history-corrupt-cas"));
		SelectedModpackTarget corruptPrevious = corrupt.apply(stableGeneration(corrupt.storage, null, 0));
		for (int version = 1; version <= 2; version++) {
			corruptPrevious = corrupt.apply(stableGeneration(corrupt.storage, corruptPrevious, version));
		}
		String stableHash = HashUtils.sha1("stable\n".getBytes(StandardCharsets.UTF_8));
		Path stableObject = corrupt.storage.objectFile(stableHash);
		ImmutableFiles.unprotect(stableObject);
		Files.writeString(stableObject, "broken", StandardCharsets.UTF_8);
		PackWorkspace.HistoryView corrupted = workspace(corrupt.storage).history(PACK);
		assertTrue(corrupted.restorableSeqs().contains(1L), "a valid live copy keeps the older generation restorable");
		assertHistoryViewMatchesPerEntry(corrupt.storage);
	}

	@Test
	void generationHistorySkipsDuplicateActiveTokens() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("history-duplicates"));
		SelectedModpackTarget first = client.apply(stableGeneration(client.storage, null, 0));
		GroupManifest changed = sameContentDifferentPolicy(first.manifest());
		PackDocument duplicate = TestPacks
				.document(changed, first.document().ownershipLedger(), first.document().createdAt().plusSeconds(1));
		ClientObjectStore.storeObject(
				client.storage, duplicate.policySha1(),
				ConfigTools.GSON.toJson(changed.toFields()).getBytes(StandardCharsets.UTF_8));
		Journal journal = Journal.open(client.storage.historyJournalFile(PACK));
		journal.append(
				new JournalEntry(
						journal.head().seq() + 1, duplicate.contentToken(), duplicate.policySha1(),
						duplicate.createdAt(), "", JournalEntry.NO_RESTORE, List.of()));
		client.storage.writeActiveState(new ActivePointer(duplicate, first.selection().intent()));
		List<JournalEntry> entries = new PackMirror(client.storage).journalEntries(PACK);
		assertEquals(2, entries.size());
		assertEquals(entries.get(0).contentToken(), entries.get(1).contentToken());
		GenerationHistory.HistoryView duplicateView = GenerationHistory.load(client.storage, PACK)
				.view(PACK, duplicate.contentToken(), 0);
		assertEquals(entries.get(1).seq(), duplicateView.currentSeq());
		assertTrue(duplicateView.restorableSeqs().isEmpty());

		ClientScenario counted = ClientScenario.open(temporaryDirectory.resolve("history-counted"));
		SelectedModpackTarget countedPrevious = counted.apply(stableGeneration(counted.storage, null, 0));
		for (int version = 1; version <= 4; version++) {
			countedPrevious = counted.apply(stableGeneration(counted.storage, countedPrevious, version));
		}
		List<JournalEntry> countedEntries = new PackMirror(counted.storage).journalEntries(PACK);
		ClientStorageJsons.ClientGenerationStateFields active = counted.storage.readActiveState();
		GenerationHistory.HistoryView countedView = GenerationHistory.load(counted.storage, PACK)
				.view(active.modpackId, active.contentToken, 0);
		assertEquals(countedEntries.get(countedEntries.size() - 1).seq(), countedView.currentSeq());
		assertEquals(countedEntries.size() - 1, countedView.restorableSeqs().size());
		assertHistoryViewMatchesPerEntry(counted.storage);
	}

	@Test
	void generationHistoryViewWithNoCandidateHasNoRestorableSeqs() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("history-lazy"));
		SelectedModpackTarget target = client.apply(stableGeneration(client.storage, null, 0));
		GenerationHistory.HistoryView view = GenerationHistory.load(client.storage, PACK)
				.view(PACK, target.document().contentToken(), 0);
		assertEquals(1, view.journal().size());
		assertEquals(1, view.currentSeq());
		assertTrue(view.restorableSeqs().isEmpty());

		GenerationHistory.HistoryView inactive = GenerationHistory.load(client.storage, PACK)
				.view("other12", target.document().contentToken(), 0);
		assertFalse(inactive.restorableSeqs().iterator().hasNext());
		assertEquals(-1, inactive.currentSeq());
	}

	@Test
	void generationHistoryDistinguishesMissingTargetPolicyAndPropagatesCorruptOrForeignPolicies() throws Exception {
		ClientScenario rootMissing = ClientScenario.open(temporaryDirectory.resolve("history-root-missing"));
		SelectedModpackTarget rootMissingFirst = rootMissing.apply(stableGeneration(rootMissing.storage, null, 0));
		SelectedModpackTarget rootMissingActive = rootMissing
				.apply(stableGeneration(rootMissing.storage, rootMissingFirst, 1));
		List<JournalEntry> rootEntries = new PackMirror(rootMissing.storage).journalEntries(PACK);
		assertTrue(ImmutableFiles.deleteIfExists(rootMissing.storage.objectFile(rootEntries.get(0).policySha1())));
		MissingGenerationContentException rootFailure = assertThrows(
				MissingGenerationContentException.class,
				() -> GenerationHistory.load(rootMissing.storage, PACK).document(rootEntries.get(0)));
		assertTrue(rootFailure.getMessage().contains("No stored policy document reconstructs generation"));
		assertTrue(rootFailure.getMessage().contains("its 1 journal entries"));
		assertFalse(new ClientGenerationStore(rootMissing.storage).rollbackKept(PACK, rootEntries.get(0)));
		assertEquals(rootMissingActive.document().contentToken(), rootMissing.storage.readActiveState().contentToken);

		ClientScenario missing = ClientScenario.open(temporaryDirectory.resolve("history-missing-target"));
		SelectedModpackTarget missingFirst = missing.apply(stableGeneration(missing.storage, null, 0));
		SelectedModpackTarget missingSecond = missing.apply(stableGeneration(missing.storage, missingFirst, 1));
		SelectedModpackTarget missingThird = missing.apply(stableGeneration(missing.storage, missingSecond, 2));
		List<JournalEntry> missingEntries = new PackMirror(missing.storage).journalEntries(PACK);
		assertTrue(ImmutableFiles.deleteIfExists(missing.storage.objectFile(missingEntries.get(1).policySha1())));
		ClientGenerationStore missingStore = new ClientGenerationStore(missing.storage);
		MissingGenerationContentException laterMissing = assertThrows(
				MissingGenerationContentException.class,
				() -> GenerationHistory.load(missing.storage, PACK).document(missingEntries.get(1)));
		assertTrue(laterMissing.getMessage().contains("Client policy document is missing:"));
		assertFalse(missingStore.rollbackKept(PACK, missingEntries.get(1)));
		assertEquals(missingThird.document().contentToken(), missing.storage.readActiveState().contentToken);

		ClientScenario corrupt = ClientScenario.open(temporaryDirectory.resolve("history-corrupt-policy"));
		SelectedModpackTarget corruptFirst = corrupt.apply(stableGeneration(corrupt.storage, null, 0));
		SelectedModpackTarget corruptSecond = corrupt.apply(stableGeneration(corrupt.storage, corruptFirst, 1));
		corrupt.apply(stableGeneration(corrupt.storage, corruptSecond, 2));
		List<JournalEntry> corruptEntries = new PackMirror(corrupt.storage).journalEntries(PACK);
		Path corruptPolicy = corrupt.storage.objectFile(corruptEntries.get(1).policySha1());
		ImmutableFiles.unprotect(corruptPolicy);
		Files.writeString(corruptPolicy, "{ not json", StandardCharsets.UTF_8);
		ClientStorageJsons.ClientGenerationStateFields corruptActive = corrupt.storage.readActiveState();
		IOException viewFailure = assertThrows(
				IOException.class, () -> GenerationHistory.load(corrupt.storage, PACK)
						.view(corruptActive.modpackId, corruptActive.contentToken, 0));
		IOException entryFailure = assertThrows(
				IOException.class,
				() -> new ClientGenerationStore(corrupt.storage).rollbackKept(PACK, corruptEntries.get(1)));
		assertEquals(entryFailure.getClass(), viewFailure.getClass());
		assertEquals(entryFailure.getMessage(), viewFailure.getMessage());

		ClientScenario foreign = ClientScenario.open(temporaryDirectory.resolve("history-foreign-policy"));
		SelectedModpackTarget foreignFirst = foreign.apply(stableGeneration(foreign.storage, null, 0));
		foreign.apply(stableGeneration(foreign.storage, foreignFirst, 1));
		List<JournalEntry> foreignEntries = new PackMirror(foreign.storage).journalEntries(PACK);
		Path foreignPolicy = foreign.storage.objectFile(foreignEntries.get(0).policySha1());
		ImmutableFiles.unprotect(foreignPolicy);
		ModpackJsons.CompleteModpackContentFields foreignFields = foreignFirst.manifest().toFields();
		foreignFields.modpackId = "other12";
		Files.writeString(foreignPolicy, ConfigTools.GSON.toJson(foreignFields), StandardCharsets.UTF_8);
		IOException foreignFailure = assertThrows(
				IOException.class,
				() -> new ClientGenerationStore(foreign.storage).rollbackKept(PACK, foreignEntries.get(0)));
		assertTrue(foreignFailure.getMessage().contains("belongs to another modpack"));
		ClientStorageJsons.ClientGenerationStateFields foreignActive = foreign.storage.readActiveState();
		IOException foreignViewFailure = assertThrows(
				IOException.class, () -> GenerationHistory.load(foreign.storage, PACK)
						.view(foreignActive.modpackId, foreignActive.contentToken, 0));
		assertEquals(foreignFailure.getMessage(), foreignViewFailure.getMessage());
	}

	private static void assertHistoryViewMatchesPerEntry(ClientStorage storage) throws IOException {
		List<JournalEntry> entries = new PackMirror(storage).journalEntries(PACK);
		ClientStorageJsons.ClientGenerationStateFields active = storage.readActiveState();
		boolean activePack = active != null && PACK.equals(active.modpackId);
		long boundarySeq = activePack
				? new PackLifecycle(storage).compactionReceipt(PACK)
						.map(PackLifecycle.CompactionReceipt::boundarySeq)
						.orElse(0L)
				: 0L;
		GenerationHistory.HistoryView view = GenerationHistory.load(storage, PACK)
				.view(activePack ? active.modpackId : null, activePack ? active.contentToken : null, boundarySeq);
		assertEquals(entries, view.journal());
		long currentSeq = -1;
		Set<Long> expectedRestorable = new TreeSet<>();
		if (activePack) {
			ClientGenerationStore generations = new ClientGenerationStore(storage);
			for (JournalEntry entry : entries) {
				if (entry.contentToken().equals(active.contentToken)) {
					currentSeq = entry.seq();
				} else if (entry.seq() >= boundarySeq && generations.rollbackKept(PACK, entry)) {
					expectedRestorable.add(entry.seq());
				}
			}
		}
		assertEquals(currentSeq, view.currentSeq());
		assertEquals(expectedRestorable, view.restorableSeqs());
	}

	private static SelectedModpackTarget stableGeneration(
			ClientStorage storage,
			SelectedModpackTarget parent,
			int version) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups = new LinkedHashMap<>();
		byte[] main = ("main-" + version + "\n").getBytes(StandardCharsets.UTF_8);
		byte[] stable = "stable\n".getBytes(StandardCharsets.UTF_8);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(main), main);
		ClientObjectStore.storeObject(storage, HashUtils.sha1(stable), stable);
		Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
		files.put(
				"config/main.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(main.length), false, HashUtils.sha1(main), "0"));
		files.put(
				"config/stable.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
						String.valueOf(stable.length), false, HashUtils.sha1(stable), "0"));
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields mainGroup = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		mainGroup.selection = GroupSelectionMode.REQUIRED;
		mainGroup.files = files;
		groups.put("main", mainGroup);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Skyward SMP";
		fields.loader = "";
		fields.loaderVersion = "";
		fields.mcVersion = "";
		fields.groups = groups;
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(
						manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(
				document, parent == null ? null : parent.selection().intent(), SelectionIntent.DEFAULTS,
				ClientPlatform.current());
	}

	private static GroupManifest sameContentDifferentPolicy(GroupManifest manifest) {
		ModpackJsons.CompleteModpackContentFields fields = manifest.toFields();
		fields.groups.get("main").description = "policy-only republish";
		return GroupManifestValidator.validate(fields);
	}

	@Test
	void packHistoryOffersARestoreExactlyWhenTheRollbackPlanAcceptsIt() throws Exception {
		Random random = new Random(0x5EED_2026L);
		int offered = 0;
		int refused = 0;
		for (int round = 0; round < 40; round++) {
			ClientScenario client = ClientScenario.open(temporaryDirectory.resolve("round-" + round));
			Map<String, Group> groups = randomGroups(random, 0);
			SelectedModpackTarget previous = client.apply(generation(client.storage, null, 0, groups));
			int generations = 2 + random.nextInt(2);
			for (int version = 1; version < generations; version++) {
				groups = evolve(random, groups, version);
				previous = client.apply(generation(client.storage, previous, version, groups));
			}
			List<Path> objects = new ArrayList<>();
			try (var stream = Files.walk(client.storage.objectsDirectory())) {
				stream.filter(Files::isRegularFile).forEach(objects::add);
			}
			for (Path object : objects) {
				if (random.nextInt(4) == 0) ImmutableFiles.deleteIfExists(object);
			}
			if (random.nextBoolean()) {
				for (var group : groups.values()) {
					if (random.nextInt(3) == 0) Files.deleteIfExists(client.storage.gamePath(group.path()));
				}
			}

			PackWorkspace.HistoryView history = workspace(client.storage).history(PACK);
			for (JournalEntry entry : history.journal()) {
				if (entry.seq() == history.currentSeq()) continue;
				boolean plans;
				try {
					plans = planRollback(client, entry).isPresent();
				} catch (IOException | IllegalArgumentException refusedPlan) {
					plans = false;
				}
				assertEquals(
						plans, history.restorableSeqs().contains(entry.seq()),
						"round " + round + " generation " + entry.seq());
				if (plans) offered++;
				else refused++;
			}
		}
		assertTrue(offered > 0 && refused > 0, "the property must see both outcomes: " + offered + "/" + refused);
	}

	private static Map<String, Group> randomGroups(Random random, int version) {
		Map<String, Group> groups = new LinkedHashMap<>();
		groups.put("main", new Group(GroupSelectionMode.REQUIRED, "config/main.txt", "main-" + version + "\n"));
		int extra = 1 + random.nextInt(4);
		for (int i = 0; i < extra; i++) groups.put("g" + i, randomGroup(random, "g" + i, version));
		return groups;
	}

	private static Group randomGroup(Random random, String id, int version) {
		GroupSelectionMode[] modes = {GroupSelectionMode.REQUIRED, GroupSelectionMode.RECOMMENDED,
				GroupSelectionMode.OPTIONAL};
		return new Group(modes[random.nextInt(modes.length)], "config/" + id + ".txt", id + "-" + version + "\n");
	}

	private static Map<String, Group> evolve(Random random, Map<String, Group> groups, int version) {
		Map<String, Group> next = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			int roll = random.nextInt(4);
			if (roll == 0 && !entry.getKey().equals("main")) continue;
			Group group = entry.getValue();
			next.put(
					entry.getKey(),
					roll == 1 ? new Group(group.mode(), group.path(), entry.getKey() + "-" + version + "\n") : group);
		}
		if (random.nextBoolean()) next.put("v" + version, randomGroup(random, "v" + version, version));
		return next;
	}

	/**
	 * One generation as a real sync leaves it: the policy staged in the mirror and only the objects of the groups the
	 * default selection fetches in the CAS; an unselected optional group is never downloaded.
	 */
	private static SelectedModpackTarget generation(
			ClientStorage storage,
			SelectedModpackTarget parent,
			int version,
			Map<String, Group> groups) throws Exception {
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groupFields = new LinkedHashMap<>();
		for (var entry : groups.entrySet()) {
			Group group = entry.getValue();
			byte[] content = group.content().getBytes(StandardCharsets.UTF_8);
			if (group.mode() != GroupSelectionMode.OPTIONAL) {
				ClientObjectStore.storeObject(storage, HashUtils.sha1(content), content);
			}
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields fields = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			fields.selection = group.mode();
			fields.files = Map.of(
					group.path(), new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
							String.valueOf(content.length), false, HashUtils.sha1(content), "0"));
			groupFields.put(entry.getKey(), fields);
		}
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = PACK;
		fields.modpackName = "Skyward SMP";
		fields.loader = "";
		fields.loaderVersion = "";
		fields.mcVersion = "";
		fields.groups = groupFields;
		GroupManifest manifest = GroupManifestValidator.validate(fields);
		PackDocument document = parent == null ? TestPacks.document(manifest)
				: TestPacks.document(
						manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(version));
		TestPacks.stageGeneration(storage, document);
		return SelectedModpackTarget.prepare(
				document, parent == null ? null : parent.selection().intent(), SelectionIntent.DEFAULTS,
				ClientPlatform.current());
	}

	private static Optional<ModpackApply.Prepared> planRollback(ClientScenario client, JournalEntry entry)
			throws Exception {
		SelectedModpackTarget target = new ClientGenerationStore(client.storage).rollbackTarget(PACK, entry);
		try (ModpackApply apply = ModpackApply.open(target, client.storage, null, null, null, false, client.loader)) {
			return apply.planRollback();
		}
	}

	private static List<JournalEntry> journal(ClientStorage storage) throws IOException {
		return workspace(storage).history(PACK).journal();
	}

	private static PackWorkspace workspace(ClientStorage storage) {
		return new PackWorkspace(() -> storage, InstalledPacks.ServerNames.NONE, Runnable::run, failure -> {
			throw new AssertionError(failure);
		});
	}
}
