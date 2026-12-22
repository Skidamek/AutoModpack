package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Loaders report the running jar with links resolved, while everything that manages {@code mods/} compares names inside it. */
class GameDirectoryTest {
	@TempDir
	Path directory;

	private Path real;

	@BeforeEach
	void resolveTheTemporaryDirectoryItself() throws IOException {
		real = directory.toRealPath();
	}

	@Test
	void aLinkedInstanceKeepsItsOwnNameForTheRunningJar() throws Exception {
		Path jar = write(real.resolve("elsewhere/mods/automodpack.jar"));
		Path game = link(real.resolve("game"), real.resolve("elsewhere"));

		assertEquals(game.resolve("mods/automodpack.jar"), GameDirectory.instanceJar(game, jar.toRealPath()));
	}

	@Test
	void aLinkedModsDirectoryKeepsItsOwnNameForTheRunningJar() throws Exception {
		Path jar = write(real.resolve("shared/automodpack.jar"));
		Path game = Files.createDirectories(real.resolve("game"));
		link(game.resolve("mods"), real.resolve("shared"));
		link(real.resolve("shared/a-dangling.jar"), real.resolve("nowhere.jar"));

		assertEquals(game.resolve("mods/automodpack.jar"), GameDirectory.instanceJar(game, jar.toRealPath()));
	}

	@Test
	void aLinkedJarIsNamedByItsLink() throws Exception {
		Path jar = write(real.resolve("store/abcdef"));
		Path mods = Files.createDirectories(real.resolve("game/mods"));
		link(mods.resolve("automodpack.jar"), jar);

		assertEquals(mods.resolve("automodpack.jar"), GameDirectory.instanceJar(real.resolve("game"), jar));
	}

	@Test
	void aJarOutsideModsStaysWhereItIs() throws Exception {
		Path jar = write(real.resolve("launcher/automodpack.jar"));
		write(real.resolve("game/mods/other.jar"));

		assertEquals(jar, GameDirectory.instanceJar(real.resolve("game"), jar));
	}

	private static Path write(Path jar) throws IOException {
		Files.createDirectories(jar.getParent());
		return Files.writeString(jar, jar.toString());
	}

	private static Path link(Path link, Path target) {
		try {
			return Files.createSymbolicLink(link, target);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
			return link;
		}
	}
}
