package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * In-place convergence into {@code active/}: the diff touches only changed rows, removals run before prunes before
 * installs, a held path keeps the rest of the work, and every replay finishes the same target.
 */
class ActiveProjectionTest {
	@TempDir
	Path temporaryDirectory;

	private static final Map<String, String> OLD = Map
			.of("mods/alpha.jar", "alpha", "config/alpha.toml", "a = 1", "resourcepacks/pack/assets/x.json", "{}");

	private static final Map<String, String> NEW = Map
			.of("mods/beta.jar", "beta", "config/alpha.toml", "a = 2", "resourcepacks/pack", "now a zip");

	private ClientStorage storage(String name) throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory.resolve(name));
	}

	// ---- the O(Delta) invariant ----

	@Test
	void oneModUpdateTouchesOnlyTheChangedFileAndHashesNothing() throws Exception {
		ClientStorage storage = storage("one-mod");
		Map<String, String> first = Map.of("mods/keep.jar", "keep", "mods/change.jar", "one", "config/a.toml", "a = 1");
		Map<String, String> second = Map
				.of("mods/keep.jar", "keep", "mods/change.jar", "two", "config/a.toml", "a = 1");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ActiveProjection.Result initial = ProjectionTestFixtures.converge(storage, cache, first);
			assertTrue(initial.changed());
			assertTrue(initial.converged());

			Map<String, String> inodes = inodes(storage, first.keySet());
			List<Path> writes = new ArrayList<>();
			FileCache.resetComputedHashCount();
			ActiveProjection.Result changed = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, second), new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							writes.add(target);
						}
					});

			assertTrue(changed.changed());
			assertTrue(changed.converged());
			assertEquals(second, ProjectionTestFixtures.tree(storage));
			assertFalse(writes.isEmpty());
			assertTrue(
					writes.stream().allMatch(path -> path.equals(storage.activePath("mods/change.jar"))),
					"only the changed row is written, first as a removal and then as an install: " + writes);
			assertEquals(0, FileCache.computedHashCount(), "unchanged rows are never rehashed");
			for (String unchanged : List.of("mods/keep.jar", "config/a.toml")) {
				assertEquals(
						inodes.get(unchanged), FileCache.statSnapshot(storage.activePath(unchanged)).fileKey(),
						"an unchanged row keeps its inode: " + unchanged);
			}
			assertNotEquals(
					inodes.get("mods/change.jar"),
					FileCache.statSnapshot(storage.activePath("mods/change.jar")).fileKey(),
					"the changed row gets the new CAS inode");
		}
	}

	@Test
	void repeatConvergenceDoesNothingAndReportsNoChange() throws Exception {
		ClientStorage storage = storage("repeat");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(ProjectionTestFixtures.converge(storage, cache, OLD).changed());
			Map<String, String> inodes = inodes(storage, OLD.keySet());
			AtomicInteger writes = new AtomicInteger();
			FileCache.resetComputedHashCount();
			ActiveProjection.Result repeat = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, OLD), new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							writes.incrementAndGet();
						}
					});
			assertFalse(repeat.changed());
			assertTrue(repeat.converged());
			assertEquals(0, writes.get());
			assertEquals(0, FileCache.computedHashCount());
			assertEquals(inodes, inodes(storage, OLD.keySet()));
		}
	}

	@Test
	void convergenceIsIdempotentAcrossRemovalsAndRemakes() throws Exception {
		ClientStorage storage = storage("idempotent");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(ProjectionTestFixtures.converge(storage, cache, OLD).changed());
			assertEquals(OLD, ProjectionTestFixtures.tree(storage));
			assertTrue(ProjectionTestFixtures.converge(storage, cache, NEW).changed());
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
			ActiveProjection.Result repeat = ProjectionTestFixtures.converge(storage, cache, NEW);
			assertFalse(repeat.changed());
			assertTrue(repeat.converged());
			assertEquals(NEW, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void installsSeedThePathCacheWithoutHashing() throws Exception {
		ClientStorage storage = storage("seed-cache");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, OLD);
			FileCache.resetComputedHashCount();
			for (ActiveProjection.Row row : ProjectionTestFixtures.rows(storage, OLD)) {
				Path live = storage.activePath(row.path());
				assertEquals(
						row.sha1(), cache.getImmutableHashCachedOnly(live, FileCache.statSnapshot(live)),
						"converge seeded the cache for " + row.path());
			}
			assertEquals(0, FileCache.computedHashCount());
		}
	}

	@Test
	void manyRowsInstallOnceAndConverge() throws Exception {
		ClientStorage storage = storage("parallel");
		Map<String, String> files = new LinkedHashMap<>();
		for (int index = 0; index < 12; index++) files.put("mods/part-" + index + ".jar", "payload-" + index);
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			AtomicInteger writes = new AtomicInteger();
			ActiveProjection.Result result = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, files), new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							writes.incrementAndGet();
						}

						@Override
						public boolean parallelSafe() {
							return true;
						}
					});
			assertTrue(result.converged());
			assertEquals(files.size(), writes.get());
			assertEquals(files, ProjectionTestFixtures.tree(storage));
		}
	}

	// ---- Windows per-file reseal ----

	@Test
	void resealingAfterDeleteSealsOnlyDeletedCasObjectsWithoutHashing() throws Exception {
		ClientStorage storage = storage("reseal-deleted");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			Map<String, String> first = Map.of("mods/keep.jar", "keep", "mods/gone.jar", "gone");
			Map<String, String> second = Map.of("mods/keep.jar", "keep", "mods/new.jar", "new");
			ProjectionTestFixtures.converge(storage, cache, first);
			String goneHash = HashUtils.sha1("gone".getBytes(StandardCharsets.UTF_8));
			Path goneObject = storage.objectFile(goneHash);
			ImmutableFiles.unprotect(goneObject);
			Path keepObject = storage.objectFile(HashUtils.sha1("keep".getBytes(StandardCharsets.UTF_8)));
			boolean previousPolicy = ActiveProjection.resealSharedObjectsOnDelete;
			ActiveProjection.resealSharedObjectsOnDelete = true;
			try {
				FileCache.resetComputedHashCount();
				assertTrue(ProjectionTestFixtures.converge(storage, cache, second).changed());
				assertEquals(
						0, FileCache.computedHashCount(),
						"the deleted row resolves through the seeded immutable cache without hashing bytes");
			} finally {
				ActiveProjection.resealSharedObjectsOnDelete = previousPolicy;
			}
			assertTrue(ImmutableFiles.isProtected(goneObject), "the deleted row's CAS object is sealed again");
			assertTrue(ImmutableFiles.isProtected(keepObject), "the kept row's CAS object stays sealed");
			assertFalse(Files.exists(storage.activePath("mods/gone.jar")));
			assertEquals(second, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void resealingFallsBackToHashingWithoutPollutingTheCache() throws Exception {
		ClientStorage storage = storage("reseal-fallback");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, Map.of("mods/keep.jar", "keep"));
			byte[] orphanBytes = "orphan".getBytes(StandardCharsets.UTF_8);
			String orphanHash = UpdateTestFixtures.store(storage, orphanBytes);
			Path object = storage.objectFile(orphanHash);
			Path orphan = storage.activePath("mods/orphan.jar");
			Files.createDirectories(orphan.getParent());
			Files.createLink(orphan, object);
			ImmutableFiles.protect(orphan);
			ImmutableFiles.unprotect(object);
			assertFalse(cache.matchesImmutableCachedOnly(orphan, orphanBytes.length, orphanHash, stat(orphan)));

			boolean previousPolicy = ActiveProjection.resealSharedObjectsOnDelete;
			ActiveProjection.resealSharedObjectsOnDelete = true;
			try {
				FileCache.resetComputedHashCount();
				assertTrue(ProjectionTestFixtures.converge(storage, cache, Map.of("mods/keep.jar", "keep")).changed());
			} finally {
				ActiveProjection.resealSharedObjectsOnDelete = previousPolicy;
			}
			assertTrue(
					ImmutableFiles.isProtected(object),
					"the hashing fallback still finds and reseals the shared object");
			assertFalse(Files.exists(orphan));
		}
	}

	// ---- held paths ----

	@Test
	void aHeldInstallKeepsTheOtherWorkAndTheNextConvergeFinishes() throws Exception {
		ClientStorage storage = storage("held-install");
		Map<String, String> first = Map.of("mods/keep.jar", "keep");
		Map<String, String> second = Map.of("mods/keep.jar", "keep", "mods/held.jar", "held", "mods/free.jar", "free");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, first);
			Path heldPath = storage.activePath("mods/held.jar");
			List<Path> writes = new ArrayList<>();
			ActiveProjection.Result partial = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, second), new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) throws IOException {
							writes.add(target);
							if (target.equals(heldPath)) throw lock(target);
						}
					});
			assertTrue(partial.changed());
			assertFalse(partial.converged());
			assertEquals(List.of(heldPath), partial.held().stream().map(ActiveProjection.Held::path).toList());
			assertTrue(Files.isRegularFile(storage.activePath("mods/free.jar")), "the unheld install still lands");
			assertFalse(Files.exists(heldPath));
			assertEquals("keep", Files.readString(storage.activePath("mods/keep.jar")));

			ActiveProjection.Result resumed = ProjectionTestFixtures.converge(storage, cache, second);
			assertTrue(resumed.converged());
			assertEquals(second, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void aHeldRemovalSkipsTheInstallAtTheSamePath() throws Exception {
		ClientStorage storage = storage("held-removal");
		Map<String, String> first = Map.of("mods/a.jar", "one", "mods/keep.jar", "keep");
		Map<String, String> second = Map.of("mods/a.jar", "two", "mods/keep.jar", "keep");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, first);
			Path path = storage.activePath("mods/a.jar");
			ActiveProjection.Result partial = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, second), new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) throws IOException {
							if (target.equals(path)) throw lock(target);
						}
					});
			assertFalse(partial.converged());
			assertEquals(List.of(path), partial.held().stream().map(ActiveProjection.Held::path).toList());
			assertEquals("one", Files.readString(path), "a held removal is never overwritten in place");

			assertTrue(ProjectionTestFixtures.converge(storage, cache, second).converged());
			assertEquals("two", Files.readString(path));
			assertEquals(second, ProjectionTestFixtures.tree(storage));
		}
	}

	// ---- junk, prunes, and path transitions ----

	@Test
	void junkAndUnneededDirectoriesAreSweptWithoutDeferring() throws Exception {
		ClientStorage storage = storage("junk");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, OLD);
			for (String junk : List.of(".DS_Store", "Thumbs.db", "desktop.ini", "._resource", ".nfs1234")) {
				Files.writeString(storage.activeDirectory().resolve(junk), "junk", StandardCharsets.UTF_8);
			}
			Path stale = storage.activeDirectory().resolve("stale/deep");
			Files.createDirectories(stale);
			Files.writeString(stale.resolve("old.jar"), "old", StandardCharsets.UTF_8);
			assertTrue(ProjectionTestFixtures.converge(storage, cache, OLD).changed());
			for (String junk : List.of(".DS_Store", "Thumbs.db", "desktop.ini", "._resource", ".nfs1234")) {
				assertFalse(Files.exists(storage.activeDirectory().resolve(junk)), junk);
			}
			assertFalse(Files.exists(storage.activeDirectory().resolve("stale")));

			for (String junk : List.of(".DS_Store", "Thumbs.db")) {
				Files.writeString(storage.activeDirectory().resolve(junk), "junk", StandardCharsets.UTF_8);
			}
			ActiveProjection.Result junkOnly = ProjectionTestFixtures.converge(storage, cache, OLD);
			assertTrue(junkOnly.converged());
			assertFalse(junkOnly.changed(), "junk alone never creates work");
			assertFalse(Files.exists(storage.activeDirectory().resolve(".DS_Store")));
		}
	}

	@Test
	void fileAndDirectoryTransitionsConvergeInRemovalThenPruneThenInstallOrder() throws Exception {
		ClientStorage storage = storage("transitions");
		Map<String, String> file = Map.of("config/pack.toml", "a = 1");
		Map<String, String> directory = Map.of("config/pack.toml/inside.txt", "inside");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, file);
			assertTrue(Files.isRegularFile(storage.activePath("config/pack.toml")));
			assertTrue(ProjectionTestFixtures.converge(storage, cache, directory).changed());
			assertTrue(Files.isDirectory(storage.activePath("config/pack.toml")));
			assertEquals(directory, ProjectionTestFixtures.tree(storage));
			assertTrue(ProjectionTestFixtures.converge(storage, cache, file).changed());
			assertTrue(Files.isRegularFile(storage.activePath("config/pack.toml")));
			assertEquals(file, ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void aCaseOnlyRenameRemovesTheOldNameBeforeInstallingTheNewOne() throws Exception {
		ClientStorage storage = storage("case-rename");
		Map<String, String> lower = Map.of("mods/pack.jar", "pack");
		Map<String, String> upper = Map.of("Mods/pack.jar", "pack");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, lower);
			assertTrue(ProjectionTestFixtures.converge(storage, cache, upper).changed());
			assertEquals(upper, ProjectionTestFixtures.tree(storage));
			// Files.exists("mods") answers for "Mods" on NTFS and APFS; only the listing shows the stored case.
			try (var names = Files.list(storage.activeDirectory())) {
				assertEquals(List.of("Mods"), names.map(path -> path.getFileName().toString()).toList());
			}
		}
	}

	@Test
	void anEmptyTargetRemovesTheActiveDirectory() throws Exception {
		ClientStorage storage = storage("empty-target");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, OLD);
			ActiveProjection.Result result = ProjectionTestFixtures.converge(storage, cache, Map.of());
			assertTrue(result.changed());
			assertTrue(result.converged());
			assertFalse(Files.exists(storage.activeDirectory()));
			assertTrue(ProjectionTestFixtures.converge(storage, cache, Map.of()).converged());
		}
	}

	@Test
	void missingCasObjectFailsBeforeRemovingExistingActiveFiles() throws Exception {
		ClientStorage storage = storage("missing-cas-fail-fast");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, OLD);
			String missingHash = HashUtils.sha1("never-stored".getBytes(StandardCharsets.UTF_8));
			assertThrows(
					IOException.class,
					() -> new ActiveProjection(storage, cache, null).converge(
							List.of(new ActiveProjection.Row("mods/missing.jar", missingHash, 12)),
							ActiveProjection.Hooks.NONE));
			assertEquals(
					OLD, ProjectionTestFixtures.tree(storage),
					"a missing CAS object must fail before deleting the existing live tree");
		}
	}

	@Test
	void packShippedFileWithJunkNameIsUpdatedNormally() throws Exception {
		ClientStorage storage = storage("pack-shipped-junk-name");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, Map.of("config/desktop.ini", "v1"));
			ActiveProjection.Result result = ProjectionTestFixtures
					.converge(storage, cache, Map.of("config/desktop.ini", "v2"));
			assertTrue(result.converged());
			assertTrue(result.changed());
			assertEquals(Map.of("config/desktop.ini", "v2"), ProjectionTestFixtures.tree(storage));
		}
	}

	@Test
	void windowsOneModUpdateTouchesOnlyChangedFileWithZeroRehashAndZeroResealForce() throws Exception {
		ClientStorage storage = storage("windows-one-mod-seam");
		Map<String, String> before = Map
				.of("mods/keep-a.jar", "keep-a", "mods/keep-b.jar", "keep-b", "mods/change.jar", "v1");
		Map<String, String> after = Map
				.of("mods/keep-a.jar", "keep-a", "mods/keep-b.jar", "keep-b", "mods/change.jar", "v2");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, before);
			Map<String, String> beforeInodes = inodes(storage, List.of("mods/keep-a.jar", "mods/keep-b.jar"));
			String oldChangedHash = HashUtils.sha1("v1".getBytes(StandardCharsets.UTF_8));
			Path oldChangedObject = storage.objectFile(oldChangedHash);
			List<ActiveProjection.Row> afterRows = ProjectionTestFixtures.rows(storage, after);
			// Simulate NTFS clearing DOS read-only on the shared CAS inode during delete of the removed link.
			ImmutableFiles.unprotect(oldChangedObject);
			boolean previousPolicy = ActiveProjection.resealSharedObjectsOnDelete;
			ActiveProjection.resealSharedObjectsOnDelete = true;
			Path recording = temporaryDirectory.resolve("active-reseal.jfr");
			try (Recording events = new Recording()) {
				events.enable("jdk.FileForce").withThreshold(Duration.ZERO);
				FileCache.resetComputedHashCount();
				events.start();
				ActiveProjection.Result result = new ActiveProjection(storage, cache, null)
						.converge(afterRows, ActiveProjection.Hooks.NONE);
				events.stop();
				events.dump(recording);
				assertTrue(result.converged());
				assertTrue(result.changed());
				assertEquals(
						0, FileCache.computedHashCount(),
						"a warm one-mod update must not rehash unchanged or deleted files");
			} finally {
				ActiveProjection.resealSharedObjectsOnDelete = previousPolicy;
			}
			assertEquals(
					beforeInodes, inodes(storage, List.of("mods/keep-a.jar", "mods/keep-b.jar")),
					"unchanged files keep their exact inodes");
			assertTrue(
					ImmutableFiles.isProtected(oldChangedObject),
					"only the deleted file's shared CAS object is resealed");
			long resealForces = RecordingFile.readAllEvents(recording)
					.stream()
					.filter(event -> event.getEventType().getName().equals("jdk.FileForce"))
					.map(event -> event.getString("path"))
					.filter(Objects::nonNull)
					.map(path -> Path.of(path).toAbsolutePath().normalize())
					.filter(oldChangedObject.toAbsolutePath().normalize()::equals)
					.count();
			assertEquals(0, resealForces, "resealing a shared CAS object must not force content to disk");
		}
	}

	@Test
	void copyFallbackLeavesUnchangedFilesUntouched() throws Exception {
		ClientStorage storage = storage("copy-fallback-delta");
		Map<String, String> before = Map
				.of("mods/keep-a.jar", "keep-a", "mods/keep-b.jar", "keep-b", "mods/change.jar", "v1");
		Map<String, String> after = Map
				.of("mods/keep-a.jar", "keep-a", "mods/keep-b.jar", "keep-b", "mods/change.jar", "v2");
		ActiveProjection.Linker noLinks = (link, source) -> false;
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertTrue(
					new ActiveProjection(storage, cache, null).converge(
							ProjectionTestFixtures.rows(storage, before), null, ActiveProjection.Hooks.NONE, noLinks)
							.converged());
			Map<String, String> beforeInodes = inodes(storage, List.of("mods/keep-a.jar", "mods/keep-b.jar"));
			List<Path> written = new ArrayList<>();
			ActiveProjection.Result result = new ActiveProjection(storage, cache, null)
					.converge(ProjectionTestFixtures.rows(storage, after), null, new ActiveProjection.Hooks() {
						@Override
						public void beforeWrite(Path target) {
							written.add(target);
						}
					}, noLinks);
			assertTrue(result.converged());
			assertTrue(result.changed());
			assertEquals(after, ProjectionTestFixtures.tree(storage));
			assertEquals(
					beforeInodes, inodes(storage, List.of("mods/keep-a.jar", "mods/keep-b.jar")),
					"copy fallback must not recopy unchanged files");
			assertEquals(
					List.of(storage.activePath("mods/change.jar"), storage.activePath("mods/change.jar")), written,
					"only the single changed path is removed and copied");
		}
	}

	@Test
	void hardLinkRefusalFallsBackToCopyInAnyLocaleInsteadOfDeferringAsLocked() throws Exception {
		for (String reason : List.of("Incorrect function", "Unzulässige Funktion", "Invalid cross-device link")) {
			ClientStorage storage = storage("link-refused-" + Integer.toHexString(reason.hashCode()));
			ActiveProjection.Linker failingLink = ActiveProjection.hardLinker((link, source) -> {
				throw new FileSystemException(link.toString(), source.toString(), reason);
			});
			try (FileCache cache = new FileCache(storage.fileCacheFile())) {
				ActiveProjection.Result result = new ActiveProjection(storage, cache, null).converge(
						ProjectionTestFixtures.rows(storage, OLD), null, ActiveProjection.Hooks.NONE, failingLink);
				assertTrue(result.converged(), "hard-link refusal must fall back to copy, not defer: " + reason);
				assertTrue(result.held().isEmpty(), "hard-link refusal must not report held files: " + reason);
				assertEquals(OLD, ProjectionTestFixtures.tree(storage));
			}
		}
	}

	// ---- a repair ----

	@Test
	void convergingOnlySomeFilesLeavesEverythingElseAlone() throws Exception {
		ClientStorage storage = storage("only");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(
					storage, cache, Map.of("mods/a.jar", "a", "mods/gone.jar", "gone", "mods/kept.jar", "kept"));
			Path link = storage.activePath("mods/link.jar");
			Files.createSymbolicLink(
					link, Files.writeString(temporaryDirectory.resolve("own.jar"), "own", StandardCharsets.UTF_8));
			Path empty = Files.createDirectories(storage.activePath("empty"));
			Path sibling = storage.activePath("mods/A.jar");
			boolean tellsCaseApart = !Files.exists(sibling);
			if (tellsCaseApart) Files.writeString(sibling, "another", StandardCharsets.UTF_8);
			assertTrue(ImmutableFiles.deleteIfExists(storage.activePath("mods/a.jar")));

			ActiveProjection.Result result = new ActiveProjection(storage, cache, null).converge(
					ProjectionTestFixtures.rows(storage, Map.of("mods/a.jar", "a2")),
					List.of("mods/a.jar", "mods/gone.jar"), ActiveProjection.Hooks.NONE);

			assertTrue(result.converged());
			assertEquals("a2", Files.readString(storage.activePath("mods/a.jar")));
			assertFalse(Files.exists(storage.activePath("mods/gone.jar")));
			assertEquals("kept", Files.readString(storage.activePath("mods/kept.jar")));
			assertTrue(Files.isSymbolicLink(link));
			assertTrue(Files.isDirectory(empty));
			if (tellsCaseApart) assertEquals("another", Files.readString(sibling));
		}
	}

	// ---- the fast check ----

	@Test
	void matchesActiveAcceptsTheConvergedTreeAndRejectsStrayEntries() throws Exception {
		ClientStorage storage = storage("matches");
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			ProjectionTestFixtures.converge(storage, cache, OLD);
			List<ActiveProjection.Row> rows = ProjectionTestFixtures.rows(storage, OLD);
			assertTrue(ActiveProjection.matchesActive(storage, rows, cache));

			Path outside = Files
					.writeString(temporaryDirectory.resolve("outside.jar"), "outside", StandardCharsets.UTF_8);
			Path strayLink = storage.activeDirectory().resolve("mods/stray.jar");
			Files.createSymbolicLink(strayLink, outside);
			assertFalse(ActiveProjection.matchesActive(storage, rows, cache), "a stray symlink is not the target tree");
			Files.delete(strayLink);
			Files.createDirectories(temporaryDirectory.resolve("outside-directory"));
			Files.createSymbolicLink(
					storage.activeDirectory().resolve("mods/stray-directory"),
					temporaryDirectory.resolve("outside-directory"));
			assertFalse(
					ActiveProjection.matchesActive(storage, rows, cache),
					"a stray directory link is not the target tree");
			Files.delete(storage.activeDirectory().resolve("mods/stray-directory"));

			Files.createDirectories(storage.activeDirectory().resolve("unneeded"));
			assertFalse(
					ActiveProjection.matchesActive(storage, rows, cache), "an extra directory is not the target tree");
			Files.delete(storage.activeDirectory().resolve("unneeded"));

			Files.writeString(storage.activeDirectory().resolve("Thumbs.db"), "junk", StandardCharsets.UTF_8);
			assertFalse(ActiveProjection.matchesActive(storage, rows, cache), "junk is not the target tree");
			Files.delete(storage.activeDirectory().resolve("Thumbs.db"));
			assertTrue(ActiveProjection.matchesActive(storage, rows, cache));
			assertFalse(ActiveProjection.matchesActive(storage, List.of(), cache));
		}
	}

	private static Map<String, String> inodes(ClientStorage storage, Iterable<String> paths) throws IOException {
		Map<String, String> inodes = new LinkedHashMap<>();
		for (String path : paths) {
			inodes.put(path, stat(storage.activePath(path)).fileKey());
		}
		return inodes;
	}

	private static FileCache.StatSnapshot stat(Path path) throws IOException {
		return FileCache.statSnapshot(path);
	}

	private static FileSystemException lock(Path path) {
		return new FileSystemException(
				path.toString(), null,
				"The process cannot access the file because it is being used by another process");
	}
}
