package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pl.skidam.automodpack_core.update.ClientStoreFixtures.store;

import java.io.File;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.RetentionPolicy;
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
				javaCommand(), "-Xmx128m", "-cp", testClasspath(), TimelineSnapshotChild.class.getName(),
				gameB.toString(), sharedData.toString()).redirectErrorStream(true)
				.redirectOutput(childLog.toFile())
				.start();
		assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the snapshot child process timed out");
		assertEquals(0, child.exitValue(), () -> "the snapshot child failed:\n" + readIfPresent(childLog));

		String snapshotted = HashUtils.sha1(TimelineSnapshotChild.SNAPSHOT_CONTENT.getBytes(StandardCharsets.UTF_8));
		// Only the timeline snapshot and the shared store hold the live file's bytes now.
		Files.deleteIfExists(gameB.resolve(TimelineSnapshotChild.SNAPSHOT_PATH));
		ClientObjectStore.PruneResult pruned = ClientObjectStore
				.pruneUnreachableObjects(a, RetentionPolicy.newest(RetentionPolicy.PACK_VERSIONS));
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
		StateHistory.checkout(b, 1);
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

	private static String javaCommand() {
		boolean windows = System.getProperty("os.name").startsWith("Windows");
		return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
	}

	private static String testClasspath() {
		LinkedHashSet<String> entries = new LinkedHashSet<>();
		String systemPath = System.getProperty("java.class.path");
		if (systemPath != null) Collections.addAll(entries, systemPath.split(File.pathSeparator));
		ClassLoader loader = TimelineSnapshotOwnershipTest.class.getClassLoader();
		while (loader != null) {
			if (loader instanceof URLClassLoader urls) {
				for (URL url : urls.getURLs()) {
					if (!"file".equals(url.getProtocol())) continue;
					try {
						entries.add(Path.of(url.toURI()).toString());
					} catch (Exception ignored) {
						// Not a local classpath entry: the child only needs the file URLs.
					}
				}
			}
			loader = loader.getParent();
		}
		return String.join(File.pathSeparator, entries);
	}
}
