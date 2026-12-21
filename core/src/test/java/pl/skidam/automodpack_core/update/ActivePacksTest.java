package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Which pack writes the running game never shows, read from the player's real options and shader configs. */
class ActivePacksTest {

	@TempDir
	Path game;

	@Test
	void onlyPacksTheGameUsesAreNoticed() throws IOException {
		Files.writeString(game.resolve("options.txt"), """
				version:4189
				resourcePacks:["vanilla","fabric","file/Faithful 32x.zip","file/ui-tweaks"]
				incompatibleResourcePacks:[]
				""");
		Files.createDirectories(game.resolve("config"));
		Files.writeString(game.resolve("config/iris.properties"), """
				#This file stores configuration options for Iris
				enableShaders=true
				shaderPack=ComplementaryReimagined_r5.zip
				""");
		ActivePacks packs = ActivePacks.read(game);

		assertFalse(packs.unnoticed("resourcepacks/Faithful 32x.zip"));
		assertTrue(packs.isActiveResourcePack("resourcepacks/Faithful 32x.zip"));
		assertFalse(packs.unnoticed("resourcepacks/ui-tweaks/assets/minecraft/textures/gui/icons.png"));
		assertTrue(packs.unnoticed("resourcepacks/Spare.zip"));
		assertFalse(packs.isActiveResourcePack("resourcepacks/Spare.zip"));
		assertFalse(packs.unnoticed("shaderpacks/ComplementaryReimagined_r5.zip"));
		assertTrue(packs.isActiveShaderPath("shaderpacks/ComplementaryReimagined_r5.zip"));
		assertFalse(
				packs.unnoticed("shaderpacks/ComplementaryReimagined_r5.zip.txt"),
				"per-pack .txt settings belong to the active shader pack");
		assertTrue(packs.isActiveShaderPath("shaderpacks/ComplementaryReimagined_r5.zip.txt"));
		assertTrue(packs.unnoticed("shaderpacks/BSL.zip"));
		assertTrue(packs.unnoticed("shaderpacks/BSL.zip.txt"));
		assertFalse(packs.isActiveShaderPath("shaderpacks/BSL.zip.txt"));
		assertFalse(packs.unnoticed("options.txt"), "options.txt decides which packs are used");
		assertFalse(packs.unnoticed("mods/sodium.jar"));
		assertFalse(packs.unnoticed("config/sodium-options.json"));
	}

	@Test
	void folderShaderPackAndItsSettingsTxtAreBothNoticed() throws IOException {
		Files.createDirectories(game.resolve("config"));
		Files.writeString(game.resolve("config/iris.properties"), "enableShaders=true\nshaderPack=MyFolder\n");
		ActivePacks packs = ActivePacks.read(game);

		assertFalse(packs.unnoticed("shaderpacks/MyFolder/shaders/gbuffers_terrain.fsh"));
		assertFalse(packs.unnoticed("shaderpacks/MyFolder.txt"));
		assertTrue(packs.isActiveShaderPath("shaderpacks/MyFolder.txt"));
		assertTrue(packs.unnoticed("shaderpacks/OtherFolder.txt"));
	}

	@Test
	void aShaderPackThatIsSwitchedOffIsNotShown() throws IOException {
		Files.createDirectories(game.resolve("config"));
		Files.writeString(game.resolve("config/oculus.properties"), "enableShaders=false\nshaderPack=BSL.zip\n");
		ActivePacks packs = ActivePacks.read(game);
		assertTrue(packs.unnoticed("shaderpacks/BSL.zip"));
		assertTrue(packs.unnoticed("shaderpacks/BSL.zip.txt"));
	}

	@Test
	void unreadableOptionsMakeEveryPackNoticed() throws IOException {
		Files.writeString(game.resolve("options.txt"), "resourcePacks:\"file/a.zip\"\n");
		ActivePacks packs = ActivePacks.read(game);
		assertFalse(packs.unnoticed("resourcepacks/b.zip"));
		assertFalse(packs.unnoticed("shaderpacks/c.zip"));
	}

	@Test
	void aFreshGameWithNoOptionsShowsNoFilePacks() {
		assertTrue(ActivePacks.read(game).unnoticed("resourcepacks/a.zip"));
	}
}
