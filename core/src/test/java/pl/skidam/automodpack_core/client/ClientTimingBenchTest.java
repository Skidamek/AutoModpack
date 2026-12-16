package pl.skidam.automodpack_core.client;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.bench.BenchFork;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.ScreenService;

/**
 * Opt-in client timings over a pack of 300 jars and 1500 configs with 20 generations, each changing 2 jars and 5
 * configs. Phases, each in a fresh JVM: storage open on an empty and on a populated client, first install, every
 * update, the no-change launch decision, the join verdict, and the pack history view. Run with
 * {@code ./gradlew :core:test -Pinclude.bench --tests '*ClientTimingBenchTest'}.
 */
@Tag("bench")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class ClientTimingBenchTest {
	private static final String PACK = "benchpk";
	private static final int MODS = 300;
	private static final int CONFIGS = 1500;
	private static final int GENERATIONS = 20;

	@TempDir
	Path temporaryDirectory;

	@Test
	void timesClientOpenUpdateLaunchJoinAndHistory() throws Exception {
		Path directory = BenchFork.directory(temporaryDirectory, "client");
		BenchFork.run(ClientTimingBenchTest.class, directory, "install", directory.toString());
		for (int run = 0; run < 3; run++) {
			BenchFork.run(ClientTimingBenchTest.class, directory, "boot", directory.toString());
		}
		BenchFork.run(ClientTimingBenchTest.class, directory, "history", directory.toString());
		System.out.print(BenchFork.results(directory));
	}

	public static void main(String[] args) throws Exception {
		String phase = args[0];
		Path directory = Path.of(args[1]);
		TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
		ScreenManager.install(new ScreenService() {
		});
		long start = System.nanoTime();
		ClientScenario client = ClientScenario.open(directory);
		BenchFork.record(directory, phase.equals("install") ? "open-empty" : "open", start, "");
		if (phase.equals("history")) {
			PackWorkspace workspace = new PackWorkspace(
					() -> client.storage, InstalledPacks.ServerNames.NONE, Runnable::run, failure -> {});
			for (int run = 0; run < 3; run++) {
				start = System.nanoTime();
				PackWorkspace.HistoryView view = workspace.history(PACK);
				BenchFork.record(directory, "history", start, view.restorableSeqs().size() + " restorable");
			}
			System.exit(0);
		}
		SelectedModpackTarget target = null;
		for (int generation = 0; generation < GENERATIONS; generation++) {
			target = TestPacks.generation(
					client.storage, PACK, "fabric", "0.16.0", "1.20.1", files(generation), Set.of(), target,
					TestPacks.CREATED.plusSeconds(generation + 1));
			if (phase.equals("install")) {
				start = System.nanoTime();
				client.apply(target);
				BenchFork.record(directory, generation == 0 ? "install" : "update", start, "generation " + generation);
			}
		}
		if (phase.equals("boot")) {
			ModpackSync sync = new ModpackSync(client.storage, client.loader);
			SelectedModpackTarget current = target;
			start = System.nanoTime();
			try (ModpackUpdater updater = new ModpackUpdater(
					client.storage, client.loader, current, ModpackUpdater.Source.offline())) {
				PackSession.LaunchDecision decision = updater
						.decideLaunch(false, true, () -> sync.verdict(current, connection()).needsWork());
				BenchFork.record(directory, "launch", start, decision.action());
			}
			start = System.nanoTime();
			ModpackSync.Verdict verdict = sync.verdict(current, connection());
			BenchFork.record(directory, "join", start, "needsWork=" + verdict.needsWork());
		}
		System.exit(0);
	}

	/** Generation g changes 2 jars and 5 configs of generation g-1; contents are deterministic per file and revision. */
	private static Map<String, String> files(int generation) {
		Map<String, String> files = new LinkedHashMap<>();
		for (int i = 0; i < MODS; i++) {
			Random random = new Random(i * 1_000_003L + revision(i, generation, 2, MODS));
			files.put(
					String.format(Locale.ROOT, "mods/mod-%03d.jar", i), text(random, 20_000 + random.nextInt(180_000)));
		}
		for (int i = 0; i < CONFIGS; i++) {
			Random random = new Random(7_000_000L + i * 1_000_003L + revision(i, generation, 5, CONFIGS));
			files.put(
					String.format(Locale.ROOT, "config/mod%03d/settings-%04d.toml", i % 200, i),
					text(random, 500 + random.nextInt(8_000)));
		}
		return files;
	}

	/** How many of generations 1..g touched file i, when generation k touches files k*perGeneration onward, wrapping. */
	private static int revision(int file, int generation, int perGeneration, int count) {
		int revision = 0;
		for (int k = 1; k <= generation; k++) {
			int first = (k * perGeneration) % count;
			for (int j = 0; j < perGeneration; j++) {
				if ((first + j) % count == file) revision++;
			}
		}
		return revision;
	}

	private static String text(Random random, int size) {
		char[] chars = new char[size];
		for (int i = 0; i < size; i++) chars[i] = (char) ('a' + random.nextInt(26));
		return new String(chars);
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		InetSocketAddress local = InetSocketAddress.createUnresolved("127.0.0.1", 25565);
		return new ConnectionJsons.ConnectionInfo(local, local, ModpackConnectionMode.HTTP, null);
	}
}
