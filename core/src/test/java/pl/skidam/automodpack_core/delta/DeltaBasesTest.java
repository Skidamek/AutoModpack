package pl.skidam.automodpack_core.delta;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DeltaBasesTest {
	/** Real file names of consecutive Modrinth releases: both sides of each bump share one stem. */
	@ParameterizedTest
	@CsvSource({
			"/mods/create-fabric-6.0.8.1+build.1744-mc1.20.1.jar, /mods/create-fabric-6.0.8.0+build.1734-mc1.20.1.jar, /mods/create-fabric",
			"/mods/fabric-api-0.170.0+26.4.1.jar, /mods/fabric-api-0.169.5+26.4.1.jar, /mods/fabric-api",
			"/mods/Xaeros_Minimap_26.6.7_Forge_26.4.jar, /mods/Xaeros_Minimap_26.6.5_Forge_26.4.jar, /mods/xaeros_minimap",
			"/mods/jei-26.4-neoforge-32.5.0.14.jar, /mods/jei-26.4-neoforge-32.5.0.13.jar, /mods/jei",
			"/mods/modernfix-fabric-5.28.10+mc1.20.1.jar, /mods/modernfix-fabric-5.28.9+mc1.20.1.jar, /mods/modernfix-fabric",
			"/resourcepacks/FreshAnimations_v1.11.2.zip, /resourcepacks/FreshAnimations_v1.11.1.zip, /resourcepacks/freshanimations"})
	void consecutiveReleasesShareAStem(String newer, String older, String stem) {
		assertEquals(stem, DeltaBases.stemKey(newer));
		assertEquals(stem, DeltaBases.stemKey(older));
	}

	@Test
	void theSamePathWinsThenAUniqueStemAndAnAmbiguousStemSeedsNothing() {
		Map<String, String> installed = Map.of(
				"/resourcepacks/pack.zip", "old-pack", "/mods/create-6.0.8.jar", "old-create",
				"/mods/lib-1.0-fabric.jar", "lib-a", "/mods/lib-1.0-quilt.jar", "lib-b");
		Map<String, String> targets = Map.of(
				"/resourcepacks/pack.zip", "new-pack", "/mods/create-6.0.9.jar", "new-create", "/mods/lib-1.1.jar",
				"new-lib", "/config/create-6.0.9.jar", "elsewhere");

		assertEquals(Map.of("new-pack", "old-pack", "new-create", "old-create"), DeltaBases.choose(targets, installed));
	}

	@Test
	void anUnchangedObjectIsNoBaseForItself() {
		assertEquals(Map.of(), DeltaBases.choose(Map.of("/mods/a-1.jar", "same"), Map.of("/mods/a-1.jar", "same")));
	}

	@Test
	void platformProjectKeyMatchesRenamedModJarWhoseStemChanged() {
		Map<String, String> installed = Map.of("/mods/sodium-fabric-0.5.8.jar", "old-sodium");
		Map<String, String> targets = Map.of("/mods/sodium-mc1.21-0.6.0.jar", "new-sodium");
		Map<String, String> projectKeys = Map.of(
				"old-sodium", "mr:https://modrinth.com/mod/sodium", "new-sodium", "mr:https://modrinth.com/mod/sodium");
		assertEquals(Map.of("new-sodium", "old-sodium"), DeltaBases.choose(targets, installed, projectKeys));
	}
}
