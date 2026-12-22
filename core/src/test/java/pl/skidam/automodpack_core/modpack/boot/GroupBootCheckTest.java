package pl.skidam.automodpack_core.modpack.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.modpack.CategoryPickMode;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;

class GroupBootCheckTest {
	private static final GroupSelectionMode REQUIRED = GroupSelectionMode.REQUIRED;
	private static final GroupSelectionMode RECOMMENDED = GroupSelectionMode.RECOMMENDED;
	private static final GroupSelectionMode OPTIONAL = GroupSelectionMode.OPTIONAL;

	private final BootFixtures fabric = new BootFixtures("fabric");
	private final BootFixtures neoforge = new BootFixtures("neoforge");

	@Test
	void aMissingModNamesTheGroupThatHasItAndTheLineToSet() {
		fabric.group("main", REQUIRED, fabric.jar(fabric.mod("base", "1", "needs minecraft >=5", "needs java >=99")))
				.group("libs", OPTIONAL, fabric.jar(fabric.mod("api", "3")))
				.group("horizons", OPTIONAL, fabric.jar(fabric.mod("lod", "2", "needs api >=2")));
		fabric.fieldsOf("horizons").name = "Distant Horizons";
		fabric.fieldsOf("horizons").requires = Set.of("main");
		assertEquals(
				List.of(
						"Players who pick 'Distant Horizons' cannot start the game:",
						"lod 2 needs api >=2, and no group they get has it.",
						"Group 'libs' has it. Set in [groups.horizons]: requires = [\"main\", \"libs\"]"),
				fabric.report());
		fabric.fieldsOf("horizons").requires = Set.of("main", "libs");
		assertEquals(List.of(), fabric.report());
	}

	@Test
	void brokenDefaultsAndRequiredGroupsSaySo() {
		fabric.group("main", REQUIRED, fabric.jar(fabric.mod("base", "1", "needs minecraft <5")))
				.group("shaders", RECOMMENDED, fabric.jar(fabric.mod("iris", "1", "needs sodium >=4")))
				.group("fps", OPTIONAL, fabric.jar(fabric.mod("sodium", "3")));
		assertEquals(
				List.of(
						"Players cannot start the game:", "base 1 needs minecraft <5, and they get minecraft 5.",
						"Players who get 'shaders', which is on by default, cannot start the game:",
						"iris 1 needs sodium >=4, and the pack only has version 3."),
				fabric.report());
		assertEquals(
				List.of(
						"Players who get 'shaders', which is on by default, cannot start the game:",
						"iris 1 needs sodium >=4, and the pack only has version 3."),
				fabric.hideVersions().report(), "a version the pack does not advertise is never checked");
	}

	@Test
	void aClashNeedsBothGroupsAndSuggestsAConflict() {
		fabric.group("one", OPTIONAL, fabric.jar(fabric.mod("a", "1", "breaks b <3")))
				.group("two", OPTIONAL, fabric.jar(fabric.mod("b", "2")));
		assertEquals(
				List.of(
						"Players who pick 'one' and 'two' cannot start the game:", "a 1 does not work with b 2.",
						"To keep players from picking both, set in [groups.one]: conflicts = [\"two\"]"),
				fabric.report());
		fabric.fieldsOf("two").conflicts = Set.of("one");
		assertEquals(List.of(), fabric.report());
	}

	@Test
	void aClashInsideOneGroupOrByDefaultSuggestsNoLineThatWouldNotPublish() {
		String advice = "Use versions that work together, or remove one of them.";
		neoforge.group("one", RECOMMENDED, neoforge.jar(neoforge.mod("a", "1", "optional b >=3")))
				.group("two", RECOMMENDED, neoforge.jar(neoforge.mod("b", "2")));
		assertEquals(
				List.of(
						"Players who get 'one' and 'two', which are on by default, cannot start the game:",
						"a 1 only works with b >=3, and they get b 2.", advice),
				neoforge.report());
	}

	@Test
	void partialOverridesOfSeveralGroupsApplyTogether() {
		neoforge.group("one", REQUIRED, neoforge.jar(neoforge.mod("a", "1", "needs absent")))
				.group("two", REQUIRED, neoforge.jar(neoforge.mod("b", "1", "needs absent")))
				.partialOverrides("one", "[dependencyOverrides]\na = [\"-absent\"]\n");
		assertEquals(2, neoforge.report().size(), neoforge.report().toString());
		neoforge.partialOverrides("two", "[dependencyOverrides]\nb = [\"-absent\"]\n");
		assertEquals(List.of(), neoforge.report());
	}

	@Test
	void anyCopyThatFitsIsEnough() {
		fabric.group(
				"main", REQUIRED, fabric.jar(fabric.mod("a", "1", "needs lib >=2", "breaks lib <2")),
				fabric.jar(fabric.mod("b", "1"), fabric.mod("lib", "1")),
				fabric.jar(fabric.mod("c", "1"), fabric.mod("lib", "2")));
		assertEquals(List.of(), fabric.report());
	}

	@Test
	void aNestedModIsReportedOnlyWhereItsLoaderWouldLoadIt() {
		for (BootFixtures pack : List.of(fabric, neoforge)) {
			pack.group("main", REQUIRED, pack.jar(pack.mod("a", "1"), pack.mod("lib", "1", "needs absent")));
		}
		assertEquals(List.of(), fabric.report(), "Fabric skips a nested mod that nothing needs");
		assertEquals(
				List.of(
						"Players cannot start the game:",
						"lib 1 (inside a-1.jar) needs absent, and no group has it. Add the mod to the pack."),
				neoforge.report());
		fabric.group("more", REQUIRED, fabric.jar(fabric.mod("b", "1", "needs lib")));
		assertEquals(neoforge.report(), fabric.report(), "the mod at the end of the chain is the one to fix");
	}

	@Test
	void fabricDropsRulesAboutModsItLeavesOutOnClients() {
		DeclaredMod server = new DeclaredMod(
				"fabric", "server", "1", Set.of(), ModEnvironment.SERVER, false,
				fabric.mod("x", "1", "needs absent").requirements());
		fabric.group(
				"main", REQUIRED, BootFixtures.jar(ModEnvironment.SERVER, server),
				fabric.jar(fabric.mod("a", "1", "needs server")));
		assertEquals(List.of(), fabric.report());
	}

	@Test
	void aForcedPickDoesNotHideWhatTheOtherPickLacks() {
		fabric.category("renderer", CategoryPickMode.EXACTLY_ONE)
				.group("main", REQUIRED, fabric.jar(fabric.mod("a", "1", "needs api")))
				.group("fast", RECOMMENDED, fabric.jar(fabric.mod("fast", "1"), fabric.mod("api", "1")))
				.group("pretty", OPTIONAL, fabric.jar(fabric.mod("pretty", "1")));
		fabric.fieldsOf("fast").category = "renderer";
		fabric.fieldsOf("pretty").category = "renderer";
		assertEquals(
				List.of(
						"Players who pick 'pretty' cannot start the game:",
						"a 1 needs api, and no group they get has it.",
						"Group 'fast' has it, but players cannot have it together with 'main'."),
				fabric.report());
	}

	@Test
	void onlyTheAffectedPlatformsAreNamed() {
		fabric.group("main", REQUIRED, fabric.jar(fabric.mod("a", "1", "needs natives")))
				.group("desktop", REQUIRED, fabric.jar(fabric.mod("natives", "1")));
		fabric.fieldsOf("desktop").compatiblePlatforms = Set.of("windows", "linux");
		assertEquals("Players cannot start the game on macos:", fabric.report().get(0));
	}

	@Test
	void anOverrideCountsOnlyWhenAGroupShipsIt() {
		String allowed = "{\"version\": 1, \"overrides\": {\"a\": {\"-depends\": {\"minecraft\": \"\"}}}}";
		fabric.group("main", REQUIRED, fabric.jar(fabric.mod("a", "1", "needs minecraft <5"))).serverOverrides(allowed);
		assertEquals(
				List.of(
						"Players cannot start the game:", "a 1 needs minecraft <5, and they get minecraft 5.",
						"This server allows it in its own config/fabric_loader_dependencies.json. Ship that override with the pack to allow it for players too."),
				fabric.report());
		assertEquals(List.of(), fabric.overrides("main", allowed).report());

		neoforge.group("main", REQUIRED, neoforge.jar(neoforge.mod("a", "1", "needs minecraft <5", "needs b")))
				.overrides("main", "[dependencyOverrides]\na = [\"-minecraft\", \"-b\", \"+c\"]\n");
		assertEquals(List.of(), neoforge.report(), "the overridden mods themselves do not have to be there");
	}

	@Test
	void anOverrideFileTheLoaderRefusesOrWarnsAboutIsReported() {
		fabric.group("main", REQUIRED, fabric.jar(fabric.mod("a", "1")))
				.group("extra", OPTIONAL)
				.overrides("extra", "{\"version\": 2}");
		assertEquals(
				List.of(
						"Players who pick 'extra' cannot start the game:",
						"The loader cannot read config/fabric_loader_dependencies.json from group 'extra': its \"version\" has to be 1"),
				fabric.report());

		neoforge.group("main", REQUIRED, neoforge.jar(neoforge.mod("a", "1")))
				.group("extra", OPTIONAL, neoforge.jar(neoforge.mod("b", "1")))
				.overrides("main", "[dependencyOverrides]\nb = \"-minecraft\"\n");
		assertEquals(
				List.of(
						"Players see a warning on every start:",
						"config/fml.toml has an override for b, which they do not get. Ship the override in the group that has the mod."),
				neoforge.report());
	}

	@Test
	void connectorLetsFabricModsProvideButNeverChecksThem() {
		DeclaredMod fabricMod = fabric.mod("lib", "1", "needs absent");
		neoforge.group("main", REQUIRED, neoforge.jar(neoforge.mod("a", "1", "needs lib")), neoforge.jar(fabricMod));
		assertEquals("a 1 needs lib, and no group has it. Add the mod to the pack.", neoforge.report().get(1));
		neoforge.group(
				"main", REQUIRED, neoforge.jar(neoforge.mod("a", "1", "needs lib")), neoforge.jar(fabricMod),
				neoforge.jar(neoforge.mod("connector", "1")));
		assertEquals(List.of(), neoforge.report());
	}
}
