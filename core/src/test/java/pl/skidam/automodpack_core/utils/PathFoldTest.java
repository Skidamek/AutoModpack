package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.PathFold;

/** Case and Unicode folding of paths and the name identity it deliberately does not claim. */

class PathFoldTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void anInsensitiveFoldJoinsCaseNormalizationAndNtfsSpellings() {
		assertEquals(PathFold.key("config/Caf\u00e9.toml"), PathFold.key("CONFIG/cafe\u0301.TOML"));
		assertEquals(PathFold.key("config/\u03c3.txt"), PathFold.key("config/\u03c2.txt"));
		assertEquals(PathFold.key("config/\u0131.txt"), PathFold.key("config/i.txt"));
		assertEquals(PathFold.key("config/stra\u00dfe.txt"), PathFold.key("config/strasse.txt"));
		assertEquals(PathFold.key("config/\ufb01le.txt"), PathFold.key("config/file.txt"));
		assertEquals(
				PathFold.key("config/\u039F\u0394\u039F\u03A3/a.toml"),
				PathFold.key("config/\u03BF\u03B4\u03BF\u03C3/a.toml"));
		assertEquals(PathFold.key("config/stra\u00DFe.toml"), PathFold.key("config/STRA\u1E9EE.toml"));
	}

	@Test
	void onlyTheFilesystemJoinsTwoSpellingsAndHardlinksStayTwoNames() throws Exception {
		Files.writeString(temporaryDirectory.resolve("named"), "a");
		boolean folds = Files.exists(temporaryDirectory.resolve("NAMED"));
		assertTrue(PathFold.sameFile(temporaryDirectory, "named", "named"));
		assertEquals(folds, PathFold.sameFile(temporaryDirectory, "named", "NAMED"));
		assertFalse(PathFold.sameFile(temporaryDirectory, "named", "missing"));
		Files.writeString(temporaryDirectory.resolve("Dup"), "x");
		assumeFalse(Files.exists(temporaryDirectory.resolve("dup")), "needs a case-sensitive filesystem");
		Files.createLink(temporaryDirectory.resolve("dup"), temporaryDirectory.resolve("Dup"));
		assertTrue(Files.isSameFile(temporaryDirectory.resolve("Dup"), temporaryDirectory.resolve("dup")));
		assertFalse(
				PathFold.sameFile(temporaryDirectory, "Dup", "dup"),
				"two entries of one object are two names, as a pack's equal-byte projection rows are");
	}
}
