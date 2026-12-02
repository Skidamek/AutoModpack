package pl.skidam.automodpack_core.modpack.group;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

class ModpackPathPolicyTest {
	@Test
	void activeModIsAJarUnderMods() {
		assertTrue(ModpackPathPolicy.isActiveMod("mods/main.jar"));
		assertTrue(ModpackPathPolicy.isActiveMod("mods/nested/main.jar"));
		assertFalse(ModpackPathPolicy.isActiveMod("mods/README.txt"));
		assertFalse(ModpackPathPolicy.isActiveMod("config/main.jar"));
		assertFalse(ModpackPathPolicy.isActiveMod("mods/../config/main.jar"));
	}

	@Test
	void packsCannotClaimInstanceRootBootstrapFile() {
		assertFalse(ModpackPathPolicy.isValidPublishedPath("automodpack-bootstrap.json"));
		assertFalse(ModpackPathPolicy.isValidPublishedPath("automodpack/automodpack-bootstrap.json"));
	}

	@Test
	void internalChecksAgreeForAlreadyCanonicalPaths() {
		for (String path : List.of("mods/main.jar", "mods/MAIN.JAR", "mods/nested/main.jar", "mods/notes.txt", "config/main.json", "Mods/main.jar", "automodpack/state.json", "saves/world.dat", "options.txt",
				"mods/automodpack-generated.jar", "automodpack-bootstrap.json")) {
			LogicalPath.requireCanonical(path);
			assertEquals(ModpackPathPolicy.isActiveMod(path), ModpackPathPolicy.isActiveCanonicalMod(path));
			assertEquals(ModpackPathPolicy.isValidPublishedPath(path), ModpackPathPolicy.isValidCanonicalPublishedPath(path));
		}
		assertEquals(LogicalPath.normalize("mods/automodpack-generated.jar"), ModpackPathPolicy.generatedBundlePath());
	}

	@Test
	void publicRawInputEntryPointsStillRejectNonCanonicalPaths() {
		for (String path : List.of("/mods/main.jar", "mods/../config/main.jar", "mods//main.jar", "mods/./main.jar", "mods\\main.jar", "../mods/main.jar", "")) {
			assertFalse(ModpackPathPolicy.isActiveMod(path));
			assertFalse(ModpackPathPolicy.isValidPublishedPath(path));
		}
		assertFalse(ModpackPathPolicy.isActiveMod(null));
		assertFalse(ModpackPathPolicy.isValidPublishedPath(null));
	}

	@Test
	void resolvesCanonicalPathWithinRoot() {
		assertEquals(Path.of("root/mods/example.jar"), LogicalPath.resolve(Path.of("root"), "mods/example.jar"));
	}

	@Test
	void rejectsTraversalAndNonCanonicalPaths() {
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "../outside"));
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "/mods/example.jar"));
		assertThrows(IllegalArgumentException.class, () -> LogicalPath.resolve(Path.of("root"), "mods/../example.jar"));
	}

	@Test
	void drivePrefixAcceptanceMatchesTheOldRegex() {
		String[] inputs = {null, "", "C", "C:", "C:/x", "c:/x", "z:/x", "1:/x", ":/x", "C:x", "/x", "//C:/x", "a\\b", "Ä:/x", "cc:/x", "cC:/x", "mods/x.jar", "a:/b/../c", "..\\x", "x/..",
				"C:/x\\y"};
		for (String input : inputs) assertSameNormalization(input);
	}

	@Test
	void platformLookupFollowsJarsAndPackTrees() {
		assertTrue(ModpackContentType.needsPlatformLookup("mods/a.jar"));
		assertTrue(ModpackContentType.needsPlatformLookup("shaderpacks/x.zip"));
		assertTrue(ModpackContentType.needsPlatformLookup("resourcepacks/x.zip"));
		assertTrue(ModpackContentType.needsPlatformLookup("mods/mezz_config-standalone.jar"));
		assertTrue(ModpackContentType.needsPlatformLookup("config/lib.JAR"));
		assertFalse(ModpackContentType.needsPlatformLookup("config/settings.json"));
		assertFalse(ModpackContentType.needsPlatformLookup("options.txt"));
	}

	@Test
	void kindForPathUsesTheLogicalTree() {
		assertEquals(ModpackContentType.MOD, ModpackContentType.kindForPath("mods/a.jar"));
		assertEquals(ModpackContentType.SHADER, ModpackContentType.kindForPath("shaderpacks/x.zip"));
		assertEquals(ModpackContentType.RESOURCEPACK, ModpackContentType.kindForPath("resourcepacks/x.zip"));
		assertEquals(ModpackContentType.CONFIG, ModpackContentType.kindForPath("config/settings.json"));
		assertEquals(ModpackContentType.OTHER, ModpackContentType.kindForPath("kubejs/script.js"));
	}

	private static void assertSameNormalization(String input) {
		try {
			assertEquals(oldNormalize(input), LogicalPath.normalize(input), String.valueOf(input));
		} catch (RuntimeException expected) {
			assertThrows(expected.getClass(), () -> LogicalPath.normalize(input), String.valueOf(input));
		}
	}

	/** The normalize as it was before the drive-prefix regex was hoisted, kept as the acceptance oracle. */
	private static String oldNormalize(String path) {
		if (path == null || path.indexOf('\0') >= 0) throw new IllegalArgumentException("Invalid logical path");
		String normalized = path.replace('\\', '/');
		while (normalized.startsWith("/")) normalized = normalized.substring(1);
		if (normalized.matches("^[A-Za-z]:.*")) throw new IllegalArgumentException("Unsafe logical path: " + path);
		Path value = Path.of(normalized).normalize();
		if (value.isAbsolute() || normalized.isBlank() || value.startsWith("..")) throw new IllegalArgumentException("Unsafe logical path: " + path);
		return value.toString().replace('\\', '/');
	}
}
