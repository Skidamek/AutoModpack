package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.DurableFiles;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.JsonLines;

class ClientStateJournalMigrationTest {
	private static final int SNAPSHOTS = 2_000;
	private static final int FILES = 300;

	@TempDir
	Path temporaryDirectory;

	/**
	 * The old migration held every migrated tree, a second snapshot list, the whole journal text, and its bytes before
	 * replacing the file. A 96 MB child heap is far below that peak but comfortably above one tree plus a delta line, so
	 * this only passes when the rewrite streams. The reference journal comes from the old full rewrite itself.
	 */
	@Test
	void migratesALongTimelineIdenticallyInABoundedHeap() throws Exception {
		ClientStorage fixtureStorage = TestDataRoot.open(temporaryDirectory.resolve("fixture-game"), temporaryDirectory.resolve("fixture-data"));
		writeRc7Timeline(fixtureStorage);
		Path reference = writesTheOldFullRewrite(fixtureStorage, temporaryDirectory.resolve("reference"));

		Path staging = temporaryDirectory.resolve("staging");
		Files.createDirectories(staging);
		Path stagedJournal = staging.resolve("journal.jsonl");
		Path stagedTrees = staging.resolve("trees");
		Files.move(fixtureStorage.stateHistoryJournalFile(), stagedJournal);
		Files.move(fixtureStorage.stateHistoryTreesDirectory(), stagedTrees);

		Path childGame = temporaryDirectory.resolve("child-game");
		Path childData = temporaryDirectory.resolve("child-data");
		Process process = new ProcessBuilder(javaCommand(), "-Xmx96m", "-cp", testClasspath(), Rc7MigrationSmallHeap.class.getName(), childGame.toString(), childData.toString(),
				stagedJournal.toString(), stagedTrees.toString()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		assertEquals(0, process.waitFor(), () -> "The streaming migration did not finish in a 96 MB heap:\n" + output);

		Path migrated = childGame.resolve(StoragePaths.CLIENT_STATE_HISTORY_DIR).resolve("journal.jsonl");
		assertArrayEquals(Files.readAllBytes(reference), Files.readAllBytes(migrated), "The streamed timeline must match the full rewrite byte for byte");
	}

	/** A failure after some snapshots are already streamed must leave the rc.7 timeline and every tree exactly as they were. */
	@Test
	void aFailureBeforeTheReplaceLeavesTheRc7TimelineUntouched() throws Exception {
		ClientStorage storage = TestDataRoot.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		String first = writeRc7Tree(storage, rc7Tree("mods/first.jar", 0));
		String unreadable = HashUtils.sha1("unreadable-tree".getBytes(StandardCharsets.UTF_8));
		Files.createDirectories(storage.stateHistoryTreeFile(unreadable));
		String journal = rc7Line(1, first) + rc7Line(2, unreadable);
		writeRc7Journal(storage, journal);

		assertThrows(IOException.class, () -> ClientStateJournal.migrateRc7(storage));

		assertEquals(journal, Files.readString(storage.stateHistoryJournalFile(), StandardCharsets.UTF_8));
		assertTrue(Files.isRegularFile(storage.stateHistoryTreeFile(first)));
		assertTrue(Files.isDirectory(storage.stateHistoryTreeFile(unreadable)));
		try (var listing = Files.list(storage.stateHistoryJournalFile().getParent())) {
			assertFalse(listing.anyMatch(path -> path.getFileName().toString().endsWith(DurableFiles.TEMPORARY_SUFFIX)), "A failed rewrite leaves no temporary behind");
		}
	}

	private static void writeRc7Timeline(ClientStorage storage) throws IOException {
		Files.createDirectories(storage.stateHistoryTreesDirectory());
		Files.createDirectories(storage.stateHistoryJournalFile().getParent());
		List<ClientStorageJsons.InstanceTreeFields.FileFields> rows = new ArrayList<>(FILES);
		for (int index = 0; index < FILES; index++) rows.add(fileRow(index, 0));
		StringBuilder journal = new StringBuilder(SNAPSHOTS * 200);
		for (int snapshot = 1; snapshot <= SNAPSHOTS; snapshot++) {
			rows.set((snapshot * 2) % FILES, fileRow((snapshot * 2) % FILES, snapshot));
			rows.set((snapshot * 2 + 1) % FILES, fileRow((snapshot * 2 + 1) % FILES, snapshot));
			ClientStorageJsons.InstanceTreeFields tree = new ClientStorageJsons.InstanceTreeFields();
			tree.activeModpackId = "";
			tree.contentToken = "";
			tree.detached = false;
			tree.tombstones = List.of();
			tree.files = List.copyOf(rows);
			String compact = ConfigTools.COMPACT.toJson(tree);
			String name = HashUtils.sha1(compact);
			Files.writeString(storage.stateHistoryTreeFile(name), compact, StandardCharsets.UTF_8);
			journal.append(rc7Line(snapshot, name));
		}
		Files.writeString(storage.stateHistoryJournalFile(), journal, StandardCharsets.UTF_8);
	}

	/** The migration as it ran before streaming: read every tree, then hand the full list to {@code replaceAll}. */
	private static Path writesTheOldFullRewrite(ClientStorage storage, Path referenceRoot) throws Exception {
		List<ClientStorageJsons.SnapshotFields> lines = JsonLines.read(storage.stateHistoryJournalFile(), "instance timeline", line -> {
			ClientStorageJsons.SnapshotFields fields = ConfigTools.COMPACT.fromJson(line, ClientStorageJsons.SnapshotFields.class);
			if (fields == null) throw new IllegalArgumentException("Snapshot is missing");
			return fields;
		}, true);
		List<Snapshot> migrated = new ArrayList<>(lines.size());
		for (ClientStorageJsons.SnapshotFields fields : lines) {
			InstanceTree tree = InstanceTree.readRc7(storage, fields.treeSha1);
			migrated.add(new Snapshot(fields.seq, ClientStateJournal.NO_PARENT, tree.sha1(), Kind.valueOf(fields.kind), fields.modpackId, fields.transactionId, Instant.parse(fields.createdAt), tree));
		}
		ClientStorage referenceStorage = TestDataRoot.open(referenceRoot.resolve("game"), referenceRoot.resolve("data"));
		ClientStateJournal.open(referenceStorage).replaceAll(migrated);
		return referenceStorage.stateHistoryJournalFile();
	}

	private static ClientStorageJsons.InstanceTreeFields.FileFields fileRow(int index, int version) {
		String path = "mods/mod-" + index + ".jar";
		ClientStorageJsons.InstanceTreeFields.FileFields row = new ClientStorageJsons.InstanceTreeFields.FileFields();
		row.root = Root.GAME_DIR.name();
		row.overlayPackId = "";
		row.path = path;
		row.sha1 = HashUtils.sha1((path + "#" + version).getBytes(StandardCharsets.UTF_8));
		row.size = version + 1;
		return row;
	}

	private static String rc7Tree(String path, int version) {
		return "{\"activeModpackId\":\"\",\"contentToken\":\"\",\"detached\":false,\"tombstones\":[],\"files\":[{\"root\":\"GAME_DIR\",\"overlayPackId\":\"\",\"path\":\"" + path
				+ "\",\"sha1\":\"" + HashUtils.sha1((path + "#" + version).getBytes(StandardCharsets.UTF_8)) + "\",\"size\":1}]}";
	}

	private static String writeRc7Tree(ClientStorage storage, String compact) throws IOException {
		String name = HashUtils.sha1(compact);
		Path file = storage.stateHistoryTreeFile(name);
		Files.createDirectories(file.getParent());
		Files.writeString(file, compact, StandardCharsets.UTF_8);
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

	private static String javaCommand() {
		boolean windows = System.getProperty("os.name").startsWith("Windows");
		return Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
	}

	private static String testClasspath() {
		LinkedHashSet<String> entries = new LinkedHashSet<>();
		String systemPath = System.getProperty("java.class.path");
		if (systemPath != null) Collections.addAll(entries, systemPath.split(File.pathSeparator));
		ClassLoader loader = ClientStateJournalMigrationTest.class.getClassLoader();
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
