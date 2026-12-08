package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.storage.LogicalPath;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Detached observation: a same-size edit that restores its mtime is still seen, and the checkpoint misses it. */
class ProjectionObservationTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage storage() throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory);
	}

	// ---- detached observation ----

	private static final FileTime ORIGINAL = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));

	private static void detach(ClientStorage storage) throws Exception {
		byte[] bytes = "pack bytes".getBytes(StandardCharsets.UTF_8);
		String hash = UpdateTestFixtures.store(storage, bytes);
		var target = UpdateTestFixtures.target(storage, "mods/pack.jar", "mod", false, hash, bytes.length);
		storage.writeActiveState(
				new ActivePointer(
						target.document(), target.selection().intent(), null, ActivePointer.Detachment.DETACHED));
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
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertEquals(
					originalHash,
					InstanceTree.observe(storage, Set.of(key)).file(Root.PROJECTION, "", "config/pack.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			String editedHash = HashUtils.getHash(file);
			assertNotEquals(originalHash, editedHash);
			assertEquals(
					editedHash,
					InstanceTree.observe(storage, Set.of(key)).file(Root.PROJECTION, "", "config/pack.toml").sha1());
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
		storage.writeActiveState(new ActivePointer(target.document(), target.selection().intent()));
		Path file = storage.activePath("config/pack.toml");
		Files.createDirectories(file.getParent());
		Files.writeString(file, "one", StandardCharsets.UTF_8);
		Files.setLastModifiedTime(file, ORIGINAL);
		String originalHash = HashUtils.getHash(file);
		InstanceTree.Key key = new InstanceTree.Key(Root.PROJECTION, "", LogicalPath.normalize("config/pack.toml"));
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertEquals(
					originalHash,
					InstanceTree.observe(storage, Set.of(key)).file(Root.PROJECTION, "", "config/pack.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			assertEquals(
					HashUtils.getHash(file),
					InstanceTree.observe(storage, Set.of(key)).file(Root.PROJECTION, "", "config/pack.toml").sha1());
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
		try (FileCache cache = new FileCache(storage.fileCacheFile())) {
			assertEquals(
					originalHash,
					InstanceTree.observe(storage, Set.of(key)).file(Root.GAME_DIR, "", "config/server.toml").sha1());
			Files.writeString(file, "two", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, ORIGINAL);
			String editedHash = HashUtils.getHash(file);
			assertNotEquals(originalHash, editedHash);
			assertEquals(
					editedHash,
					InstanceTree.observe(storage, Set.of(key)).file(Root.GAME_DIR, "", "config/server.toml").sha1());
		}
	}
}
