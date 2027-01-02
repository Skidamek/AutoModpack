package pl.skidam.automodpack_core.loader;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Which projection jars load: live copies, editable jars and pinned ids decide, and pinned ids protect their pack copies. */
class ProjectionLoadSelectionTest {
	private static final String LIVE_HASH = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
	private static final String PACK_HASH = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

	private static ModpackLoadSelection.Jar jar(Path path, String logicalPath, String hash, String id) {
		return new ModpackLoadSelection.Jar(path, logicalPath, hash, false, Set.of(id));
	}

	private static List<Path> select(ModpackLoadSelection.Jar... jars) {
		return ModpackLoadSelection.select(List.of(jars), Set.of(), Set.of(), List.of(), List.of()).paths();
	}

	private record SelectCase(
			String name,
			List<ModpackLoadSelection.Jar> jars,
			Set<String> livePaths,
			Set<String> liveHashes,
			List<Set<String>> pinnedIds,
			List<String> pinnedPaths,
			List<Path> expected) {}

	static Stream<SelectCase> selectCases() {
		Path root = Path.of("build", "active", "mods");
		Path sodium = root.resolve("sodium.jar");
		Path controlify = root.resolve("controlify.jar");
		return Stream.of(
				new SelectCase(
						"skips a projection jar already present by hash",
						List.of(jar(sodium, "mods/sodium.jar", LIVE_HASH, "sodium")), Set.of(), Set.of(LIVE_HASH),
						List.of(), List.of(), List.of()),
				new SelectCase(
						"skips a pinned overlapping projection jar and keeps others",
						List.of(
								jar(controlify, "mods/controlify.jar", PACK_HASH, "controlify"),
								jar(sodium, "mods/sodium.jar", PACK_HASH, "sodium")),
						Set.of(), Set.of(), List.of(Set.of("controlify")), List.of("controlify"),
						List.of(sodium.toAbsolutePath().normalize())),
				new SelectCase(
						"a listed pin without a live jar still loads the pack copy",
						List.of(jar(controlify, "mods/controlify.jar", PACK_HASH, "controlify")), Set.of(), Set.of(),
						List.of(Set.of("sodium")), List.of("controlify"),
						List.of(controlify.toAbsolutePath().normalize())),
				new SelectCase(
						"skips editable active mods without a live copy",
						List.of(
								new ModpackLoadSelection.Jar(
										sodium, "mods/sodium.jar", PACK_HASH, true, Set.of("sodium"))),
						Set.of(), Set.of(), List.of(), List.of(), List.of()),
				new SelectCase(
						"skips projection jars with a live jar at the same path",
						List.of(jar(sodium, "mods/sodium.jar", PACK_HASH, "sodium")), Set.of("mods/sodium.jar"),
						Set.of(LIVE_HASH), List.of(), List.of(), List.of()),
				new SelectCase(
						"skips projection jars whose mod id collides with an unpinned live jar",
						List.of(
								jar(sodium, "mods/sodium-0.6.jar", PACK_HASH, "sodium"),
								jar(controlify, "mods/controlify.jar", PACK_HASH, "controlify")),
						Set.of("mods/sodium-0.5.jar"), Set.of(LIVE_HASH), List.of(Set.of("sodium")), List.of(),
						List.of(controlify.toAbsolutePath().normalize())));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("selectCases")
	void projectionSelection(SelectCase c) {
		assertEquals(
				c.expected(),
				ModpackLoadSelection.select(c.jars(), c.livePaths(), c.liveHashes(), c.pinnedIds(), c.pinnedPaths())
						.paths(),
				c.name());
	}

	@Test
	void namesTheOneFactThatLeftEachProjectionJarOut() {
		Path root = Path.of("build", "active", "mods");
		ModpackLoadSelection.Selection selection = ModpackLoadSelection.select(
				List.of(
						new ModpackLoadSelection.Jar(
								root.resolve("editable.jar"), "mods/editable.jar", PACK_HASH, true, Set.of("editable")),
						jar(root.resolve("same-path.jar"), "mods/same-path.jar", PACK_HASH, "same-path"),
						jar(root.resolve("same-bytes.jar"), "mods/same-bytes.jar", LIVE_HASH, "same-bytes"),
						jar(root.resolve("pinned.jar"), "mods/pinned.jar", PACK_HASH, "pinned"),
						jar(root.resolve("conflict.jar"), "mods/conflict.jar", PACK_HASH, "conflict")),
				Set.of("mods/same-path.jar"), Set.of(LIVE_HASH), List.of(Set.of("pinned"), Set.of("conflict")),
				List.of("pinned"));

		assertEquals(List.of(), selection.paths());
		assertEquals(
				List.of(
						ModpackLoadSelection.Reason.LIVE_PATH, ModpackLoadSelection.Reason.LIVE_HASH,
						ModpackLoadSelection.Reason.PINNED, ModpackLoadSelection.Reason.LIVE_ID),
				selection.excluded()
						.stream()
						.filter(excluded -> excluded.reason() != ModpackLoadSelection.Reason.EDITABLE)
						.map(ModpackLoadSelection.Excluded::reason)
						.toList());
		assertEquals(1, selection.excludedBy(ModpackLoadSelection.Reason.EDITABLE));
	}

	@Test
	void normalizesIdsAndDropsReservedAutomodpack() {
		assertEquals(
				List.of("controlify", "ias"),
				PinnedMods.normalize(List.of(" Controlify ", "IAS", "automodpack", "controlify")));
	}

	@Test
	void protectsProjectionIdsThatOverlapAPresentPinnedLiveJar() {
		Set<String> protectedIds = PinnedMods
				.protectedIds(List.of("controlify"), List.of(Set.of("controlify-pro", "controlify"), Set.of("sodium")));
		assertTrue(PinnedMods.protects(protectedIds, Set.of("controlify")));
		assertTrue(PinnedMods.protects(protectedIds, Set.of("controlify-pro")));
		assertFalse(PinnedMods.protects(protectedIds, Set.of("sodium")));
	}

	@Test
	void missingLiveJarDoesNotProtectThePackCopy() {
		assertTrue(PinnedMods.protectedIds(List.of("controlify"), List.of(Set.of("sodium"))).isEmpty());
	}
}
