package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.InstanceTree.TrackedFile;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Timeline snapshots are unique state that outlives the process that wrote them: a settled snapshot owns its blobs
 * durably, so another instance sharing the data root keeps them after the writer's lease dies.
 */
class TimelineSnapshotOwnershipTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aSnapshotSettledByAnotherInstanceSurvivesCollectionAfterThatInstanceExits() throws Exception {
		Path sharedData = temporaryDirectory.resolve("shared-data");
		Path gameA = temporaryDirectory.resolve("a-game");
		Path gameB = temporaryDirectory.resolve("b-game");
		ClientStorage a = TestDataRoot.open(gameA, sharedData);
		Files.createDirectories(a.modsDirectory());
		String orphan = store(a, "orphan-object");
		Path childLog = temporaryDirectory.resolve("snapshot-child.log");
		Process child = new ProcessBuilder(
				ChildJvm.command(), "-Xmx128m", "-cp", ChildJvm.classpath(), TimelineSnapshotChild.class.getName(),
				gameB.toString(), sharedData.toString()).redirectErrorStream(true)
				.redirectOutput(childLog.toFile())
				.start();
		assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the snapshot child process timed out");
		assertEquals(0, child.exitValue(), () -> "the snapshot child failed:\n" + readIfPresent(childLog));

		String snapshotted = HashUtils.sha1(TimelineSnapshotChild.SNAPSHOT_CONTENT.getBytes(StandardCharsets.UTF_8));
		// Only the timeline snapshot and the shared store hold the live file's bytes now.
		Files.deleteIfExists(gameB.resolve(TimelineSnapshotChild.SNAPSHOT_PATH));
		ClientObjectStore.PruneResult pruned = ClientObjectStore.pruneUnreachableObjects(a);
		assertFalse(Files.exists(a.objectFile(orphan), LinkOption.NOFOLLOW_LINKS), "collection reclaimed the orphan");
		assertTrue(
				Files.exists(a.objectFile(snapshotted), LinkOption.NOFOLLOW_LINKS),
				"collection in a second instance kept the exited instance's settled snapshot blob " + snapshotted
						+ " (collection deleted " + pruned.deletedObjectCount() + " objects)");

		ClientStorage b = TestDataRoot.open(gameB, sharedData);
		for (ClientStateJournal.Snapshot snapshot : ClientStateJournal.open(b).entries()) {
			for (TrackedFile file : snapshot.tree().instanceFiles()) {
				assertTrue(
						Files.exists(b.objectFile(file.sha1()), LinkOption.NOFOLLOW_LINKS),
						"snapshot " + snapshot.seq() + " references a missing object " + file.sha1());
			}
		}
		UpdateTestFixtures.restore(b, 1);
		assertEquals(
				TimelineSnapshotChild.SNAPSHOT_CONTENT,
				Files.readString(gameB.resolve(TimelineSnapshotChild.SNAPSHOT_PATH), StandardCharsets.UTF_8));
	}

	private static String readIfPresent(Path file) {
		try {
			return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8) : "no output";
		} catch (Exception e) {
			return e.toString();
		}
	}
}
