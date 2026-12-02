package pl.skidam.automodpack_core.modpack.group;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;

class SelectedTreeComposerTest {
	@Test
	void deduplicatesSharedFileAndKeepsItWhileOneOwnerRemains() {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(1, false,
				"86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest manifest = manifest(Map.of("main", group(file), "visuals", group(file)));

		var both = SelectedTreeComposer.compose(manifest,
				GroupSelectionResolver.resolve(manifest, SelectionIntent.ofEnabled(Set.of("main", "visuals")), ClientPlatform.LINUX));
		var one = SelectedTreeComposer.compose(manifest,
				GroupSelectionResolver.resolve(manifest, SelectionIntent.ofEnabled(Set.of("visuals")), ClientPlatform.LINUX));

		assertEquals(1, both.list.size());
		assertEquals(1, one.list.size());
		assertEquals(Set.of("main", "visuals"), both.selectedGroups);
	}

	@Test
	void selectionChangeKeepsTargetIdentity() {
		GroupManifest.GroupFile file = new GroupManifest.GroupFile(1, false,
				"86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest manifest = manifest(Map.of("main", group(file), "visuals", group(file)));
		PackDocument document = TestPacks.document(manifest);

		SelectedModpackTarget main = SelectedModpackTarget.prepare(TestPacks.head(manifest), null, SelectionIntent.ofEnabled(Set.of("main")), ClientPlatform.LINUX);
		SelectedModpackTarget visuals = SelectedModpackTarget.prepare(TestPacks.head(manifest), null, SelectionIntent.ofEnabled(Set.of("visuals")), ClientPlatform.LINUX);

		assertEquals(document.contentToken(), main.flatTarget().contentToken);
		assertEquals(main.flatTarget().contentToken, visuals.flatTarget().contentToken);
		assertEquals(document.policySha1(), main.flatTarget().policySha1);
		assertNotEquals(main.flatTarget().selectedGroups, visuals.flatTarget().selectedGroups);
	}

	@Test
	void selectsCorrectMutuallyExclusiveVariant() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(1, false,
				"86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(1, false,
				"e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98", null);
		GroupManifest manifest = manifest(Map.of("first", group(first), "second", group(second)));

		var target = SelectedTreeComposer.compose(manifest,
				GroupSelectionResolver.resolve(manifest, SelectionIntent.ofEnabled(Set.of("second")), ClientPlatform.LINUX));

		assertEquals(second.sha1(), target.list.iterator().next().sha1);
	}

	@Test
	void composesCompleteCatalogueForPreloadWithoutChangingSelection() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(1, false,
				"86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(1, false,
				"e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98", null);
		GroupManifest manifest = manifest(
				Map.of("main", new GroupManifest.Group("", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of("config/first.txt", first))), "optional",
						new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(),
								new TreeMap<>(Map.of("config/second.txt", second)))));
		SelectedModpackTarget target = SelectedModpackTarget.prepareDefault(TestPacks.head(manifest), ClientPlatform.LINUX);

		assertEquals(2, target.completeTarget().list.size());
		assertNotEquals(Set.of("main", "optional"), target.flatTarget().selectedGroups);
	}

	@Test
	void composesAlternativeCatalogueObjectsWithTheSamePath() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(1, false, "base-hash", null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(1, false, "alternative-hash", null);
		GroupManifest manifest = manifest(Map.of("base", group(first), "alternative", group(second)));

		var target = SelectedTreeComposer.composeAll(manifest, null);

		assertEquals(Set.of("base-hash", "alternative-hash"), target.list.stream().map(item -> item.sha1).collect(Collectors.toSet()));
	}

	@Test
	void selectionSummaryCountsASharedPathOnce() {
		GroupManifest.GroupFile shared = new GroupManifest.GroupFile(7, false, "86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest.GroupFile own = new GroupManifest.GroupFile(11, false, "e9d71f5ee7c92d6dc9e92ffdad17b8bd49418f98", null);
		GroupManifest manifest = manifest(Map.of("main",
				new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of("mods/shared.jar", shared))), "visuals",
				new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(),
						new TreeMap<>(Map.of("mods/own.jar", own, "mods/shared.jar", shared)))));

		assertEquals(new GroupSelectionSummary(18), GroupSelectionSummary.of(manifest, Set.of("main", "visuals")));
	}

	@Test
	void selectionSummaryCountsSharedContentOnce() {
		GroupManifest.GroupFile first = new GroupManifest.GroupFile(9, false, "86f7e437faa5a7fce15d1ddcb9eaeaea377667b8", null);
		GroupManifest.GroupFile second = new GroupManifest.GroupFile(9, false, "86F7E437FAA5A7FCE15D1DDCB9EAEAEA377667B8", null);
		GroupManifest manifest = manifest(Map.of("main",
				new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of("mods/first.jar", first))), "visuals",
				new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>(Map.of("mods/second.jar", second)))));

		assertEquals(new GroupSelectionSummary(9), GroupSelectionSummary.of(manifest, Set.of("main", "visuals")));
	}

	@Test
	void invalidPersistedIntentIsReportedWithStructuredResolution(@TempDir Path temporaryDirectory) throws Exception {
		GroupManifest.Category exclusive = new GroupManifest.Category("Shaders", "", CategoryPickMode.AT_MOST_ONE);
		GroupManifest.Group first = new GroupManifest.Group("", "", "shaders", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(), new TreeMap<>());
		GroupManifest.Group second = new GroupManifest.Group("", "", "shaders", GroupSelectionMode.RECOMMENDED, new TreeSet<>(), Set.of(), new TreeMap<>());
		GroupManifest manifest = new GroupManifest("abc1234", "", "", "", "", "", Map.of("shaders", exclusive), new TreeMap<>(Map.of("first", first, "second", second)));
		ClientSelectionStore store = new ClientSelectionStore(temporaryDirectory.resolve("selection.json"));
		SelectionIntent persisted = SelectionIntent.ofEnabled(Set.of("first", "second"));
		store.put(manifest.modpackId(), persisted);

		SelectionResolutionException failure = assertThrows(SelectionResolutionException.class,
				() -> SelectedModpackTarget.prepare(TestPacks.head(manifest), store, ClientPlatform.LINUX));

		assertEquals(persisted, failure.resolution().intent());
		assertTrue(failure.resolution().selectedGroups().isEmpty());
		assertEquals(GroupResolution.Status.CONFLICT, failure.resolution().resolution("first").status());
		assertEquals(GroupResolution.Status.CONFLICT, failure.resolution().resolution("second").status());
	}

	private static GroupManifest manifest(Map<String, GroupManifest.Group> groups) {
		return new GroupManifest("abc1234", "", "", "", "", "", Map.of(), new TreeMap<>(groups));
	}

	private static GroupManifest.Group group(GroupManifest.GroupFile file) {
		return new GroupManifest.Group("", "", "", GroupSelectionMode.OPTIONAL, new TreeSet<>(), Set.of(),
				new TreeMap<>(Map.of("mods/example.jar", file)));
	}
}
