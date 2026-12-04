package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.utils.HashUtils;

class StateHistoryPruneTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void autoPruneKeepsEveryObjectNamedByFailedRc7Evidence() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String liveHash = store(storage, "live");
		String usableEvidenceHash = store(storage, "only-in-usable-evidence-tree");
		String unparseableEvidenceHash = store(storage, "only-in-unparseable-evidence-tree");

		String liveTree = writeRc7Tree(storage, rc7Tree("mods/live.jar", liveHash, "live".length()));
		String evidenceTreeName = hash("evidence-tree-name");
		Files.writeString(storage.stateHistoryTreeFile(evidenceTreeName), ConfigTools.GSON.toJson(JsonParser.parseString(rc7Tree("mods/evidence.jar", usableEvidenceHash, 5))),
				StandardCharsets.UTF_8);
		String unparseableTreeName = hash("unparseable-tree-name");
		Files.writeString(storage.stateHistoryTreeFile(unparseableTreeName), "{\"files\":[{\"sha1\":\"" + unparseableEvidenceHash + "\"}", StandardCharsets.UTF_8);
		writeRc7Journal(storage, rc7Line(1, liveTree) + rc7Line(2, evidenceTreeName) + rc7Line(3, unparseableTreeName));

		ClientStateJournal.migrateRc7(storage);

		List<Path> evidence;
		try (Stream<Path> listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			evidence = listing.filter(path -> path.getFileName().toString().startsWith("rc7-timeline.corrupt-")).toList();
		}
		assertEquals(1, evidence.size());
		assertTrue(Files.isRegularFile(evidence.get(0).resolve(storage.stateHistoryJournalFile().getFileName())));
		assertTrue(Files.isRegularFile(evidence.get(0).resolve(storage.stateHistoryTreesDirectory().getFileName()).resolve(evidenceTreeName)));

		StateHistory.autoPrune(storage);

		assertTrue(Files.exists(storage.objectFile(liveHash)));
		assertTrue(Files.exists(storage.objectFile(usableEvidenceHash)), "The evidence tree's object was pruned");
		assertTrue(Files.exists(storage.objectFile(unparseableEvidenceHash)), "The unparseable evidence's object was pruned");
		Set<String> referenced = ClientObjectStore.referencedHashes(storage);
		assertTrue(referenced.containsAll(Set.of(liveHash, usableEvidenceHash, unparseableEvidenceHash)), "Evidence hashes must stay pinned: " + referenced);
		assertTrue(Files.exists(evidence.get(0)), "Pruning never removes evidence");
	}

	@Test
	void autoPruneKeepsEveryObjectNamedByACorruptLiveJournalFile() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String evidenceHash = store(storage, "only-in-corrupt-live-journal");
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		String corrupt = "{\"schemaVersion\":3,\"seq\":1,\"parentSeq\":0,\"treeSha1\":\"" + hash("tree") + "\",\"kind\":\"LIVE\",\"transactionId\":\"txn\","
				+ "\"createdAt\":\"2026-09-18T00:00:00Z\",\"tree\":{\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"mods/evidence.jar\",\"sha1\":\""
				+ evidenceHash + "\",\"size\":1}]}}\n{}\n";
		Files.writeString(storage.stateHistoryJournalFile(), corrupt, StandardCharsets.UTF_8);

		StateHistory.autoPrune(storage, Instant.now());

		assertTrue(ClientObjectStore.referencedHashes(storage).contains(evidenceHash));
		assertTrue(Files.exists(storage.objectFile(evidenceHash)), "The corrupt journal file's object was pruned");
		try (Stream<Path> listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			assertTrue(listing.anyMatch(path -> path.getFileName().toString().startsWith(storage.stateHistoryJournalFile().getFileName() + ".corrupt-")), "The corrupt journal stays as evidence");
		}
	}

	private static String rc7Tree(String path, String hash, long size) {
		return "{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"" + path
				+ "\",\"sha1\":\"" + hash + "\",\"size\":" + size + "}]}";
	}

	private static String writeRc7Tree(ClientStorage storage, String compact) throws IOException {
		String name = HashUtils.sha1(compact);
		Path file = storage.stateHistoryTreeFile(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, ConfigTools.GSON.toJson(JsonParser.parseString(compact)), StandardCharsets.UTF_8);
		return name;
	}

	private static String rc7Line(long seq, String treeSha1) {
		return "{\"seq\":" + seq + ",\"parentSeq\":" + (seq - 1) + ",\"treeSha1\":\"" + treeSha1 + "\",\"kind\":\"UPDATE\",\"modpackId\":\"\",\"transactionId\":\"txn-" + seq
				+ "\",\"createdAt\":\"2026-09-18T00:00:00Z\"}\n";
	}

	private static void writeRc7Journal(ClientStorage storage, String text) throws IOException {
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		Files.writeString(storage.stateHistoryJournalFile(), text, StandardCharsets.UTF_8);
	}

	private static String hash(String text) {
		return HashUtils.sha1(text.getBytes(StandardCharsets.UTF_8));
	}

	private static String store(ClientStorage storage, String text) throws Exception {
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		String hash = HashUtils.sha1(bytes);
		ClientObjectStore.storeObject(storage, hash, bytes);
		return hash;
	}
}
