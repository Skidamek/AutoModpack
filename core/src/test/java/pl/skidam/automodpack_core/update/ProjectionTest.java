package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static pl.skidam.automodpack_core.update.ProjectionTestFixtures.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.StorageJsons;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.ImmutableFiles;
import pl.skidam.automodpack_core.utils.PlatformUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The projection as one whole-tree convergence and one marker document: every crash is refused or restored, a fallback
 * names bytes the store holds, and the loader gates decide once from one recorded tree.
 */
class ProjectionTest {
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

	// ---- repair, fallback acquisition, and the loader gates ----

	private static final Map<String, String> REPAIR_OLD = Map.of("mods/alpha-1.0.jar", "alpha one", "mods/beta.jar", "beta", "config/alpha.toml", "a = 1");
	private static final Map<String, String> REPAIR_NEW = Map.of("mods/alpha-1.1.jar", "alpha two", "mods/beta.jar", "beta", "config/alpha.toml", "a = 2");

	@Test
	void aHintedFallbackRowWhoseObjectIsGoneIsAcquiredFirst() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			String hash = replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");
			converge(storage, cache, REPAIR_NEW, Map.of("mods/alpha-1.0.jar", hash), ProjectionConvergence.Writes.NONE);
			assertTrue(ProjectionMarker.read(storage).fallback().stream().anyMatch(row -> row.sha1().equals(hash)));
			assertTrue(FileIntegrity.matches(storage.objectFile(hash), "alpha one".length(), hash));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(REPAIR_OLD, tree(storage));
		}
	}

	@Test
	void anUnhintedFallbackAcquiresTheBytes() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			replaceWithARecordedCopyAndDropTheObject(storage, cache, "mods/alpha-1.0.jar", "alpha one");
			converge(storage, cache, REPAIR_NEW, Map.of(), ProjectionConvergence.Writes.NONE);
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(REPAIR_OLD, tree(storage));
		}
	}

	@Test
	void aFallbackTheStoreCannotCompleteRestoresTheCommittedGeneration() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			dropObject(storage, rows(storage, Map.of("mods/alpha-1.0.jar", "alpha one")).get(0).sha1());
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionMarker.read(storage).dirty());
			assertEquals(Map.of(storage.recoveredDirectory().relativize(RecoveredFiles.path(storage, "mods/players.jar", HashUtils.sha1("player added".getBytes(StandardCharsets.UTF_8)))).toString()
					.replace('\\', '/'), "player added"), repairBackups(storage));
		}
	}

	@Test
	void aPhysicalReadFailureIsNeverRepaired() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/alpha-1.0.jar", "alpha one"));
			Files.writeString(storage.activePath("mods/dropped.jar"), "players own", StandardCharsets.UTF_8);
			Path held = storage.activePath("mods/alpha-1.0.jar");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(ProjectionMarker.read(storage).fallback().stream().anyMatch(row -> row.path().equals("mods/dropped.jar")));
			Map<String, String> mixed = tree(storage);
			Path state = storage.runtimeFile();
			Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
			try {
				Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");
				IOException physical = assertThrows(IOException.class, () -> ProjectionMarker.owed(storage));
				assertFalse(physical instanceof ProjectionMarker.UnreadableException);
				assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
				assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
				assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).refusedByState());
				IOException writer = assertThrows(IOException.class, () -> new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
				assertFalse(writer instanceof ProjectionMarker.UnreadableException);
				PublicationSweep.sweepUnpinnedDirectories(storage);
				assertEquals(mixed, tree(storage));
				assertEquals(List.of(), asides(storage));
			} finally {
				Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
			}
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(Map.of("mods/alpha-1.0.jar", "alpha one", "mods/dropped.jar", "players own"), tree(storage));
		}
	}

	@Test
	void aStateMissingBesideItsTemporaryReadsUnreadable() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path state = storage.runtimeFile();
			Path temporary = state.resolveSibling("." + state.getFileName() + "." + UUID.randomUUID() + ".tmp");
			Files.move(state, temporary);
			assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertTrue(ProjectionMarker.owed(storage));
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertEquals(REPAIR_OLD, tree(storage));
			assertFalse(ProjectionMarker.owed(storage));
			assertFalse(Files.exists(temporary));
		}
	}

	@Test
	void anUnreadableStateWithoutAJournalSettlesAndLeavesTheProjectionAlone() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		assertTrue(ProjectionMarker.owed(storage));
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		PublicationSweep.sweepUnpinnedDirectories(storage);
		assertEquals(Map.of("mods/committed.jar", "committed", "mods/players.jar", "player added"), tree(storage));
		assertFalse(ProjectionMarker.owed(storage));
		assertEquals(0, repairBackups(storage).size());
		assertEquals(1, asides(storage).size());
	}

	@Test
	void anUnreadableStateWithAJournalRollsForward() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertEquals(ProjectionMarker.Fallback.COMMITTED, ProjectionMarker.read(storage).fallbackSource());
			assertTrue(converge(storage, cache, REPAIR_NEW, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionMarker.settled(storage, "tx");
			assertEquals(REPAIR_NEW, tree(storage));
			assertEquals(ProjectionMarker.digest(rows(storage, REPAIR_NEW)), ProjectionMarker.read(storage).treeDigest());
		}
	}

	@Test
	void anAbandonedRepairRestoresTheCommittedGenerationKeepingUnknownFiles() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			ImmutableFiles.deleteIfExists(storage.activePath("mods/beta.jar"));
			Files.writeString(storage.activePath("mods/beta.jar"), "player patched", StandardCharsets.UTF_8);
			Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
			Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			String patchedRecovered = storage.recoveredDirectory().relativize(RecoveredFiles.path(storage, "mods/beta.jar", HashUtils.sha1("player patched".getBytes(StandardCharsets.UTF_8))))
					.toString().replace('\\', '/');
			assertEquals(Map.of(patchedRecovered, "player patched"), repairBackups(storage));
			Files.delete(storage.transactionFile());
			PublicationSweep.sweepUnpinnedDirectories(storage);
			assertEquals(Map.of("mods/committed.jar", "committed"), tree(storage));
			assertFalse(ProjectionMarker.owed(storage));
			assertEquals(Map.of(patchedRecovered, "player patched"), repairBackups(storage));
		}
	}

	@Test
	void anUnreadableStateWithoutAJournalKeepsADetachedPackAsItStands() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		Files.writeString(storage.activePath("mods/committed.jar"), "player patched", StandardCharsets.UTF_8);
		Files.writeString(storage.activePath("mods/players-own.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		Map<String, String> before = tree(storage);
		assertTrue(PublicationSweep.restoreFallback(storage));
		assertEquals(before, tree(storage));
		assertFalse(ProjectionMarker.owed(storage));
	}

	@Test
	void anUnreadableDetachedStateStaysRefusedInsteadOfBeingVouchedFor() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertTrue(storage.isDetached(modpackId));
		Files.writeString(storage.activePath("mods/committed.jar"), "player patched", StandardCharsets.UTF_8);
		Files.writeString(storage.activePath("mods/players-own.jar"), "player added", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		Map<String, String> before = tree(storage);
		assertTrue(ProjectionMarker.owed(storage));
		assertFalse(PublicationSweep.restoreFallback(storage));
		assertEquals(before, tree(storage));
		assertTrue(ProjectionMarker.owed(storage));
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
	}

	@Test
	void storageConditionsAreFailuresNotHeldFiles() {
		String file = temporaryDirectory.resolve("a.jar").toString();
		for (String reason : List.of("No space left on device", "Disk quota exceeded", "Read-only file system", "Operation not supported", "Function not implemented", "Input/output error"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), false), reason);
		for (String reason : List.of("There is not enough space on the disk", "The media is write protected", "The request is not supported"))
			assertFalse(StorageConditions.isLockFailure(new FileSystemException(file, null, reason), true), reason);
		assertEquals("the disk is full", StorageConditions.condition(new IOException(new FileSystemException(file, null, "No space left on device")), 0));
		assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file, null, "Read-only file system"), 0));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "The process cannot access the file because it is being used by another process"), true));
		assertTrue(StorageConditions.isLockFailure(new FileSystemException(file, null, "Text file busy"), false));
	}

	@Test
	void aRefusedScanRelaunchesOnceWhenRecoverySettlesIt() throws Exception {
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan refused = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(refused.refusedByState());
			assertFalse(refused.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
			assertFalse(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan exposed = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(exposed.exposed());
			assertFalse(ProjectionAvailability.mustRelaunch(storage, exposed));
			assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		}
	}

	@Test
	void anExposedScanRelaunchesOnlyWhenTheContentMoved() throws Exception {
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
			assertTrue(scan.exposed());
			Path held = storage.activePath("config/alpha.toml");
			assertFalse(converge(storage, cache, REPAIR_NEW, Map.of(), holding(held::equals)).converged());
			assertTrue(PublicationSweep.restoreFallback(storage));
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scan));
			settle(storage, cache, REPAIR_NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scan));
		}
	}

	@Test
	void attachingRestoresTheSharedInodeDetachBroke() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path file = storage.activePath("mods/committed.jar");
		Path object = storage.objectFile(HashUtils.getHash(file));
		assertTrue(FileIntegrity.sameInode(file, object));
		String modpackId = storage.readActiveState().modpackId;
		new ClientGenerationStore(storage).declareDetached(modpackId);
		assertFalse(FileIntegrity.sameInode(file, object));
		storage.setDetached(modpackId, false);
		new ClientGenerationStore(storage).reconcileProjectionOwnership();
		assertTrue(FileIntegrity.sameInode(file, object));
		assertEquals("committed", Files.readString(file, StandardCharsets.UTF_8));
	}

	@Test
	void everyCreatedDirectoryIsForcedInItsParent() throws Exception {
		ClientStorage storage = storage();
		Set<Path> forced = new HashSet<>();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			converge(storage, cache, Map.of("a/b/c/deep.jar", "deep"), Map.of(), new ProjectionConvergence.Writes() {
				@Override
				public void forced(Path directory) {
					forced.add(directory);
				}
			});
		}
		Path active = storage.activeDirectory();
		for (Path directory : List.of(active, active.resolve("a"), active.resolve("a/b"), active.resolve("a/b/c"))) assertTrue(forced.contains(directory), directory + " in " + forced);
	}

	@Test
	void fallbackAcquisitionsArePinnedBeforeTheyExist() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			Files.writeString(storage.activePath("mods/players.jar"), "player added", StandardCharsets.UTF_8);
			String hash = HashUtils.sha1("player added".getBytes(StandardCharsets.UTF_8));
			boolean[] seen = {false};
			converge(storage, cache, REPAIR_NEW, Map.of(), new ProjectionConvergence.Writes() {
				@Override
				public void acquiring(Set<String> hashes) throws IOException {
					seen[0] = true;
					assertTrue(hashes.contains(hash));
					assertFalse(Files.exists(storage.objectFile(hash)));
					assertTrue(receipt(storage).contains(hash));
				}
			});
			assertTrue(seen[0]);
			assertTrue(Files.exists(storage.objectFile(hash)));
			assertTrue(receipt(storage).contains(hash));
		}
	}

	@Test
	void anOutsideRelinkForgetsTheTreeDigest() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		assertNotNull(ProjectionMarker.read(storage).treeDigest());
		ProjectionMarker.touched(storage);
		assertNull(ProjectionMarker.read(storage).treeDigest());
	}

	@Test
	void caseOnlyRenamesAndShapeChangesRestoreExactlyAtEveryCrash() throws Exception {
		ClientStorage storage = storage();
		Map<String, String> before = Map.of("mods/Sodium.jar", "sodium", "Config/x.toml", "x", "mods/lithium-1.0.jar", "l1", "shaderpacks/pack.zip", "zip");
		Map<String, String> after = Map.of("mods/sodium.jar", "sodium", "config/x.toml", "x", "mods/lithium-1.1.jar", "l2", "shaderpacks/pack.zip/inner.txt", "dir");
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, before);
			assertEquals(before, tree(storage));
			assertTrue(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).converged());
			ProjectionMarker.settled(storage, "tx");
			assertEquals(List.of("lithium-1.1.jar", "sodium.jar"), names(storage.activePath("mods")));
			assertTrue(names(storage.activeDirectory()).contains("config"));
			assertEquals(after, tree(storage));
			assertFalse(converge(storage, cache, after, Map.of(), ProjectionConvergence.Writes.NONE).changed());
			for (int crashAt = 0; crashAt < 12; crashAt++) {
				settle(storage, cache, before);
				assertEquals(before, tree(storage));
				int[] seen = {0};
				int at = crashAt;
				try {
					converge(storage, cache, after, Map.of(), new ProjectionConvergence.Writes() {
						@Override
						public void beforeWrite(Path target) {
							if (seen[0]++ == at) throw new IllegalStateException("crash");
						}
					});
				} catch (IllegalStateException crashed) {
					assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
					assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
					assertEquals(before, tree(storage), "restore at crash " + at);
					assertTrue(names(storage.activePath("mods")).contains("Sodium.jar"), "exact case restored at " + at);
					assertEquals(List.of(), repairBackups(storage).keySet().stream().toList());
					continue;
				}
				ProjectionMarker.settled(storage, "tx" + at);
				assertEquals(after, tree(storage));
			}
		}
	}

	@Test
	void aFullDiskIsDecidedByTheStoreInAnyLanguage() throws Exception {
		Path file = Files.createFile(temporaryDirectory.resolve("a.jar"));
		List<String> localized = List.of("Brak miejsca na urządzeniu", "Za mało miejsca na dysku.", "Kein Speicherplatz mehr verfügbar");
		StorageConditions.Stores real = StorageConditions.stores;
		try {
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 512 * 1024);
			for (String reason : localized) {
				FileSystemException failure = new FileSystemException(file.toString(), null, reason);
				assertFalse(StorageConditions.isLockFailure(failure, false, 64 * 1024), reason);
				assertFalse(StorageConditions.isLockFailure(failure, true, 64 * 1024), reason);
				assertTrue(StorageConditions.condition(failure, 64 * 1024).startsWith("the disk is full"));
			}
			StorageConditions.stores = existing -> new StorageConditions.Store(false, 10L << 30);
			assertTrue(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca na urządzeniu"), 64 * 1024) == null);
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Proces nie może uzyskać dostępu do pliku, ponieważ jest on używany przez inny proces."), true));
			assertNotNull(StorageConditions.condition(new FileSystemException(file.toString(), null, "Brak miejsca"), (10L << 30)));
			assertTrue(StorageConditions.isLockFailure(new FileSystemException(file.toString(), null, "Locking not supported by this driver"), true));
			StorageConditions.stores = existing -> new StorageConditions.Store(true, 10L << 30);
			assertEquals("the filesystem is read-only", StorageConditions.condition(new FileSystemException(file.toString(), null, "System plików tylko do odczytu"), 0));
		} finally {
			StorageConditions.stores = real;
		}
	}

	@Test
	void theRelaunchGuardIsKeyedToItsRelaunchAndClearedByAnyBootThatNeedsNone() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		ProjectionMarker state = ProjectionMarker.read(storage);
		ProjectionAvailability.Scan refused = new ProjectionAvailability.Scan(state, true, false, null);
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		assertFalse(ProjectionAvailability.mustRelaunch(storage, null));
		assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		storage.stateFiles().updateRuntime(runtime -> runtime.relaunchedTrees = List.of("digest:other"));
		assertTrue(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, refused));
		assertFalse(ProjectionAvailability.mustRelaunch(storage, new ProjectionAvailability.Scan(state, false, true, null)));
		assertTrue(storage.stateFiles().readRuntimeLenient().relaunchedTrees.isEmpty());
	}

	@Test
	void theRelaunchGuardRefusesAnAlternatingPair() throws Exception {
		ClientStorage storage = storage();
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
			ProjectionAvailability.Scan scannedOld = new ProjectionAvailability.Scan(ProjectionMarker.read(storage), false, true, null);
			settle(storage, cache, REPAIR_NEW);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedOld));
			ProjectionAvailability.Scan scannedNew = new ProjectionAvailability.Scan(ProjectionMarker.read(storage), false, true, null);
			settle(storage, cache, REPAIR_OLD);
			assertTrue(ProjectionAvailability.mustRelaunch(storage, scannedNew));
			settle(storage, cache, REPAIR_NEW);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedOld));
			settle(storage, cache, REPAIR_OLD);
			assertFalse(ProjectionAvailability.mustRelaunch(storage, scannedNew));
		}
	}

	@Test
	void aTransientReadFailureAtScanTimeIsRetried() throws Exception {
		Assumptions.assumeTrue(Files.getFileAttributeView(temporaryDirectory, PosixFileAttributeView.class) != null);
		Assumptions.assumeFalse("root".equals(System.getProperty("user.name")));
		ClientStorage storage = storage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/alpha.toml", "old-alpha")));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, REPAIR_OLD);
		}
		Path state = storage.runtimeFile();
		Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("---------"));
		Assumptions.assumeFalse(Files.isReadable(state), "this filesystem ignores permissions");
		Thread release = new Thread(() -> {
			try {
				Thread.sleep(150);
				Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		release.start();
		try {
			assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
			assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).exposed());
		} finally {
			release.join();
			Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-r--r--"));
		}
		assertFalse(ProjectionAvailability.mustRelaunch(storage, ProjectionAvailability.scan(storage.gameDirectory())));
	}

	@Test
	void aDetachedPackWithAnIncompleteFallbackStaysRefused() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		new ClientGenerationStore(storage).declareDetached(storage.readActiveState().modpackId);
		Map<String, String> before = Map.of("mods/committed.jar", "committed", "mods/old-1.0.jar", "old one");
		Map<String, String> after = Map.of("mods/committed.jar", "committed", "mods/old-1.1.jar", "old two");
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			String oldOne = rows(storage, Map.of("mods/old-1.0.jar", "old one")).get(0).sha1();
			Files.copy(storage.objectFile(oldOne), storage.activePath("mods/old-1.0.jar"));
			assertEquals(before, tree(storage));
			Path held = storage.activePath("mods/old-1.0.jar");
			assertFalse(converge(storage, cache, after, Map.of(), holding(held::equals)).converged());
			String committed = rows(storage, Map.of("mods/committed.jar", "committed")).get(0).sha1();
			Files.delete(storage.activePath("mods/committed.jar"));
			dropObject(storage, committed);
			assertFalse(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
			assertFalse(tree(storage).containsKey("mods/old-1.1.jar"));
			assertTrue(tree(storage).containsKey("mods/old-1.0.jar"));
			rows(storage, Map.of("mods/committed.jar", "committed"));
			assertTrue(new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback());
			assertEquals(before, tree(storage));
			assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		}
	}

	@Test
	void repairBackupsAreKeptOnceListedAndBounded() throws Exception {
		ClientStorage storage = storage();
		commit(storage);
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			settle(storage, cache, Map.of("mods/committed.jar", "committed"));
		}
		Path unknown = storage.activePath("mods/unknown.jar");
		Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
		Files.writeString(storage.transactionFile(), "{}", StandardCharsets.UTF_8);
		Files.writeString(storage.runtimeFile(), "{torn", StandardCharsets.UTF_8);
		for (int attempt = 0; attempt < 3; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
				assertFalse(new ProjectionConvergence(storage, cache, holding(unknown::equals)).restoreFallback());
			}
		}
		assertEquals(Map.of(), repairBackups(storage));
		for (int attempt = 0; attempt < 2; attempt++) {
			try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
				new ProjectionConvergence(storage, cache, ProjectionConvergence.Writes.NONE).restoreFallback();
			}
			if (!Files.exists(unknown)) Files.writeString(unknown, "nobody has me", StandardCharsets.UTF_8);
			ProjectionMarker.converging(storage, "again", rows(storage, Map.of("mods/committed.jar", "committed")));
		}
		String unknownHash = HashUtils.sha1("nobody has me".getBytes(StandardCharsets.UTF_8));
		Path expectedRecovered = RecoveredFiles.path(storage, "mods/unknown.jar", unknownHash);
		assertEquals("nobody has me", Files.readString(expectedRecovered, StandardCharsets.UTF_8));
		assertEquals(1, files(storage.recoveredDirectory()).size());
	}

	// ---- marker document ----

	@Test
	void anInstanceWithoutAMarkerIsCleanWithNoDigest() throws Exception {
		ClientStorage storage = storage();
		ProjectionMarker marker = ProjectionMarker.read(storage);
		assertFalse(marker.dirty());
		assertNull(marker.treeDigest());
		assertTrue(marker.fallback().isEmpty());
	}

	@Test
	void reenteringAConvergenceKeepsTheFirstFallbackAndTheTargetDigest() throws Exception {
		ClientStorage storage = storage();
		ProjectionMarker.Row first = new ProjectionMarker.Row("mods/a.jar", HashUtils.sha1("a".getBytes(StandardCharsets.UTF_8)), 1);
		ProjectionMarker.Row second = new ProjectionMarker.Row("mods/b.jar", HashUtils.sha1("b".getBytes(StandardCharsets.UTF_8)), 1);
		String target = ProjectionMarker.digest(List.of(second));
		ProjectionMarker.converging(storage, "one", List.of(first));
		ProjectionMarker again = ProjectionMarker.converging(storage, "two", List.of(second), target);
		assertEquals(List.of(first), ProjectionMarker.read(storage).fallback());
		assertEquals("two", again.transactionId());
		assertEquals(target, again.treeDigest());
		assertTrue(again.dirty());
		ProjectionMarker settled = ProjectionMarker.settled(storage, "two");
		assertFalse(settled.dirty());
		assertTrue(ProjectionMarker.read(storage).fallback().isEmpty());
		assertEquals(target, settled.treeDigest());
	}

	@Test
	void settlingTwiceForOneTransactionIsANoOp() throws Exception {
		ClientStorage storage = storage();
		ProjectionMarker.settled(storage, "tx");
		String before = Files.readString(storage.runtimeFile());
		ProjectionMarker.settled(storage, "tx");
		assertEquals(before, Files.readString(storage.runtimeFile()));
	}

	@Test
	void aCleanMarkerCarryingAFallbackIsInvalid() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.runtimeFile().getParent());
		Files.writeString(storage.runtimeFile(),
				"{\"schemaVersion\":1,\"projection\":{\"dirty\":false,\"fallback\":[{\"path\":\"a\",\"sha1\":\"" + "0".repeat(40) + "\",\"size\":1}]}}");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
	}

	@Test
	void anUnknownEnumNameIsUnreadableInsteadOfDefaulting() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.runtimeFile().getParent());
		Files.writeString(storage.runtimeFile(), "{\"schemaVersion\":1,\"projection\":{\"dirty\":true,\"fallbackSource\":\"SOMETHING_ELSE\",\"fallback\":[]}}");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
	}

	@Test
	void readingNeverSetsTheDocumentAside() throws Exception {
		ClientStorage storage = storage();
		Files.createDirectories(storage.runtimeFile().getParent());
		Files.writeString(storage.runtimeFile(), "garbage");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
		assertTrue(Files.exists(storage.runtimeFile()));
	}

	// ---- storage gate ----

	@Test
	void scanTimeHidesTheModsDirectoryWhenNoActiveStateExists() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNotNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeHandsTheModsDirectoryWhenActiveStateExists() throws Exception {
		ClientStorage storage = gateStorage();
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("restored.jar"), "jar", StandardCharsets.UTF_8);
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		assertEquals(mods.toAbsolutePath().normalize(), ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()).toAbsolutePath().normalize());
		assertNull(ProjectionAvailability.loadRefusal(storage).reason());
	}

	@Test
	void scanTimeRefusesADirtyProjectionAndRecordsTheMarkerItDecidedOn() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Path mods = storage.activePath("mods");
		Files.createDirectories(mods);
		Files.writeString(mods.resolve("half.jar"), "jar", StandardCharsets.UTF_8);
		ProjectionMarker.converging(storage, "tx", List.of());
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertTrue(ProjectionAvailability.scan(storage.gameDirectory()).state().dirty());
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		ProjectionMarker.settled(storage, "tx");
		assertNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertFalse(ProjectionAvailability.scan(storage.gameDirectory()).state().dirty());
	}

	@Test
	void anUnreadableProjectionStateRefusesEveryGate() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		Files.writeString(storage.runtimeFile(), "{not json", StandardCharsets.UTF_8);
		assertNotNull(ProjectionAvailability.stateStanding(storage.gameDirectory()).reason());
		assertNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()).state());
	}

	@Test
	void theScanDecisionLivesForTheProcessUntilForget() throws Exception {
		ClientStorage storage = gateStorage();
		storage.writeActiveState(TestPacks.document(TestPacks.manifest("pack", "config/pack.txt", "pack-file")));
		Files.createDirectories(storage.activePath("mods"));
		assertNotNull(ProjectionAvailability.loadableModsDirectory(storage.gameDirectory()));
		ProjectionAvailability.Scan scan = ProjectionAvailability.scan(storage.gameDirectory());
		assertNotNull(scan);
		assertSame(scan, ProjectionAvailability.scan(storage.gameDirectory()));
		ProjectionAvailability.forget(storage.gameDirectory());
		assertNull(ProjectionAvailability.scan(storage.gameDirectory()));
	}

	// ---- detached observation ----

	private static final FileTime ORIGINAL = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));

	private static void detach(ClientStorage storage) throws Exception {
		byte[] bytes = "pack bytes".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/pack.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(target.document(), target.selection().intent(), true);
	}

	@Test
	void aSameSizeProjectionEditWithRestoredMtimeIsServedStale() throws Exception {
		ClientStorage storage = storage();
		detach(storage);
		Path file = storage.activePath("config/pack.toml");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		String originalHash = HashUtils.getHash(file);
		InstanceTree.Key key = new InstanceTree.Key(Root.PROJECTION, "", LogicalPath.normalize("config/pack.toml"));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertEquals(originalHash, InstanceTree.observe(storage, Set.of(key), cache).file(Root.PROJECTION, "", "config/pack.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			String editedHash = HashUtils.getHash(file);
			assertNotEquals(originalHash, editedHash);
			assertEquals(editedHash, InstanceTree.observe(storage, Set.of(key), cache).file(Root.PROJECTION, "", "config/pack.toml").sha1());
		}
	}

	@Test
	void thePreApplyCheckpointMissesThatEdit() throws Exception {
		ClientStorage storage = storage();
		detach(storage);
		Path file = storage.activePath("config/pack.toml");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		InstanceTree.Key key = new InstanceTree.Key(Root.PROJECTION, "", LogicalPath.normalize("config/pack.toml"));
		StateHistory.snapshotIfDirty(storage, Set.of(key), ClientStateJournal.Kind.LIVE, "abc1234", "before-edit");
		int recorded = ClientStateJournal.open(storage).entries().size();
		assertEquals(1, recorded);
		Files.writeString(file, "two", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		StateHistory.snapshotIfDirty(storage, Set.of(key), ClientStateJournal.Kind.LIVE, "abc1234", "before-apply");
		assertEquals(recorded + 1, ClientStateJournal.open(storage).entries().size());
	}

	@Test
	void anAttachedPacksUnsealedPrivateCopyIsStillPlayerContent() throws Exception {
		ClientStorage storage = storage();
		byte[] bytes = "pack bytes".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/pack.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(target.document(), target.selection().intent());
		Path file = storage.activePath("config/pack.toml");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		String originalHash = HashUtils.getHash(file);
		InstanceTree.Key key = new InstanceTree.Key(Root.PROJECTION, "", LogicalPath.normalize("config/pack.toml"));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertEquals(originalHash, InstanceTree.observe(storage, Set.of(key), cache).file(Root.PROJECTION, "", "config/pack.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			assertEquals(HashUtils.getHash(file), InstanceTree.observe(storage, Set.of(key), cache).file(Root.PROJECTION, "", "config/pack.toml").sha1());
		}
	}

	@Test
	void aSameSizeGameFileEditWithRestoredMtimeIsRehashed() throws Exception {
		ClientStorage storage = storage();
		Path file = storage.gamePath("config/server.toml");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		String originalHash = HashUtils.getHash(file);
		InstanceTree.Key key = new InstanceTree.Key(Root.GAME_DIR, "", LogicalPath.normalize("config/server.toml"));
		try (FileCache cache = FileCache.open(storage.fileCacheFile())) {
			assertEquals(originalHash, InstanceTree.observe(storage, Set.of(key), cache).file(Root.GAME_DIR, "", "config/server.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			String editedHash = HashUtils.getHash(file);
			assertNotEquals(originalHash, editedHash);
			assertEquals(editedHash, InstanceTree.observe(storage, Set.of(key), cache).file(Root.GAME_DIR, "", "config/server.toml").sha1());
		}
	}

	// ---- helpers ----

	private ClientStorage storage() throws Exception {
		return UpdateTestFixtures.storage(temporaryDirectory);
	}

	private ClientStorage storage(String name) throws Exception {
		return UpdateTestFixtures.storage(temporaryDirectory.resolve(name));
	}

	private ClientStorage gateStorage() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("gate-game"), temporaryDirectory.resolve("gate-data"));
		Files.createDirectories(storage.modsDirectory());
		return storage;
	}

	private static void commit(ClientStorage storage) throws Exception {
		byte[] bytes = "committed".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/committed.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(target.document(), target.selection().intent());
	}

	private static String replaceWithARecordedCopyAndDropTheObject(ClientStorage storage, FileCache cache, String path, String content) throws Exception {
		Path file = storage.activePath(path);
		String hash = rows(storage, Map.of(path, content)).get(0).sha1();
		Path copy = file.resolveSibling(file.getFileName() + ".copy");
		Files.copy(file, copy);
		ImmutableFiles.unprotect(file);
		Files.delete(file);
		Files.move(copy, file);
		cache.overwriteCache(file, hash);
		dropObject(storage, hash);
		return hash;
	}

	private static void dropObject(ClientStorage storage, String hash) throws IOException {
		Path object = storage.objectFile(hash);
		ImmutableFiles.unprotect(object);
		Files.delete(object);
	}

	private static Set<String> receipt(ClientStorage storage) throws IOException {
		Set<String> hashes = new HashSet<>();
		try (Stream<Path> receipts = Files.list(storage.dataLocation().layout().objectOwnersDirectory())) {
			for (Path path : receipts.filter(path -> path.getFileName().toString().endsWith(".client.json")).toList())
				hashes.addAll(ConfigTools.read(path, StorageJsons.ObjectOwnershipFields.class).orElseThrow().objectHashes);
		}
		return hashes;
	}

	static Map<String, String> repairBackups(ClientStorage storage) throws IOException {
		return files(storage.recoveredDirectory());
	}

	private static List<String> asides(ClientStorage storage) throws IOException {
		try (Stream<Path> entries = Files.list(storage.clientDirectory())) {
			return entries.map(path -> path.getFileName().toString()).filter(name -> name.startsWith("runtime.json.corrupt-")).toList();
		}
	}

	private static List<ProjectionMarker.Row> sorted(List<ProjectionMarker.Row> rows) {
		return rows.stream().sorted(Comparator.comparing(ProjectionMarker.Row::path)).toList();
	}

	private static int mklinkJunction(Path link, Path target) throws Exception {
		Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start();
		process.getInputStream().readAllBytes();
		return process.waitFor();
	}
}
