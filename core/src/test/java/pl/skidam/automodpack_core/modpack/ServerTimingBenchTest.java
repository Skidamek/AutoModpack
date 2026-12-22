package pl.skidam.automodpack_core.modpack;

import static pl.skidam.automodpack_core.storage.StoragePaths.HOST_MODPACK_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_DIR;
import static pl.skidam.automodpack_core.storage.StoragePaths.WAITING_MUSIC_FILE;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import pl.skidam.automodpack_core.bench.BenchFork;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.ModpackCandidateScanner;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;

/**
 * Opt-in server timings over a large community pack shape: 300 jars (about 700 MB) and 1500 configs. Phases: cold first
 * publish, a restart publish then a warm no-change rescan, a one-mod update, loading the last generation, and a first and
 * repeat HTTP export, each in a fresh JVM. Platforms are stubbed, so network and murmur lookups are not in these numbers.
 * Run with {@code ./gradlew :core:test -Pinclude.bench --tests '*ServerTimingBenchTest'}.
 */
@Tag("bench")
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class ServerTimingBenchTest extends ServerGenerationFixtures {
	private static final int MODS = 300;
	private static final int CONFIGS = 1500;

	@Test
	void timesServerPublicationPhases() throws Exception {
		Path directory = BenchFork.directory(tempDir, "server");
		generate(directory);
		for (String phase : List.of("cold", "restart", "loadlast", "touch1", "export")) {
			BenchFork.run(ServerTimingBenchTest.class, directory, phase, directory.toString());
		}
		System.out.print(BenchFork.results(directory));
	}

	public static void main(String[] args) throws Exception {
		String phase = args[0];
		Path directory = Path.of(args[1]);
		Path serverRoot = directory.resolve("server");
		ServerTimingBenchTest fixtures = new ServerTimingBenchTest();
		fixtures.tempDir = directory;
		try (Runtime runtime = fixtures.new Runtime(config())) {
			if (phase.equals("touch1")) {
				writeMod(
						serverRoot.resolve(HOST_MODPACK_DIR).resolve("main/mods/mod-007.jar"), 7, 1_500_000,
						new Random());
			}
			ModpackExecutor executor = executor(serverRoot);
			long start = System.nanoTime();
			switch (phase) {
				case "cold", "touch1" -> BenchFork.record(directory, phase, start, outcome(executor.publish()));
				case "restart" -> {
					BenchFork.record(directory, phase, start, outcome(executor.publish()));
					start = System.nanoTime();
					BenchFork.record(directory, "warm", start, outcome(executor.publish()));
				}
				case "loadlast" -> BenchFork.record(directory, phase, start, outcome(executor.loadLast()));
				case "export" -> {
					Path target = directory.resolve("export");
					BenchFork.record(directory, "export-first", start, outcome(executor.exportHttp(target, false)));
					start = System.nanoTime();
					BenchFork.record(directory, "export-again", start, outcome(executor.exportHttp(target, false)));
				}
				default -> throw new IllegalArgumentException(phase);
			}
			executor.stop();
		}
		System.exit(0);
	}

	private static String outcome(Object result) {
		return result.getClass().getSimpleName();
	}

	/** The production executor wiring with the platform lookup stubbed out. */
	private static ModpackExecutor executor(Path serverRoot) {
		DataRootResolver.Location location = DataRootResolver.resolve(serverRoot);
		GenerationStore store = new GenerationStore(
				serverRoot.resolve(SERVER_DIR), location.layout().objectsDirectory(), location,
				serverRoot.resolve(HOST_MODPACK_DIR).resolve(WAITING_MUSIC_FILE));
		ThreadPoolExecutor creation = (ThreadPoolExecutor) Executors.newFixedThreadPool(
				Math.max(1, ManagementFactory.getOperatingSystemMXBean().getAvailableProcessors() * 2));
		ModpackExecutor.Deps deps = new ModpackExecutor.Deps(
				store, new ModpackCandidateScanner()::scan, creation, hosting -> {}, ServerConfigStore::installed,
				() -> null, PlatformSourceLookup.none(), () -> PackOwnedFiles.NONE,
				new SigningKeyStore(serverRoot.resolve(StoragePaths.SIGNING_KEY_FILE)));
		return new ModpackExecutor(
				serverRoot, serverRoot.resolve(HOST_MODPACK_DIR), serverRoot.resolve(SERVER_DIR), deps);
	}

	/** 60% small, 30% medium, and 10% large jars, sized like a large community pack, plus small TOML configs. */
	private static void generate(Path directory) throws IOException {
		Path group = directory.resolve("server").resolve(HOST_MODPACK_DIR).resolve("main");
		Random random = new Random(42);
		for (int i = 0; i < MODS; i++) {
			writeMod(group.resolve(String.format(Locale.ROOT, "mods/mod-%03d.jar", i)), i, modSize(random), random);
		}
		for (int i = 0; i < CONFIGS; i++) {
			Path config = group.resolve(String.format(Locale.ROOT, "config/mod%03d/settings-%04d.toml", i % 200, i));
			Files.createDirectories(config.getParent());
			StringBuilder text = new StringBuilder();
			int lines = 20 + random.nextInt(400);
			for (int line = 0; line < lines; line++) {
				text.append("option_").append(line).append(" = ").append(random.nextInt(100_000)).append('\n');
			}
			Files.writeString(config, text.toString(), StandardCharsets.UTF_8);
		}
	}

	private static int modSize(Random random) {
		double roll = random.nextDouble();
		if (roll < 0.6) return 50_000 + random.nextInt(250_000);
		if (roll < 0.9) return 300_000 + random.nextInt(2_700_000);
		return 3_000_000 + random.nextInt(22_000_000);
	}

	private static void writeMod(Path jar, int index, int size, Random random) throws IOException {
		Files.createDirectories(jar.getParent());
		try (OutputStream out = Files.newOutputStream(jar); ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.setLevel(Deflater.BEST_SPEED);
			zip.putNextEntry(new ZipEntry("fabric.mod.json"));
			zip.write(
					("{\"schemaVersion\":1,\"id\":\"benchmod" + index + "\",\"version\":\"1.0." + index
							+ "\",\"environment\":\"*\"}").getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
			int entries = Math.max(1, Math.min(3000, size / 4096));
			byte[] chunk = new byte[Math.max(1, size / entries)];
			for (int entry = 0; entry < entries; entry++) {
				random.nextBytes(chunk);
				zip.putNextEntry(new ZipEntry("bench/mod" + index + "/C" + entry + ".class"));
				zip.write(chunk);
				zip.closeEntry();
			}
		}
	}
}
