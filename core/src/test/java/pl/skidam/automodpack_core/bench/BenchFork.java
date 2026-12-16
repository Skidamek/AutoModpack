package pl.skidam.automodpack_core.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Runs one bench phase in a fresh JVM on this test classpath, so a phase that opens storage or builds an executor pays
 * class loading and cold caches the way a game or server start does. Phases append "name, millis, outcome" rows to
 * {@code results.tsv} in their directory through {@link #record}.
 */
public final class BenchFork {
	public static final String RESULTS = "results.tsv";

	private BenchFork() {}

	public static void run(Class<?> main, Path directory, String... args) throws IOException, InterruptedException {
		List<String> command = new ArrayList<>();
		command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
		command.add("-Xmx4g");
		command.add("-cp");
		command.add(System.getProperty("java.class.path"));
		command.add(main.getName());
		command.addAll(List.of(args));
		Path log = directory.resolve("phase-" + args[0] + ".log");
		Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
		if (process.waitFor() != 0) {
			throw new IllegalStateException("Bench phase " + args[0] + " failed; see " + log);
		}
	}

	public static void record(Path directory, String phase, long startNanos, Object outcome) throws IOException {
		long millis = (System.nanoTime() - startNanos) / 1_000_000;
		String row = String.format(Locale.ROOT, "%s\t%d\t%s%n", phase, millis, outcome);
		Files.writeString(
				directory.resolve(RESULTS), row, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
				StandardOpenOption.APPEND);
	}

	/** The kept bench directory when {@code automodpack.bench.dir} names one, else the test's temporary directory. */
	public static Path directory(Path temporary, String name) throws IOException {
		String kept = System.getProperty("automodpack.bench.dir");
		Path directory = kept == null || kept.isBlank() ? temporary : Path.of(kept).resolve(name);
		Files.createDirectories(directory);
		Files.deleteIfExists(directory.resolve(RESULTS));
		return directory.toAbsolutePath();
	}

	public static String results(Path directory) throws IOException {
		return Files.readString(directory.resolve(RESULTS), StandardCharsets.UTF_8);
	}
}
