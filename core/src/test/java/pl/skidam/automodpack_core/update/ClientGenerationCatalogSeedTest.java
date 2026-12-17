package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;

class ClientGenerationCatalogSeedTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void anInterruptedFirstBootSeedStaysUninitializedAndResumesOnTheNextBoot() throws Exception {
		ClientStorage storage = ClientStoreFixtures.storage(temporaryDirectory.resolve("interrupted-seed"));
		List<PackDocument> documents = new ArrayList<>();
		PackDocument parent = null;
		for (int index = 0; index < 3; index++) {
			String content = "seeded-" + index;
			String hash = ClientStoreFixtures.store(storage, content);
			GroupManifest.GroupFile file = new GroupManifest.GroupFile(content.length(), false, hash, null);
			GroupManifest.Group group = new GroupManifest.Group(
					"", "", "", GroupSelectionMode.REQUIRED, new TreeSet<>(), Set.of(),
					new TreeMap<>(Map.of("config/seeded.txt", file)));
			GroupManifest manifest = new GroupManifest(
					ClientStoreFixtures.FIRST_PACK, "seed", "", "", "", "", Map.of(),
					new TreeMap<>(Map.of("main", group)));
			PackDocument document = TestPacks.document(
					manifest, parent == null ? null : parent.ownershipLedger(), TestPacks.CREATED.plusSeconds(index));
			TestPacks.stageGeneration(storage, document);
			parent = document;
			documents.add(document);
		}
		// A pre-C8 boot left the mirror's journal and policies but no generation catalog directory.
		FileTrees.delete(storage.generationsDirectory());
		Path catalogDirectory = storage.generationPackDirectory(ClientStoreFixtures.FIRST_PACK);
		Path marker = catalogDirectory.resolve(".initialized");
		assertFalse(Files.exists(catalogDirectory));

		AtomicInteger seedSteps = new AtomicInteger();
		ClientGenerationCatalog interrupted = new ClientGenerationCatalog(storage, generation -> {
			assertFalse(Files.exists(marker), "the initialized marker must not exist before the whole seed completes");
			if (seedSteps.incrementAndGet() == 1) throw new IOException("simulated kill mid-seed");
		});
		assertThrows(IOException.class, interrupted::initializeExisting);
		assertFalse(Files.exists(marker), "the interrupted seed must leave the catalog uninitialized");
		List<Path> partialRecords = records(catalogDirectory);
		assertEquals(1, partialRecords.size(), "one seeded record is durable before the interruption");
		byte[] partialBytes = Files.readAllBytes(partialRecords.get(0));

		ClientGenerationCatalog resumed = new ClientGenerationCatalog(
				storage, generation -> assertFalse(
						Files.exists(marker), "the initialized marker must wait for the last seed record"));
		resumed.initializeExisting();
		assertTrue(Files.isRegularFile(marker), "the completed seed writes the initialized marker");
		List<Path> completedRecords = records(catalogDirectory);
		assertEquals(documents.size(), completedRecords.size(), "resuming writes every witnessed generation");
		assertTrue(completedRecords.containsAll(partialRecords));
		assertArrayEquals(
				partialBytes, Files.readAllBytes(partialRecords.get(0)),
				"resuming never rewrites the already seeded record");
		assertEquals(
				documents.stream().map(PackDocument::policySha1).toList(),
				new ClientGenerationCatalog(storage).generations(ClientStoreFixtures.FIRST_PACK)
						.stream()
						.map(ClientGenerationCatalog.RetainedGeneration::policySha1)
						.toList());
	}

	private static List<Path> records(Path directory) throws IOException {
		try (Stream<Path> paths = Files.list(directory)) {
			return paths.filter(path -> path.getFileName().toString().endsWith(".json")).sorted().toList();
		}
	}
}
