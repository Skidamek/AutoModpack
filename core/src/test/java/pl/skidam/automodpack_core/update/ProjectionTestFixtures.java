package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import pl.skidam.automodpack_core.fs.FileCache;

/** The projection suites' harness: one tree as CAS rows, one staged swap, and directory snapshots. */
final class ProjectionTestFixtures {
	private ProjectionTestFixtures() {}

	static ClientStorage storage(Path temporaryDirectory) throws Exception {
		return UpdateTestFixtures.storage(temporaryDirectory);
	}

	static List<StagedProjection.Row> rows(ClientStorage storage, Map<String, String> files) throws Exception {
		List<StagedProjection.Row> rows = new ArrayList<>();
		for (var entry : new TreeMap<>(files).entrySet()) {
			byte[] bytes = entry.getValue().getBytes(StandardCharsets.UTF_8);
			rows.add(new StagedProjection.Row(entry.getKey(), UpdateTestFixtures.store(storage, bytes), bytes.length));
		}
		return rows;
	}

	static StagedProjection.StageResult stage(ClientStorage storage, FileCache cache, Map<String, String> files)
			throws Exception {
		return new StagedProjection(storage, cache, null).stage(rows(storage, files), StagedProjection.Hooks.NONE);
	}

	/** Every regular file under {@code root} by its slash-joined relative path. */
	static Map<String, String> files(Path root) throws IOException {
		Map<String, String> files = new TreeMap<>();
		if (!Files.exists(root)) return files;
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path path : walk.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).toList()) {
				files.put(root.relativize(path).toString().replace('\\', '/'), Files.readString(path));
			}
		}
		return files;
	}

	static Map<String, String> tree(ClientStorage storage) throws IOException {
		return files(storage.activeDirectory());
	}

	static List<String> names(Path directory) throws IOException {
		try (Stream<Path> list = Files.list(directory)) {
			return list.map(path -> path.getFileName().toString()).sorted().toList();
		}
	}
}
