package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;

/** The projection marker document at its own surface: the clean bit, the fallback proof, and the migrated old shape. */
class ProjectionMarkerTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void anInstanceWithoutAMarkerIsCleanWithNoDigest() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		ProjectionMarker marker = ProjectionMarker.read(storage);
		assertFalse(marker.dirty());
		assertNull(marker.treeDigest());
		assertTrue(marker.fallback().isEmpty());
	}

	@Test
	void reenteringAConvergenceKeepsTheFirstFallbackAndTheTargetDigest() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		ProjectionMarker.Row first = new ProjectionMarker.Row("mods/a.jar", HashUtils.sha1("a".getBytes(StandardCharsets.UTF_8)), 1);
		ProjectionMarker.Row second = new ProjectionMarker.Row("mods/b.jar", HashUtils.sha1("b".getBytes(StandardCharsets.UTF_8)), 1);
		String target = ProjectionMarker.digest(List.of(second));

		ProjectionMarker.converging(storage, "one", List.of(first));
		ProjectionMarker again = ProjectionMarker.converging(storage, "two", List.of(second), target);

		assertEquals(List.of(first), ProjectionMarker.read(storage).fallback(), "the first fallback is the last complete tree");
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
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		ProjectionMarker.settled(storage, "tx");
		String before = Files.readString(storage.runtimeFile());
		ProjectionMarker.settled(storage, "tx");
		assertEquals(before, Files.readString(storage.runtimeFile()), "a replayed settle writes nothing");
	}

	@Test
	void aCleanMarkerCarryingAFallbackIsInvalid() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Files.createDirectories(storage.projectionStateFile().getParent());
		Files.writeString(storage.projectionStateFile(),
				"{\"schemaVersion\":1,\"projection\":{\"dirty\":false,\"fallback\":[{\"path\":\"a\",\"sha1\":\"" + "0".repeat(40) + "\",\"size\":1}]}}");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
	}

	@Test
	void anUnknownEnumNameIsUnreadableInsteadOfDefaulting() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Files.createDirectories(storage.projectionStateFile().getParent());
		// Reading an effect we never wrote as RECORDED would restore a tree the marker did not name.
		Files.writeString(storage.projectionStateFile(),
				"{\"schemaVersion\":1,\"projection\":{\"dirty\":true,\"fallbackSource\":\"SOMETHING_ELSE\",\"fallback\":[]}}");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
	}

	@Test
	void readingNeverSetsTheDocumentAside() throws Exception {
		ClientStorage storage = UpdateTestFixtures.storage(temporaryDirectory);
		Files.createDirectories(storage.projectionStateFile().getParent());
		Files.writeString(storage.projectionStateFile(), "garbage");
		assertThrows(ProjectionMarker.UnreadableException.class, () -> ProjectionMarker.read(storage));
		assertTrue(Files.exists(storage.projectionStateFile()));
	}
}
