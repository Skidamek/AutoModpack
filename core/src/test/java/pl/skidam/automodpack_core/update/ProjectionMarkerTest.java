package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.utils.HashUtils;

/** The runtime marker document: one fallback and digest per convergence, and anything unreadable is refused. */
class ProjectionMarkerTest {
	@TempDir
	Path temporaryDirectory;

	private ClientStorage storage() throws Exception {
		return ProjectionTestFixtures.storage(temporaryDirectory);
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
}
