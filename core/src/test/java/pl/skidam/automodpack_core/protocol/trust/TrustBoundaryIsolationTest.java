package pl.skidam.automodpack_core.protocol.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.protocol.Trust;

/**
 * The boundary may resolve only the JDK, its own package and the shaded libraries. A game, loader or mod class in its
 * constant pool would put the game's class loading back on the trust path, which is what the boundary exists to stop.
 * The scan reads class files as bytes and looks for package names the constant pool stores verbatim.
 */
class TrustBoundaryIsolationTest {
	private static final String OWN = "pl/skidam/automodpack_core/protocol/trust/";
	private static final String OWN_DOTTED = "pl.skidam.automodpack_core.protocol.trust.";
	private static final String MOD_PREFIX = "pl/skidam/";
	private static final List<String> FORBIDDEN = List.of(
			"net/minecraft", "net/fabricmc", "cpw/mods", "net/neoforged", "net/minecraftforge", "com/google/gson",
			"org/slf4j", "org/apache/logging", "amp_libs", "org/bouncycastle");

	@Test
	void nothingOutsideTheBoundaryReferencesItsInternalClasses() throws Exception {
		Path root = classesRoot();
		Path boundary = root.resolve(Path.of("protocol", "trust"));
		List<String> violations = new ArrayList<>();
		try (var walk = Files.walk(root)) {
			for (Path file : walk.filter(path -> path.toString().endsWith(".class") && !path.startsWith(boundary))
					.toList()) {
				// Trust is the one door: it names the boundary class to load it, and every other reference is a leak.
				if (file.getFileName().toString().equals("Trust.class")) continue;
				String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
				if (text.contains(OWN) || text.contains(OWN_DOTTED)) {
					violations.add(file.getFileName() + " references " + OWN);
				}
			}
		}
		assertTrue(violations.isEmpty(), String.join("\n", violations));
	}

	@Test
	void theVerdictNumbersMeanTheSameThingOnBothSidesOfTheBoundary() {
		// The two sides cannot share a type, so the four ints are a wire format: a renumber on either side would
		// silently turn a revocation into a good verdict.
		assertEquals(CrlVerdict.UNUSABLE, Trust.UNUSABLE);
		assertEquals(CrlVerdict.GOOD, Trust.GOOD);
		assertEquals(CrlVerdict.REVOKED, Trust.REVOKED);
		assertEquals(CrlVerdict.UNKNOWN, Trust.UNKNOWN);
	}

	@Test
	void everyBoundaryClassResolvesOnlyTheJdkItsOwnPackageAndShadedLibraries() throws Exception {
		Path classes = classesRoot().resolve(Path.of("protocol", "trust"));
		List<Path> files;
		try (var entries = Files.list(classes)) {
			files = entries.filter(path -> path.getFileName().toString().endsWith(".class")).toList();
		}
		assertFalse(files.isEmpty(), "no boundary classes under " + classes);
		List<String> violations = new ArrayList<>();
		for (Path file : files) {
			String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
			for (String forbidden : FORBIDDEN) {
				if (text.contains(forbidden)) violations.add(file.getFileName() + " references " + forbidden);
			}
			for (int at = text.indexOf(MOD_PREFIX); at >= 0; at = text.indexOf(MOD_PREFIX, at + 1)) {
				if (!text.startsWith(OWN, at)) {
					violations.add(
							file.getFileName() + " references " + text.substring(at, Math.min(text.length(), at + 80)));
				}
			}
		}
		assertTrue(violations.isEmpty(), String.join("\n", violations));
	}

	private static Path classesRoot() throws Exception {
		return Path.of(TrustBoundary.class.getProtectionDomain().getCodeSource().getLocation().toURI())
				.resolve(Path.of("pl", "skidam", "automodpack_core"));
	}
}
