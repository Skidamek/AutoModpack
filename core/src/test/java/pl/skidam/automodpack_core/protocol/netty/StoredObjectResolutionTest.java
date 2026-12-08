package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;

/** Hosted object key resolution and its symlink and directory guards. */
class StoredObjectResolutionTest extends HttpContractFixtures {
	@Test
	void storedObjectsResolveThroughCaseInsensitiveSha1Keys() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication first = publish(store, "first");
		server = hosted(store, first);
		String firstHash = hash(first);
		Path projection = tempDir.resolve("host-generations").resolve("current-projection.json");
		assertEquals(
				DataRootResolver.objectFile(store.objectRoot(), firstHash),
				server.getPath(firstHash.toUpperCase(Locale.ROOT)).orElseThrow());
		assertEquals(projection, server.getPath(GenerationHosting.HEAD_DOCUMENT_KEY).orElseThrow());
		assertEquals(
				tempDir.resolve("host-generations").resolve("journal.jsonl"),
				server.getPath(GenerationHosting.JOURNAL_KEY).orElseThrow());
		GenerationStore.Publication second = publish(store, "second");
		server.replacePaths(second.hostingPaths());
		assertEquals(
				DataRootResolver.objectFile(store.objectRoot(), hash(second)),
				server.getPath(hash(second)).orElseThrow());
		assertTrue(server.getPath(firstHash).isEmpty());
		assertTrue(Files.exists(projection));
	}

	@Test
	void rejectsInvalidKeysMissingObjectsAndDirectories() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication publication = publish(store, "content");
		server = hosted(store, publication);
		String valid = hash(publication);
		Path objects = store.objectRoot();
		assertTrue(server.getPath(" ").isEmpty());
		assertTrue(server.getPath(valid.substring(1)).isEmpty());
		assertTrue(server.getPath(valid + "0").isEmpty());
		assertTrue(server.getPath("g".repeat(40)).isEmpty());
		assertTrue(server.getPath("../" + valid).isEmpty());
		assertTrue(server.getPath(valid + "/child").isEmpty());
		assertTrue(server.getPath("a".repeat(40)).isEmpty());
		String orphanKey = "d".repeat(40);
		Files.writeString(objects.resolve(orphanKey), "orphan", StandardCharsets.UTF_8);
		assertTrue(server.getPath(orphanKey).isEmpty());
		String directoryKey = "c".repeat(40);
		Files.createDirectory(objects.resolve(directoryKey));
		assertTrue(server.getPath(directoryKey).isEmpty());
	}

	@Test
	void rejectsSymlinks() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication publication = publish(store, "content");
		server = hosted(store, publication);
		String valid = hash(publication);
		Path objects = store.objectRoot();
		String symlinkKey = "b".repeat(40);
		Path target = tempDir.resolve("symlink-target");
		Files.writeString(target, "not an object", StandardCharsets.UTF_8);
		try {
			Files.createSymbolicLink(objects.resolve(symlinkKey), target);
		} catch (IOException | UnsupportedOperationException | SecurityException e) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + e);
		}
		assertTrue(server.getPath(symlinkKey).isEmpty());
		server.replacePaths(new GenerationHosting(Map.of(symlinkKey, objects.resolve(symlinkKey))));
		assertTrue(server.getPath(valid).isEmpty());
		assertTrue(server.getPath(symlinkKey).isEmpty());
	}
}
