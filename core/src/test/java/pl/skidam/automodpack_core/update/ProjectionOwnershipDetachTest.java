package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.fs.FileIntegrity;
import pl.skidam.automodpack_core.fs.ImmutableFiles;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Detaching an active projection copies shared CAS links without rehashing, batches parent directory forces, and leaves junctions alone. */
class ProjectionOwnershipDetachTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void detachCopiesEverySharedObjectOncePerDirectoryWithoutRehashingOrUnsealingTheStore() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Map<String, String> files = new LinkedHashMap<>();
		files.put("mods/alpha.jar", "alpha bytes");
		files.put("mods/beta.jar", "beta bytes");
		files.put("config/gamma.toml", "gamma bytes");
		files.put("config/sub/delta.toml", "delta bytes");
		List<ActiveProjection.Row> rows = ProjectionTestFixtures.rows(storage, files);
		FileCache cache = storage.identity().files;
		SelectedModpackTarget target = UpdateTestFixtures
				.target(storage, "mods/alpha.jar", "mod", false, rows.get(0).sha1(), rows.get(0).size());
		ActiveProjection.Result result = new ActiveProjection(storage, cache, null)
				.converge(rows, ActiveProjection.Hooks.NONE);
		assertTrue(result.converged(), String.valueOf(result.held()));
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));

		Path active = storage.activeDirectory();
		Path privateFile = active.resolve("config/private.toml");
		byte[] privateBytes = "private bytes".getBytes(StandardCharsets.UTF_8);
		Files.write(privateFile, privateBytes);
		Files.setLastModifiedTime(privateFile, FileTime.fromMillis(1_600_000_000_000L));
		cache.overwriteCache(privateFile, HashUtils.sha1(privateBytes));
		ImmutableFiles.protect(privateFile);
		assumeTrue(ImmutableFiles.isProtected(privateFile), "filesystem cannot enforce read-only files");

		Path outside = Files.createDirectory(temporaryDirectory.resolve("outside"));
		Path external = outside.resolve("external.bin");
		Files.writeString(external, "external bytes", StandardCharsets.UTF_8);
		ImmutableFiles.protect(external);
		Path junction = active.resolve("junction");
		try {
			Files.createSymbolicLink(junction, outside);
		} catch (UnsupportedOperationException | FileSystemException e) {
			assumeTrue(false, "symbolic links unavailable");
		}

		List<Path> filesToCheck = new ArrayList<>();
		for (ActiveProjection.Row row : rows) {
			Path file = active.resolve(row.path());
			Path object = storage.objectFile(row.sha1());
			assertTrue(FileIntegrity.sameInode(file, object), row.path() + " starts as a CAS hard link");
			assertTrue(ImmutableFiles.isProtected(file), row.path() + " starts sealed");
			filesToCheck.add(file);
		}
		for (ActiveProjection.Row row : rows) {
			assertTrue(Files.isRegularFile(active.resolve(row.path()), LinkOption.NOFOLLOW_LINKS));
		}

		FileCache.resetComputedHashCount();
		Map<Path, Integer> directoryForces = new LinkedHashMap<>();
		if (isLinux()) {
			Path recordingFile = temporaryDirectory.resolve("detach.jfr");
			try (Recording recording = new Recording()) {
				recording.enable("jdk.FileForce");
				recording.setDestination(recordingFile);
				recording.start();
				new ProjectionOwnership(storage).declareDetached(target.manifest().modpackId());
				recording.stop();
			}
			try (RecordingFile events = new RecordingFile(recordingFile)) {
				while (events.hasMoreEvents()) {
					RecordedEvent event = events.readEvent();
					if (!event.getEventType().getName().equals("jdk.FileForce")) continue;
					String path = event.getString("path");
					if (path == null) continue;
					Path forced = Path.of(path).toAbsolutePath().normalize();
					if (forced.getFileName() != null && Files.isDirectory(forced, LinkOption.NOFOLLOW_LINKS)) {
						directoryForces.merge(forced, 1, Integer::sum);
					}
				}
			}
		} else {
			new ProjectionOwnership(storage).declareDetached(target.manifest().modpackId());
		}

		assertEquals(
				0, FileCache.computedHashCount(),
				"warm detach resolves shared CAS links from the immutable tripwire without hashing");
		if (isLinux()) {
			List<Path> expectedDirectories = List.of(
					active.resolve("mods").toAbsolutePath().normalize(),
					active.resolve("config").toAbsolutePath().normalize(),
					active.resolve("config/sub").toAbsolutePath().normalize());
			Map<Path, Integer> projectionForces = new LinkedHashMap<>();
			for (Map.Entry<Path, Integer> entry : directoryForces.entrySet()) {
				if (entry.getKey().startsWith(active.toAbsolutePath().normalize())) {
					projectionForces.put(entry.getKey(), entry.getValue());
				}
			}
			assertEquals(expectedDirectories.size(), projectionForces.size(), "directory forces: " + projectionForces);
			for (Path directory : expectedDirectories) {
				assertEquals(1, projectionForces.get(directory), "parent directory " + directory + " forced once");
			}
		}

		for (int index = 0; index < rows.size(); index++) {
			ActiveProjection.Row row = rows.get(index);
			Path file = filesToCheck.get(index);
			Path object = storage.objectFile(row.sha1());
			assertFalse(FileIntegrity.sameInode(file, object), row.path() + " detached from CAS");
			assertTrue(ImmutableFiles.isProtected(object), row.path() + " CAS object stays sealed");
			assertFalse(ImmutableFiles.isProtected(file), row.path() + " detached copy is mutable");
			assertArrayEquals(
					files.get(row.path()).getBytes(StandardCharsets.UTF_8), Files.readAllBytes(file), row.path());
			assertTrue(FileIntegrity.matchesNamed(object, row.size(), row.sha1(), cache), row.path());
		}
		assertFalse(ImmutableFiles.isProtected(privateFile), "an unshared projection file loses its seal too");
		assertEquals("private bytes", Files.readString(privateFile, StandardCharsets.UTF_8));
		assertFalse(FileIntegrity.sameInode(external, storage.objectFile(rows.get(0).sha1())));
		assertTrue(
				ImmutableFiles.isProtected(external),
				"a junction directory is skipped, so its target file stays untouched");
	}

	@Test
	void detachFailsAndLeavesAnUnreadableFileProtected() throws Exception {
		ClientStorage storage = ProjectionTestFixtures.storage(temporaryDirectory);
		Path active = storage.activeDirectory();
		Files.createDirectories(active);
		Path file = active.resolve("unreadable.toml");
		Files.writeString(file, "unreadable", StandardCharsets.UTF_8);
		assumeTrue(
				Files.getFileAttributeView(file, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS) != null,
				"POSIX permissions unavailable");
		ImmutableFiles.protect(file);
		assumeTrue(ImmutableFiles.isProtected(file), "filesystem cannot enforce read-only files");
		Files.setPosixFilePermissions(file, Set.of());
		try {
			assertThrows(IOException.class, () -> new ProjectionOwnership(storage).declareDetached("unreadable-pack"));
			assertTrue(
					ImmutableFiles.isProtected(file),
					"an unreadable file whose shared status is unknown stays protected");
			assertFalse(storage.isDetached("unreadable-pack"));
		} finally {
			Files.setPosixFilePermissions(
					file, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
		}
	}

	private static boolean isLinux() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");
	}
}
