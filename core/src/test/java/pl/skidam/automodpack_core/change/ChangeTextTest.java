package pl.skidam.automodpack_core.change;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.platforms.CurseForgeAPI;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.platforms.ModrinthAPI;
import pl.skidam.automodpack_core.platforms.PlatformCache;

/** Change-set folding, browser projection, and platform references. */

class ChangeTextTest {

	@TempDir
	Path temporaryDirectory;

	private static final String OLD_HASH = "2222222222222222222222222222222222222222";

	private static final String NEW_HASH = "1111111111111111111111111111111111111111";

	private static final String MODRINTH_PAGE = "https://modrinth.com/mod/example";

	private static final String CURSEFORGE_PAGE = "https://www.curseforge.com/minecraft/mc-mods/example";

	@Test
	void foldsLogicalPathWithoutDroppingPhysicalOccurrencesOrReferences() {
		ChangeSet changes = ChangeSet.of(
				List.of(
						change(
								"config/shared.json", ChangeSet.Kind.REMOVED, "PROJECTION", null, OLD_HASH,
								List.of("https://old.example")),
						change(
								"config/shared.json", ChangeSet.Kind.ADDED, "GAME_DIR", NEW_HASH, null,
								List.of("https://new.example"))));
		assertEquals(ChangeSet.Kind.MODIFIED, changes.changes().get(0).kind());
		assertEquals(
				List.of("GAME_DIR", "PROJECTION"),
				occurrences(changes).stream().map(ChangeSet.Occurrence::location).toList());
		assertEquals(
				List.of("https://new.example", "https://old.example"),
				occurrences(changes).stream().flatMap(occurrence -> occurrence.references().stream()).toList());
		assertEquals(new ChangeSet.Summary(0, 1, 0, 0, 0, 0, 0), changes.summary());
	}

	@Test
	void addsReferencesWithoutMutatingTheOriginalSet() {
		ChangeSet original = ChangeSet.of(
				List.of(
						change(
								"mods/example.jar", ChangeSet.Kind.MODIFIED, "GAME_DIR", OLD_HASH, NEW_HASH,
								List.of())));
		ChangeSet enriched = original
				.withReferences((location, path) -> List.of("https://example.invalid", "https://example.invalid"));
		assertEquals(List.of(), occurrences(original).get(0).references());
		assertEquals(List.of("https://example.invalid"), occurrences(enriched).get(0).references());
		assertThrows(UnsupportedOperationException.class, () -> enriched.changes().add(null));
	}

	@Test
	void occurrenceValidatesHashesSizesAndContentKind() {
		ChangeSet.Occurrence absent = new ChangeSet.Occurrence(
				"GAME_DIR", "mods/example.jar", 12, null, OLD_HASH, NEW_HASH, null, List.of(), List.of());
		assertNull(absent.beforeSize());
		assertEquals("mod", absent.contentKind());
		ChangeSet.Occurrence known = new ChangeSet.Occurrence(
				"GAME_DIR", "mods/example.jar", 12, 12L, null, OLD_HASH, NEW_HASH, List.of(), List.of());
		assertEquals(12L, known.beforeSize());
		assertEquals(
				List.of("https://example.invalid"),
				known.withReferences(List.of("https://example.invalid")).references());
		assertThrows(
				IllegalArgumentException.class, () -> new ChangeSet.Occurrence(
						"GAME_DIR", "mods/example.jar", 12, -1L, null, OLD_HASH, NEW_HASH, List.of(), List.of()));
		assertThrows(
				IllegalArgumentException.class, () -> new ChangeSet.Occurrence(
						"GAME_DIR", "mods/example.jar", 12, null, "not-a-hash", NEW_HASH, null, List.of(), List.of()));
	}

	@Test
	void foldersKeepOnlyMatchingFilesAndAggregateKinds() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection
				.project(changes(), new ChangeBrowserProjection.Filter("SUB", Set.of("CONFIG"), Set.of("main"), null));
		assertEquals(List.of("config/sub", "config/sub/changed.json"), paths(projection));
		ChangeBrowserProjection.FolderRow folder = (ChangeBrowserProjection.FolderRow) projection.rows().get(0);
		assertEquals(1, folder.aggregate().fileCount());
		assertEquals(8, folder.aggregate().byteCount());
		assertEquals(
				new ChangeBrowserProjection.KindAggregate(1, 8), folder.aggregate().forKind(ChangeSet.Kind.MODIFIED));
		assertEquals(1, projection.total().fileCount());
	}

	@Test
	void groupFilterKeepsTheFilesOfThatGroup() {
		ChangeBrowserProjection.FileRow row = ChangeBrowserProjection
				.project(changes(), new ChangeBrowserProjection.Filter("", Set.of(), Set.of("optional"), null))
				.files()
				.get(0);
		assertEquals("mods/removed.jar", row.path());
		assertEquals(Set.of("mod"), row.contentKinds());
		assertEquals(Set.of("optional"), row.features());
		assertEquals(ChangeSet.Kind.REMOVED, row.kind());
	}

	@Test
	void everyFolderHeadsItsOwnFilesOnly() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection.project(
				ChangeSet.of(
						List.of(
								change("config-old/a.cfg", ChangeSet.Kind.ADDED, "config", List.of()),
								change("config/sub/b.cfg", ChangeSet.Kind.ADDED, "config", List.of()),
								change("config/z.cfg", ChangeSet.Kind.ADDED, "config", List.of()),
								change("options.txt", ChangeSet.Kind.ADDED, "config", List.of()))),
				ChangeBrowserProjection.Filter.all());
		assertEquals(
				List.of(
						"options.txt", "config", "config/z.cfg", "config/sub", "config/sub/b.cfg", "config-old",
						"config-old/a.cfg"),
				paths(projection));
		assertEquals(1, ((ChangeBrowserProjection.FolderRow) projection.rows().get(1)).aggregate().fileCount());
		assertEquals(
				List.of("options.txt", "config", "config/sub", "config/sub/b.cfg", "config-old", "config-old/a.cfg"),
				paths(projection.collapse(Set.of("config"))));
	}

	@Test
	void catalogueChangesUseTheSameProjectionAsDiffChanges() {
		ChangeSet catalogue = ChangeSet
				.catalogue(manifest(Map.of("mods/example.jar", new GroupManifest.GroupFile(5, false, NEW_HASH, null))));
		ChangeBrowserProjection.FileRow row = ChangeBrowserProjection
				.project(catalogue, ChangeBrowserProjection.Filter.all())
				.files()
				.get(0);
		assertEquals(ChangeSet.Kind.PRESERVED, row.kind());
		assertEquals(Set.of("mod"), row.contentKinds());
		assertEquals(
				new ChangeBrowserProjection.KindAggregate(1, 5),
				ChangeBrowserProjection.project(catalogue, ChangeBrowserProjection.Filter.all())
						.total()
						.forKind(ChangeSet.Kind.PRESERVED));
	}

	@Test
	void infersPathContentKindWhenAProducerHasNoExplicitType() {
		assertEquals(Set.of("config"), row("config/options.json", ChangeSet.Kind.MODIFIED).contentKinds());
		assertEquals(Set.of("mod"), row("mods/example.jar", ChangeSet.Kind.ADDED).contentKinds());
	}

	@Test
	void projectionsAndFiltersAreImmutable() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection
				.project(changes(), ChangeBrowserProjection.Filter.all());
		assertThrows(UnsupportedOperationException.class, () -> projection.rows().clear());
		assertThrows(UnsupportedOperationException.class, () -> projection.total().byKind().clear());
	}

	@Test
	void collapseKeepsTheFolderAndFullTotals() {
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection
				.project(changes(), ChangeBrowserProjection.Filter.all());
		ChangeBrowserProjection.Projection collapsed = projection.collapse(Set.of("config"));
		assertEquals(
				List.of(
						"mods", "mods/removed.jar", "config", "config/sub", "config/sub/changed.json", "resourcepacks",
						"resourcepacks/kept.zip"),
				paths(collapsed));
		assertEquals(projection.total(), collapsed.total());
	}

	@Test
	void metadataEffectsRemainVisibleWithoutFileChanges() {
		ChangeSet changes = ChangeSet.empty()
				.withEffects(List.of(new ChangeSet.Effect("pack.modified", "modpackName")));
		ChangeBrowserProjection.Projection projection = ChangeBrowserProjection
				.project(changes, ChangeBrowserProjection.Filter.all());
		assertEquals(
				List.of(new ChangeSet.Effect("pack.modified", "modpackName")),
				projection.effects().stream().map(ChangeBrowserProjection.EffectRow::effect).toList());
		assertEquals(1, projection.rows().size());
	}

	@Test
	void sourceFilterSeparatesPublishedFilesFromModsAndPacksWithoutASource() {
		ChangeSet changes = ChangeSet.of(
				List.of(
						change(
								"mods/published.jar", ChangeSet.Kind.PRESERVED, "mod",
								List.of("https://modrinth.com/mod/example")),
						change("mods/custom.jar", ChangeSet.Kind.PRESERVED, "mod", List.of()),
						change("resourcepacks/custom.zip", ChangeSet.Kind.PRESERVED, "resourcepack", List.of()),
						change("shaderpacks/custom.zip", ChangeSet.Kind.PRESERVED, "shader", List.of()),
						change("shaderpacks/custom.zip.txt", ChangeSet.Kind.PRESERVED, "shader", List.of()),
						change("config/kept.cfg", ChangeSet.Kind.PRESERVED, "config", List.of())));
		assertEquals(
				List.of("mods", "mods/published.jar"),
				paths(
						ChangeBrowserProjection.project(
								changes, new ChangeBrowserProjection.Filter("", Set.of(), Set.of(), Boolean.TRUE))));
		assertEquals(
				List.of(
						"mods", "mods/custom.jar", "resourcepacks", "resourcepacks/custom.zip", "shaderpacks",
						"shaderpacks/custom.zip"),
				paths(
						ChangeBrowserProjection.project(
								changes, new ChangeBrowserProjection.Filter("", Set.of(), Set.of(), Boolean.FALSE))));
	}

	@Test
	void ignoresDeletedCurseForgePlaceholderPages() throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			cache.putModrinth(
					NEW_HASH,
					new ModrinthAPI(
							"example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1,
							NEW_HASH),
					MODRINTH_PAGE);
			cache.putCurseForge(
					NEW_HASH,
					new CurseForgeAPI(
							"https://edge.forgecdn.net/file.jar", "1", "example.jar", "1", NEW_HASH, 1318792, 0, 0,
							"https://www.curseforge.com/minecraft/mc-mods/project-1318792"));
			ChangeSet referenced = PlatformReferences.withCachedReferences(catalogue(), cache);
			assertEquals(List.of(MODRINTH_PAGE), occurrences(referenced).get(0).references());
			assertNull(cache.getAll(List.of(NEW_HASH)).get(NEW_HASH).curseforge().projectPageUrl());
		}
	}

	@Test
	void asksThePlatformsOnlyAboutPublishableFilesWithoutAPage() throws Exception {
		ChangeSet changes = ChangeSet.of(
				List.of(
						change("mods/new.jar", ChangeSet.Kind.ADDED, "mod", null, NEW_HASH, List.of()),
						change("mods/known.jar", ChangeSet.Kind.ADDED, "mod", null, OLD_HASH, List.of(MODRINTH_PAGE)),
						change("config/a.json", ChangeSet.Kind.ADDED, "config", null, "c".repeat(40), List.of())));
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			FetchManager.Lookups down = new FetchManager.Lookups(sha1s -> null, ids -> Map.of(), murmurs -> List.of());
			assertFalse(PlatformReferences.lookUpMissingPages(List.of(changes), cache, sha1 -> "1", down));
			assertTrue(PlatformReferences.missingPages(List.of(changes)));

			FetchManager.Lookups listed = new FetchManager.Lookups(sha1s -> {
				assertEquals(List.of(NEW_HASH), sha1s);
				return List.of(
						new ModrinthAPI("id", "https://cdn.modrinth.com/data/id/new.jar", "1", "new.jar", 1, NEW_HASH));
			}, ids -> Map.of("id", "new"), murmurs -> List.of());
			assertTrue(PlatformReferences.lookUpMissingPages(List.of(changes), cache, sha1 -> "1", listed));
			ChangeSet resolved = PlatformReferences.withCachedReferences(changes, cache);
			assertFalse(PlatformReferences.missingPages(List.of(resolved)));
			assertTrue(
					resolved.changes()
							.stream()
							.flatMap(change -> change.occurrences().stream())
							.anyMatch(o -> o.references().equals(List.of("https://modrinth.com/mod/new"))));
		}
	}

	@Test
	void attachesCachedPagesWhenACatalogueOccurrenceHasOnlyAnAfterHash() throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			cache.putModrinth(
					NEW_HASH,
					new ModrinthAPI(
							"example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1,
							NEW_HASH),
					MODRINTH_PAGE);
			cache.putCurseForge(
					NEW_HASH,
					new CurseForgeAPI(
							"https://edge.forgecdn.net/file.jar", "1", "example.jar", "1", NEW_HASH, 12, 0, 0,
							CURSEFORGE_PAGE));
			assertEquals(
					List.of(MODRINTH_PAGE, CURSEFORGE_PAGE),
					occurrences(PlatformReferences.withCachedReferences(catalogue(), cache)).get(0).references());
		}
	}

	@Test
	void diffOccurrencesLookUpTheirAfterHashButRemovalsKeepTheirBeforeHash() throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			cache.putModrinth(
					NEW_HASH,
					new ModrinthAPI(
							"example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1,
							NEW_HASH),
					MODRINTH_PAGE);
			ChangeSet edited = PlatformReferences.withCachedReferences(
					ChangeSet.of(
							List.of(
									change(
											"mods/example.jar", ChangeSet.Kind.MODIFIED, "diff", OLD_HASH, NEW_HASH,
											List.of()))),
					cache);
			assertEquals(
					List.of(MODRINTH_PAGE), occurrences(edited).get(0).references(),
					"an edited file resolves through its new bytes");
			ChangeSet removed = PlatformReferences.withCachedReferences(
					ChangeSet.of(
							List.of(
									change(
											"mods/example.jar", ChangeSet.Kind.REMOVED, "diff", NEW_HASH, null,
											List.of()))),
					cache);
			assertEquals(
					List.of(MODRINTH_PAGE), occurrences(removed).get(0).references(),
					"a removed file still answers through its old bytes");
		}
	}

	@Test
	void editedAfterHashWithoutAHitDoesNotInheritBeforeHashPages() throws Exception {
		try (PlatformCache cache = new PlatformCache(temporaryDirectory)) {
			cache.putModrinth(
					NEW_HASH,
					new ModrinthAPI(
							"example", "https://cdn.modrinth.com/data/example/file.jar", "1", "example.jar", 1,
							NEW_HASH),
					MODRINTH_PAGE);
			ChangeSet referenced = PlatformReferences.withCachedReferences(
					ChangeSet.of(
							List.of(
									change(
											"mods/example.jar", ChangeSet.Kind.MODIFIED, "diff", NEW_HASH, OLD_HASH,
											List.of()))),
					cache);
			assertEquals(List.of(), occurrences(referenced).get(0).references());
		}
	}

	private static ChangeSet changes() {
		return ChangeSet.of(
				List.of(
						change("config/sub/changed.json", ChangeSet.Kind.MODIFIED, "main", 8, "config"),
						change("config/added.json", ChangeSet.Kind.ADDED, "main", 4, "config"),
						change("mods/removed.jar", ChangeSet.Kind.REMOVED, "optional", 3, "mod"),
						change("resourcepacks/kept.zip", ChangeSet.Kind.PRESERVED, "main", 9, "resourcepack")));
	}

	private static ChangeSet catalogue() {
		return ChangeSet
				.catalogue(manifest(Map.of("mods/example.jar", new GroupManifest.GroupFile(1, false, NEW_HASH, null))));
	}

	private static GroupManifest manifest(Map<String, GroupManifest.GroupFile> files) {
		GroupManifest.Group group = new GroupManifest.Group(
				"Main", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(), new TreeMap<>(files));
		return new GroupManifest(
				"pack", "Pack", "1", "fabric", "1", "1.21", Map.of(), new TreeMap<>(Map.of("main", group)));
	}

	private static ChangeSet.Change change(
			String path,
			ChangeSet.Kind kind,
			String location,
			String beforeHash,
			String afterHash,
			List<String> references) {
		return new ChangeSet.Change(
				path, kind,
				List.of(
						new ChangeSet.Occurrence(
								location, path, 4, null, beforeHash, afterHash, null, List.of(), references)));
	}

	private static ChangeSet.Change change(
			String path,
			ChangeSet.Kind kind,
			String group,
			long size,
			String contentKind) {
		return new ChangeSet.Change(
				path, kind,
				List.of(
						new ChangeSet.Occurrence(
								"catalogue", path, size, null, null, NEW_HASH, contentKind, List.of(group),
								List.of())));
	}

	private static ChangeSet.Change change(
			String path,
			ChangeSet.Kind kind,
			String contentKind,
			List<String> references) {
		return new ChangeSet.Change(
				path, kind,
				List.of(
						new ChangeSet.Occurrence(
								"catalogue", path, 8, null, null, NEW_HASH, contentKind, List.of("main"), references)));
	}

	private static ChangeBrowserProjection.FileRow row(String path, ChangeSet.Kind kind) {
		ChangeSet.Change change = new ChangeSet.Change(
				path, kind,
				List.of(new ChangeSet.Occurrence("projection", path, 3, null, null, null, null, List.of(), List.of())));
		return new ChangeBrowserProjection.FileRow(change.logicalPath(), change.kind(), change.occurrences());
	}

	private static List<String> paths(ChangeBrowserProjection.Projection projection) {
		return projection.rows().stream().map(ChangeBrowserProjection.Row::path).toList();
	}

	private static List<ChangeSet.Occurrence> occurrences(ChangeSet changes) {
		return changes.changes().get(0).occurrences();
	}
}
