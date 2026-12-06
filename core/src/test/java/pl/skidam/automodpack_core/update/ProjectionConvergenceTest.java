package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static pl.skidam.automodpack_core.update.ProjectionTestFixtures.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.client.BootRecovery;
import pl.skidam.automodpack_core.config.ClientConfigJsons;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** The whole-tree convergence: every crash is refused or restored, removals precede installs, and litter is no work. */
class ProjectionConvergenceTest {
	@TempDir
	Path temporaryDirectory;

	private static final class Crash extends Error {}

	private static final Map<String, String> OLD = Map.of(
			"mods/alpha-1.0.jar", "alpha one",
			"mods/beta.jar", "beta",
			"config/alpha.toml", "a = 1",
			"resourcepacks/pack/assets/x.json", "{}",
			"shaderpacks/shader.zip", "shader dir parent");

	private static final Map<String, String> NEW = Map.of(
			"mods/alpha-1.1.jar", "alpha two",
			"mods/Beta.jar", "beta",
			"config/alpha.toml", "a = 2",
			"resourcepacks/pack", "now a zip",
			"shaderpacks/shader.zip/inner.txt", "now a directory");

	private ClientStorage storage() throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory);
	}

	private ClientStorage storage(String name) throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory.resolve(name));
	}

	// ---- convergence ----

	@Test
	void convergesOntoTheWholeTargetAndASecondRunWritesNothing() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			assertEquals(OLD, tree(storage));
			ProjectionConvergence.Result result = converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE);
			assertTrue(result.changed());
			assertTrue(result.converged());
			assertEquals(NEW, tree(storage));
			assertTrue(ProjectionMarker.read(storage).dirty());
			ProjectionMarker.settled(storage, "next");
			String settled = ProjectionMarker.read(storage).treeDigest();
			assertEquals(ProjectionMarker.digest(rows(storage, NEW)), settled);
			ProjectionConvergence.Result again = converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE);
			assertFalse(again.changed());
			assertEquals(settled, ProjectionMarker.read(storage).treeDigest());
		}
	}

	@TestFactory
	Stream<DynamicTest> aCrashBeforeAnyWriteIsRefusedThenEitherRestoredOrFinished() throws Exception {
		int writes;
		ClientStorage probe = storage("count");
		try (FileCache cache = FileCache.open(probe.fileCacheFile())) {
			settle(probe, cache, OLD);
			writes = countWrites(probe, cache);
		}
		return IntStream.range(0, writes).mapToObj(crashAt -> dynamicTest("crash at write " + crashAt, () -> crashBeforeWriteAndFinish(crashAt, writes)));
	}

	private void crashBeforeWriteAndFinish(int crashAt, int writes) throws Exception {
		ClientStorage storage = storage("crash-" + crashAt);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			assertEquals(writes, countWrites(storage, cache), "the write plan drifted between two identical instances");
			int[] seen = {0};
			assertThrows(Crash.class, () -> converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				@Override
				public void beforeWrite(Path target) {
					if (seen[0]++ == crashAt) throw new Crash();
				}
			}));
			assertTrue(ProjectionMarker.read(storage).dirty());
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.forget(storage.gameDirectory());
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(OLD, tree(storage));
			assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			seen[0] = 0;
			assertThrows(Crash.class, () -> converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				@Override
				public void beforeWrite(Path target) {
					if (seen[0]++ == crashAt) throw new Crash();
				}
			}));
			assertTrue(converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE).converged());
			assertEquals(NEW, tree(storage));
			assertEquals(rows(storage, OLD), sorted(ProjectionMarker.read(storage).fallback()));
		}
	}

	@Test
	void everyRemovalPrecedesEveryInstall() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			List<String> order = new ArrayList<>();
			converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				@Override
				public void beforeWrite(Path target) {
					order.add((Files.exists(target, LinkOption.NOFOLLOW_LINKS) ? "-" : "+") + storage.activeDirectory().relativize(target).toString().replace('\\', '/'));
				}
			});
			assertTrue(order.indexOf("-mods/alpha-1.0.jar") < order.indexOf("+mods/alpha-1.1.jar"), String.valueOf(order));
			int lastRemoval = 0;
			for (int i = 0; i < order.size(); i++) if (order.get(i).startsWith("-")) lastRemoval = i;
			for (int i = 0; i < lastRemoval; i++) assertTrue(order.get(i).startsWith("-"), "an install before a removal: " + order);
		}
	}

	@Test
	void aCaseOnlyRenameEndsWithTheExactNewName() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/Sodium.jar", "s", "Config/x.toml", "x"));
			converge(storage, cache, Map.of("mods/sodium.jar", "s", "config/x.toml", "x"), ProjectionConvergence.Writes.NONE);
			assertEquals(List.of("sodium.jar"), names(storage.activePath("mods")));
			assertEquals(List.of("config", "mods"), names(storage.activeDirectory()));
			assertEquals(Map.of("mods/sodium.jar", "s", "config/x.toml", "x"), tree(storage));
		}
	}

	@Test
	void aHeldPathStaysOwedWhileTheRestLands() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Path held = storage.activePath("mods/alpha-1.0.jar");
			ProjectionConvergence.Result result = converge(storage, cache, NEW, holding(path -> path.equals(held)));
			assertFalse(result.converged());
			assertEquals(List.of(held), result.held().stream().map(ProjectionConvergence.Held::path).toList());
			assertTrue(Files.exists(held));
			assertEquals("alpha two", Files.readString(storage.activePath("mods/alpha-1.1.jar")));
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(OLD, tree(storage));
		}
	}

	@Test
	void aHeldPathInsideADirectoryTheTargetReplacesKeepsTheReplacementOwed() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Path held = storage.activePath("resourcepacks/pack/assets/x.json");
			ProjectionConvergence.Result result = converge(storage, cache, NEW, holding(path -> path.equals(held)));
			assertEquals(List.of(held, storage.activePath("resourcepacks/pack")), result.held().stream().map(ProjectionConvergence.Held::path).toList());
			assertTrue(converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE).converged());
			assertEquals(NEW, tree(storage));
		}
	}

	@Test
	void theFallbackKeepsBytesNoObjectHeld() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Files.writeString(storage.activePath("mods/dropped.jar"), "players own", StandardCharsets.UTF_8);
			converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE);
			assertFalse(Files.exists(storage.activePath("mods/dropped.jar")));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals("players own", Files.readString(storage.activePath("mods/dropped.jar")));
		}
	}

	@Test
	void aFirstInstallFallsBackToNoProjection() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertThrows(Crash.class, () -> converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				int seen;

				@Override
				public void beforeWrite(Path target) {
					if (seen++ == 2) throw new Crash();
				}
			}));
			assertTrue(Files.isDirectory(storage.activeDirectory()));
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertFalse(Files.exists(storage.activeDirectory()));
			assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		}
	}

	@Test
	void collectionRetainsTheFallback() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE);
		}
		ClientObjectStore.pruneUnreachableObjects(storage);
		for (ProjectionMarker.Row row : ProjectionMarker.read(storage).fallback()) assertTrue(Files.isRegularFile(storage.objectFile(row.sha1())), row.path());
	}

	@Test
	void aSymbolicLinkIsRemovedAndNeverRestored() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Path outside = Files.writeString(temporaryDirectory.resolve("outside.jar"), "outside");
			try {
				Files.createSymbolicLink(storage.activePath("mods/link.jar"), outside);
			} catch (UnsupportedOperationException | IOException e) {
				Assumptions.assumeTrue(false, "symbolic links are unavailable: " + e);
				return;
			}
			converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE);
			assertFalse(Files.exists(storage.activePath("mods/link.jar"), LinkOption.NOFOLLOW_LINKS));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(OLD, tree(storage));
			assertEquals("outside", Files.readString(outside));
		}
	}

	@Test
	void bootRecoveryRestoresAConvergingProjectionNoJournalOwns() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			assertThrows(Crash.class, () -> converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				int seen;

				@Override
				public void beforeWrite(Path target) {
					if (seen++ == 3) throw new Crash();
				}
			}));
		}
		assertFalse(Files.exists(storage.transactionFile()));
		new BootRecovery(storage, TestEnvironment.noopLoader()).recover();
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertEquals(OLD, tree(storage));
	}

	@Test
	void operatingSystemLitterIsNoWorkAndNeverHeld() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			for (String junk : List.of("mods/.DS_Store", "mods/Thumbs.db", "config/desktop.ini", "mods/._alpha-1.0.jar", "mods/.nfs000000001234", "litter/.DS_Store"))
				Files.createDirectories(storage.activePath(junk).getParent());
			for (String junk : List.of("mods/.DS_Store", "mods/Thumbs.db", "config/desktop.ini", "mods/._alpha-1.0.jar", "mods/.nfs000000001234", "litter/.DS_Store"))
				Files.writeString(storage.activePath(junk), "litter", StandardCharsets.UTF_8);
			Files.createDirectories(storage.activePath("empty/nested"));
			assertFalse(converge(storage, cache, OLD, ProjectionConvergence.Writes.NONE).changed());
			Path held = storage.activePath("mods/Thumbs.db");
			ProjectionConvergence.Result result = converge(storage, cache, NEW, holding(path -> path.equals(held)));
			assertTrue(result.converged(), "litter is never owed: " + result.held());
			assertFalse(Files.exists(storage.activePath("mods/.DS_Store")));
			assertFalse(Files.exists(storage.activePath("litter")));
			assertFalse(Files.exists(storage.activePath("empty")));
			assertTrue(ProjectionMarker.read(storage).fallback().stream().noneMatch(row -> ProjectionJunk.isJunk(row.path())));
		}
	}

	@Test
	void litterTheViewDoesNotReport() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Files.writeString(storage.activePath("mods/.DS_Store"), "litter", StandardCharsets.UTF_8);
			ClientGenerationDiff.Result observed = ClientGenerationDiff.read(storage,
					new ClientGenerationDiff.Request(null, new ClientConfigJsons.ClientConfigFieldsV3(), ClientGenerationDiff.Scope.REMOVAL), cache, null, request -> {});
			assertNull(observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/.DS_Store")));
			assertNotNull(observed.files().get(new UpdatePlan.FileKey(Root.PROJECTION, "mods/beta.jar")));
		}
	}

	@Test
	void aVerifiedCopyWithItsRecordIsConverged() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			Path jar = storage.activePath("mods/beta.jar");
			Path copy = temporaryDirectory.resolve("copy.jar");
			Files.copy(jar, copy);
			ImmutableFiles.deleteIfExists(jar);
			Files.move(copy, jar);
			assertFalse(FileIntegrity.sameInode(jar, storage.objectFile(rows(storage, Map.of("mods/beta.jar", "beta")).get(0).sha1())));
			cache.overwriteCache(jar, rows(storage, Map.of("mods/beta.jar", "beta")).get(0).sha1());
			assertFalse(converge(storage, cache, OLD, ProjectionConvergence.Writes.NONE).changed());
		}
	}

	@Test
	void aJunctionInsideTheActiveProjectionIsRefusedAndItsTargetUntouched() throws Exception {
		Assumptions.assumeTrue(PlatformUtils.operatingSystem() == PlatformUtils.OperatingSystem.WINDOWS, "junctions are a Windows reparse-point feature");
		ClientStorage storage = storage();
		Path outside = Files.createDirectories(temporaryDirectory.resolve("outside"));
		Path kept = Files.writeString(outside.resolve("keep.txt"), "keep", StandardCharsets.UTF_8);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			assertEquals(0, mklinkJunction(storage.activeDirectory().resolve("escape"), outside));
			assertThrows(IOException.class, () -> converge(storage, cache, NEW, ProjectionConvergence.Writes.NONE));
			assertEquals("keep", Files.readString(kept, StandardCharsets.UTF_8));
			assertEquals("alpha one", Files.readString(storage.activePath("mods/alpha-1.0.jar")));
			assertFalse(Files.exists(storage.activePath("mods/alpha-1.1.jar")));
		}
	}

	@Test
	void aGenerationCommittedSinceTheMarkIsWhatARestoreKeeps() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, OLD);
			assertThrows(Crash.class, () -> converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
				int seen;

				@Override
				public void beforeWrite(Path target) {
					if (seen++ == 2) throw new Crash();
				}
			}));
		}
		byte[] bytes = "committed".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/committed.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(target.document(), target.selection().intent());
		PublicationSweep.sweepUnpinnedDirectories(storage);
		assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
		assertFalse(ProjectionMarker.owed(storage));
	}

	@Test
	void twoIdenticalInstancesPerformTheSameWrites() throws Exception {
		ClientStorage first = storage("first");
		ClientStorage second = storage("second");
		try (FileCache firstCache = FileCache.open(first.fileCacheFile()); FileCache secondCache = FileCache.open(second.fileCacheFile())) {
			settle(first, firstCache, OLD);
			settle(second, secondCache, OLD);
			assertEquals(countWrites(first, firstCache), countWrites(second, secondCache));
		}
	}

	private int countWrites(ClientStorage storage, FileCache cache) throws Exception {
		int[] seen = {0};
		ProjectionConvergence.Result result = converge(storage, cache, NEW, new ProjectionConvergence.Writes() {
			@Override
			public void beforeWrite(Path target) {
				seen[0]++;
			}
		});
		assertTrue(result.converged());
		assertEquals(NEW, tree(storage));
		assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
		assertEquals(OLD, tree(storage));
		return seen[0];
	}

	// ---- helpers ----

	private static List<ProjectionMarker.Row> sorted(List<ProjectionMarker.Row> rows) {
		return rows.stream().sorted(Comparator.comparing(ProjectionMarker.Row::path)).toList();
	}

	private static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}
}
