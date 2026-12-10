package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.ApplyScenariosFixtures.E;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.update.ClientStateJournal;
import pl.skidam.automodpack_core.update.InstanceTree;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Receipt for what a long instance history costs every apply: the same small update timed on a fresh timeline and on
 * one of {@code timelineSnapshots} snapshots of {@code timelineFiles} tracked files, all present on disk.
 */
@Tag("bench")
class TimelineScaleBenchTest {
	private static final int FILES = Integer.getInteger("automodpack.bench.timelineFiles", 4000);
	private static final int SNAPSHOTS = Integer.getInteger("automodpack.bench.timelineSnapshots", 60);
	private static final int CHANGED_PER_SNAPSHOT = 20;
	private static final int RUNS = 5;
	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = ApplyScenariosFixtures.installEnvironment();
	}

	@AfterAll
	static void restoreEnvironment() {
		ApplyScenariosFixtures.restoreEnvironment(previousEnvironment);
	}

	@Test
	void applyCostWithALongTimeline() throws Exception {
		ClientScenario client = ClientScenario.open(temporaryDirectory);
		SelectedModpackTarget current = client.apply(client.pack("packaa1", packFiles("v0"), E));
		long fresh = medianApply(client, current);

		Map<String, String> content = new LinkedHashMap<>();
		for (int file = 0; file < FILES; file++) content.put(bulkPath(file), "v0");
		ClientStateJournal journal = ClientStateJournal.open(client.storage);
		for (int snapshot = 0; snapshot < SNAPSHOTS; snapshot++) {
			for (int change = 0; change < CHANGED_PER_SNAPSHOT; change++) {
				content.put(bulkPath((snapshot * CHANGED_PER_SNAPSHOT + change) % FILES), "s" + snapshot);
			}
			List<InstanceTree.TrackedFile> tracked = new ArrayList<>();
			content.forEach((path, value) -> {
				byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
				tracked.add(new InstanceTree.TrackedFile(Root.GAME_DIR, "", path, HashUtils.sha1(bytes), bytes.length));
			});
			journal.append(
					InstanceTree.of(journal.head().tree().identity(), tracked), ClientStateJournal.Kind.LIVE, "packaa1",
					"bench-" + snapshot);
		}
		for (var entry : content.entrySet()) client.write(entry.getKey(), entry.getValue());

		List<Long> opens = new ArrayList<>();
		for (int run = 0; run < RUNS; run++) {
			long start = System.nanoTime();
			ClientStateJournal.open(client.storage);
			opens.add((System.nanoTime() - start) / 1_000_000);
		}
		long longTimeline = medianApply(client, current);
		System.out.printf(
				Locale.ROOT, "timeline of %d snapshots x %d files: open %d ms; apply %d ms fresh, %d ms long%n",
				SNAPSHOTS, FILES, median(opens), fresh, longTimeline);
	}

	private static long medianApply(ClientScenario client, SelectedModpackTarget current) throws Exception {
		List<Long> times = new ArrayList<>();
		for (int run = 0; run < RUNS; run++) {
			long start = System.nanoTime();
			client.apply(client.next(current, packFiles("r" + run + "-" + start), E));
			times.add((System.nanoTime() - start) / 1_000_000);
		}
		return median(times);
	}

	private static long median(List<Long> values) {
		List<Long> sorted = new ArrayList<>(values);
		sorted.sort(Long::compare);
		return sorted.get(sorted.size() / 2);
	}

	private static String bulkPath(int file) {
		return String.format(Locale.ROOT, "config/bulk/f%05d.toml", file);
	}

	private static Map<String, String> packFiles(String version) {
		Map<String, String> files = new LinkedHashMap<>();
		files.put(E, "editable " + version);
		for (int file = 0; file < 50; file++) {
			files.put(String.format(Locale.ROOT, "config/pack/p%03d.toml", file), file % 5 == 0 ? version : "fixed");
		}
		return files;
	}
}
