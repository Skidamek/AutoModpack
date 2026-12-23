package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.DosFileAttributeView;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Managed-root confinement, symlink and junction refusal, invalidation, and deletion. */

class FileTreesTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void linkedDirectoriesAndLeavesAreRefusedWhileAProvenDirectoryStaysProven() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("object"), "outside");
		Files.createSymbolicLink(root.resolve("config"), outside);
		IOException linked = assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(root).resolve("config/object", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("config"), linked.getMessage());
		Path leafRoot = Files.createDirectories(temporaryDirectory.resolve("managed-leaf"));
		Path config = Files.createDirectories(leafRoot.resolve("config"));
		Files.writeString(config.resolve("first.toml"), "first");
		FileTrees.Confinement pass = FileTrees.Confinement.under(leafRoot);
		assertEquals(config.resolve("first.toml"), pass.resolve("config/first.toml", "Transaction target"));
		Path elsewhere = Files.writeString(temporaryDirectory.resolve("elsewhere.toml"), "elsewhere");
		Files.createSymbolicLink(config.resolve("second.toml"), elsewhere);
		IOException leaf = assertThrows(
				IOException.class, () -> pass.resolve("config/second.toml", "Transaction target"));
		assertEquals(
				"Transaction target contains a symbolic link: " + config.resolve("second.toml"), leaf.getMessage());
		Path freshRoot = Files.createDirectories(temporaryDirectory.resolve("fresh-managed"));
		Path freshConfig = Files.createDirectories(freshRoot.resolve("config"));
		Files.writeString(freshConfig.resolve("first.toml"), "first");
		assertEquals(
				freshConfig.resolve("first.toml"),
				FileTrees.Confinement.under(freshRoot).resolve("config/first.toml", "Transaction target"));
		Path moved = temporaryDirectory.resolve("moved-config");
		Files.move(freshConfig, moved);
		Path freshOutside = Files.createDirectories(temporaryDirectory.resolve("fresh-outside"));
		Files.writeString(freshOutside.resolve("first.toml"), "outside");
		Files.createSymbolicLink(freshConfig, freshOutside);
		IOException fresh = assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(freshRoot).resolve("config/second.toml", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + freshConfig, fresh.getMessage());
	}

	@Test
	void invalidationRefusesASwappedDirectoryButKeepsAProvenSibling() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path config = Files.createDirectories(root.resolve("config"));
		Path mods = Files.createDirectories(root.resolve("mods"));
		Path removed = Files.writeString(config.resolve("removed.toml"), "removed");
		FileTrees.Confinement execution = FileTrees.Confinement.under(root);
		assertEquals(mods.resolve("kept.jar"), execution.resolve("mods/kept.jar", "Operation target"));
		assertEquals(config.resolve("next.toml"), execution.resolve("config/next.toml", "Operation target"));
		Path moved = temporaryDirectory.resolve("moved-config");
		Files.move(config, moved);
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.createSymbolicLink(config, outside);
		execution.invalidate(removed);
		IOException refused = assertThrows(
				IOException.class, () -> execution.resolve("config/next.toml", "Operation target"));
		assertEquals("Operation target contains a symbolic link: " + config, refused.getMessage());
		assertEquals(
				mods.resolve("kept.jar"), execution.resolve("mods/kept.jar", "Operation target"),
				"invalidating one subtree must not throw a sibling's proof away");
	}

	@Test
	void relativePathCannotEscapeAndReadOnlyManagedFilesStillDelete() throws IOException {
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		IOException refused = assertThrows(
				IOException.class, () -> FileTrees.Confinement.under(root).resolve("../outside", "Transaction target"));
		assertEquals(
				"Transaction target escapes its root: " + root.resolve("../outside").normalize(), refused.getMessage());
		Path deleteRoot = Files.createDirectories(temporaryDirectory.resolve("delete-managed"));
		Path file = Files.writeString(deleteRoot.resolve("object"), "immutable");
		DosFileAttributeView dos = Files.getFileAttributeView(file, DosFileAttributeView.class);
		assumeTrue(dos != null, "requires a DOS read-only attribute view");
		dos.setReadOnly(true);
		try {
			FileTrees.delete(deleteRoot);
		} finally {
			if (Files.exists(file)) {
				dos.setReadOnly(false);
				Files.deleteIfExists(file);
			}
			Files.deleteIfExists(deleteRoot);
		}
		assertFalse(Files.exists(deleteRoot));
	}

	@Test
	void aPlayerConfiguredRootMayRedirectButItsDescendantsMayNot() throws IOException {
		Path real = Files.createDirectories(temporaryDirectory.resolve("real-game"));
		Path root = temporaryDirectory.resolve("linked-game");
		try {
			Files.createSymbolicLink(root, real);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		FileTrees.Confinement trusted = FileTrees.Confinement
				.under(root, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of());
		assertEquals(root.resolve("mods/alpha.jar"), trusted.resolve("mods/alpha.jar", "Transaction target"));
		assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(root).resolve("mods/alpha.jar", "Transaction target"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("secret.txt"), "outside");
		Files.createSymbolicLink(real.resolve("escape"), outside);
		IOException refused = assertThrows(
				IOException.class, () -> trusted.resolve("escape/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("escape"), refused.getMessage());
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocatedMods = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		try {
			Files.createSymbolicLink(game.resolve("mods"), relocatedMods);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		FileTrees.Confinement relocated = FileTrees.Confinement
				.under(game, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of(game.resolve("mods")));
		assertEquals(game.resolve("mods/alpha.jar"), relocated.resolve("mods/alpha.jar", "Pack path"));
		assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(game, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of())
						.resolve("mods/alpha.jar", "Pack path"));
		Path gameOutside = Files.createDirectories(temporaryDirectory.resolve("game-outside"));
		Files.writeString(gameOutside.resolve("nested.jar"), "outside");
		Files.createSymbolicLink(relocatedMods.resolve("nested"), gameOutside);
		IOException inner = assertThrows(
				IOException.class, () -> relocated.resolve("mods/nested/nested.jar", "Pack path"));
		assertEquals("Pack path contains a symbolic link: " + game.resolve("mods/nested"), inner.getMessage());
	}

	@Test
	void pruningEmptyAncestorsStopsAtARedirectedAncestor() throws IOException {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		Path relocatedMods = Files.createDirectories(temporaryDirectory.resolve("relocated-mods"));
		Path mods = game.resolve("mods");
		try {
			Files.createSymbolicLink(mods, relocatedMods);
		} catch (IOException | UnsupportedOperationException e) {
			assumeTrue(false, "symbolic links are not available here: " + e.getMessage());
		}
		Path dropped = Files.writeString(mods.resolve("generated.jar"), "generated", StandardCharsets.UTF_8);
		assertTrue(Files.deleteIfExists(dropped));

		assertDoesNotThrow(() -> FileTrees.pruneEmptyAncestors(dropped, game));

		assertTrue(Files.isSymbolicLink(mods), "empty-directory cleanup must keep the player's mods redirect");
		assertTrue(Files.isDirectory(relocatedMods), "empty-directory cleanup must keep the redirect target");
	}

	@Test
	void junctionPlayerRootIsTrustedButInnerJunctionIsRefused() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path real = Files.createDirectories(temporaryDirectory.resolve("real-game"));
		Path root = temporaryDirectory.resolve("linked-game");
		assertEquals(0, TestDataRoot.mklinkJunction(root, real), "mklink /J should succeed without elevation");
		FileTrees.requirePlayerDirectory(root, "Game directory");
		FileTrees.Confinement trusted = FileTrees.Confinement
				.under(root, FileTrees.RootTrust.PLAYER_CONFIGURED, Set.of());
		assertEquals(root.resolve("mods/alpha.jar"), trusted.resolve("mods/alpha.jar", "Transaction target"));
		assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(root).resolve("mods/alpha.jar", "Transaction target"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Files.writeString(outside.resolve("secret.txt"), "outside");
		Path escape = real.resolve("escape");
		assertEquals(0, TestDataRoot.mklinkJunction(escape, outside), "mklink /J should succeed without elevation");
		IOException refused = assertThrows(
				IOException.class, () -> trusted.resolve("escape/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + root.resolve("escape"), refused.getMessage());
	}

	@Test
	void junctionInsideManagedRootIsRefusedAndDeletingItKeepsTheTarget() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path root = Files.createDirectories(temporaryDirectory.resolve("managed"));
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path kept = Files.writeString(outside.resolve("kept.txt"), "must survive");
		Path junction = root.resolve("linked");
		assertEquals(0, TestDataRoot.mklinkJunction(junction, outside), "mklink /J should succeed without elevation");
		assertFalse(
				Files.isSymbolicLink(junction),
				"the defect this guards: Java does not call a junction a symbolic link");
		assertTrue(Files.isDirectory(junction, LinkOption.NOFOLLOW_LINKS));
		IOException refused = assertThrows(
				IOException.class,
				() -> FileTrees.Confinement.under(root).resolve("linked/secret.txt", "Transaction target"));
		assertEquals("Transaction target contains a symbolic link: " + junction, refused.getMessage());
		FileTrees.delete(root);
		assertFalse(Files.exists(root));
		assertTrue(
				Files.exists(kept),
				"deleting the managed tree must remove the junction entry, not its target's contents");
	}

	/** The scanner's workers all ask for the staging directory at once, and none of them may take the others' for a link. */
	@Test
	void threadsCreatingOneManagedDirectoryAllGetIt() throws Exception {
		int threads = 8;
		ExecutorService workers = Executors.newFixedThreadPool(threads);
		try {
			CyclicBarrier together = new CyclicBarrier(threads);
			for (int round = 0; round < 200; round++) {
				Path directory = temporaryDirectory.resolve("staging-" + round);
				Callable<Void> create = () -> {
					together.await();
					FileTrees.createManagedDirectory(directory, "staging directory");
					return null;
				};
				for (Future<Void> created : workers.invokeAll(Collections.nCopies(threads, create))) created.get();
			}
		} finally {
			workers.shutdownNow();
		}
	}

	@Test
	void withoutTheNativeAJunctionStillReadsAsARedirect() throws Exception {
		assumeTrue(
				PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS,
				"junctions are a Windows reparse-point feature");
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path plain = Files.createDirectories(temporaryDirectory.resolve("plain"));
		Path junction = temporaryDirectory.resolve("linked");
		assertEquals(0, TestDataRoot.mklinkJunction(junction, outside), "mklink /J should succeed without elevation");
		// splitSnapshot is the path taken when the DLL cannot load (ARM64, a blocked temp folder, a stale build).
		assertTrue(FileCache.splitSnapshot(junction).isRedirectingLink(), "an untagged junction must fail closed");
		assertFalse(FileCache.splitSnapshot(plain).isRedirectingLink(), "a plain directory is not a redirect");
	}
}
