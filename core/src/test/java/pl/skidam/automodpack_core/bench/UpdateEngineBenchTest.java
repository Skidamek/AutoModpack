package pl.skidam.automodpack_core.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.client.BenchPlanDriver;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.FileTrees;
import pl.skidam.automodpack_core.fs.ForceProfile;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateTransaction;
import pl.skidam.automodpack_core.utils.HashUtils;

@Tag("bench")
@Timeout(value = 3600, unit = TimeUnit.SECONDS)
class UpdateEngineBenchTest {
	private static final int MOD_COUNT = 300;
	private static final int CONFIG_COUNT = 200;
	private static final int MOD_MIN_BYTES = 50 * 1024;
	private static final int MOD_MAX_BYTES = 5 * 1024 * 1024;
	private static final int UPDATED_MODS = 10;
	private static final int UPDATED_CONFIGS = 10;
	private static final String PACK = "bench01";
	private static final String LOADER = "fabric";
	private static final String LOADER_VERSION = "0.16.0";
	private static final String MC_VERSION = "1.20.1";
	private static final String DRIFT_PATH = "config/bench-config-000.toml";
	private static final SelectionIntent MAIN = SelectionIntent.ofEnabled(Set.of("main"));
	private static final List<String> WORKLOADS = List
			.of("first-install", "noop-rejoin", "drift-writeback", "update-20");

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private ForceProfile.Check forceProfile;

	@BeforeEach
	void installEnvironment() {
		previousEnvironment = TestEnvironment.swap(LOADER, MC_VERSION, "test", LOADER_VERSION);
		forceProfile = Boolean.getBoolean("automodpack.bench.sequential") ? directory -> false : ForceProfile.MEASURED;
	}

	@AfterEach
	void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void benchClientUpdateEngine() throws Exception {
		int runs = Integer.getInteger("automodpack.bench.runs", 3);
		if (runs < 1) throw new IllegalArgumentException("automodpack.bench.runs must be at least 1");
		double scale = Double.parseDouble(System.getProperty("automodpack.bench.scale", "1"));
		if (!(scale > 0) || !Double.isFinite(scale)) {
			throw new IllegalArgumentException("automodpack.bench.scale must be positive");
		}

		String configuredDirectory = System.getProperty("automodpack.bench.dir");
		Path root = configuredDirectory == null || configuredDirectory.isBlank() ? temporaryDirectory.resolve("bench")
				: Path.of(configuredDirectory).toAbsolutePath().normalize();
		Files.createDirectories(root);
		String configuredOutput = System.getProperty("automodpack.bench.out");
		Path output = configuredOutput == null || configuredOutput.isBlank() ? null
				: Path.of(configuredOutput).toAbsolutePath().normalize();

		Set<String> selected = selectedWorkloads();
		int last = 0;
		for (int index = 0; index < WORKLOADS.size(); index++) {
			if (selected.contains(WORKLOADS.get(index))) last = index;
		}
		Map<String, List<Double>> measured = new LinkedHashMap<>();
		for (String workload : WORKLOADS) {
			if (selected.contains(workload)) measured.put(workload, new ArrayList<>());
		}
		for (int iteration = 0; iteration <= runs; iteration++) {
			Path iterationRoot = root.resolve("chain-" + iteration);
			FileTrees.delete(iterationRoot);
			Files.createDirectories(iterationRoot);
			Map<String, Long> nanos = runChain(iterationRoot, scale, last);
			FileTrees.delete(iterationRoot);
			if (iteration > 0) {
				for (Map.Entry<String, List<Double>> entry : measured.entrySet()) {
					entry.getValue().add(nanos.get(entry.getKey()) / 1_000_000.0);
				}
			}
		}
		for (Map.Entry<String, List<Double>> entry : measured.entrySet()) {
			report(entry.getKey(), runs, entry.getValue(), output);
		}
	}

	private static Set<String> selectedWorkloads() {
		String configured = System.getProperty("automodpack.bench.workloads");
		if (configured == null || configured.isBlank()) return Set.copyOf(WORKLOADS);
		Set<String> selected = Set.of(configured.split(","));
		for (String workload : selected) {
			if (!WORKLOADS.contains(workload)) throw new IllegalArgumentException("Unknown workload: " + workload);
		}
		return selected;
	}

	/** One install feeds every later workload, each measured from the state it names; steps past {@code last} are skipped. */
	private Map<String, Long> runChain(Path root, double scale, int last) throws Exception {
		ClientStorage storage = TestDataRoot.open(root.resolve("game"), root.resolve("data"));
		Files.createDirectories(storage.modsDirectory());
		writeMmcPack(storage);
		Fixture fixture = Fixture.create(storage, scale);
		SelectedModpackTarget installed = fixture.target(storage, null, Set.of());
		Map<String, Long> nanos = new LinkedHashMap<>();
		nanos.put("first-install", planAndApply(storage, installed, forceProfile));
		assertStored(storage, fixture, modPath(0));
		if (last < 1) return nanos;
		nanos.put("noop-rejoin", planAndApply(storage, installed, forceProfile));
		assertStored(storage, fixture, DRIFT_PATH);
		if (last < 2) return nanos;
		Files.write(storage.gamePath(DRIFT_PATH), "player edit".getBytes(StandardCharsets.UTF_8));
		nanos.put("drift-writeback", planAndApply(storage, installed, forceProfile));
		assertStored(storage, fixture, DRIFT_PATH);
		if (last < 3) return nanos;
		SelectedModpackTarget updated = fixture.updated(storage, installed);
		nanos.put("update-20", planAndApply(storage, updated, forceProfile));
		assertStored(storage, fixture, modPath(0));
		assertStored(storage, fixture, configPath(0));
		assertFalse(Files.exists(storage.activePath(modPath(MOD_COUNT - 1))));
		return nanos;
	}

	private static long planAndApply(
			ClientStorage storage,
			SelectedModpackTarget target,
			ForceProfile.Check forceProfile) throws Exception {
		long start = System.nanoTime();
		UpdateTransaction transaction = BenchPlanDriver.plan(storage, target);
		UpdateCommit.Outcome outcome = new UpdateCommit(storage, forceProfile)
				.run(new UpdateCommit.Fresh(() -> UpdateCommit.Built.of(transaction), null));
		long nanos = System.nanoTime() - start;
		assertInstanceOf(UpdateCommit.Applied.class, outcome, String.valueOf(outcome));
		return nanos;
	}

	private static void assertStored(ClientStorage storage, Fixture fixture, String path) throws IOException {
		Meta meta = fixture.meta(path);
		Path live = path.startsWith("mods/") ? storage.activePath(path) : storage.gamePath(path);
		assertEquals(meta.size(), Files.size(live), path);
		assertEquals(meta.sha1(), HashUtils.sha1(Files.readAllBytes(live)), path);
	}

	private static void report(String workload, int runs, List<Double> measured, Path output) throws IOException {
		List<Double> sorted = new ArrayList<>(measured);
		sorted.sort(Comparator.naturalOrder());
		int middle = sorted.size() / 2;
		double median = sorted.size() % 2 == 0 ? (sorted.get(middle - 1) + sorted.get(middle)) / 2 : sorted.get(middle);
		double max = sorted.get(sorted.size() - 1);
		List<String> formatted = new ArrayList<>();
		for (double millis : measured) formatted.add(String.format(Locale.ROOT, "%.2f", millis));
		String line = String.format(
				Locale.ROOT, "BENCH %s runs=%d median_ms=%.2f max_ms=%.2f all=%s", workload, runs, median, max,
				String.join(",", formatted));
		System.out.println(line);
		if (output != null) {
			Map<String, Object> record = new LinkedHashMap<>();
			record.put("workload", workload);
			record.put("runs", runs);
			record.put("median_ms", median);
			record.put("max_ms", max);
			record.put("all", measured);
			Files.writeString(
					output, ConfigTools.COMPACT.toJson(record) + "\n", StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		}
	}

	private static String modPath(int index) {
		return String.format(Locale.ROOT, "mods/bench-mod-%03d.jar", index);
	}

	private static String configPath(int index) {
		return String.format(Locale.ROOT, "config/bench-config-%03d.toml", index);
	}

	private static Path mmcPack(ClientStorage storage) {
		return storage.gameDirectory().toAbsolutePath().getParent().resolve("mmc-pack.json");
	}

	private static void writeMmcPack(ClientStorage storage) throws IOException {
		Files.writeString(
				mmcPack(storage),
				"{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"" + MC_VERSION
						+ "\"},{\"uid\":\"net.fabricmc.fabric-loader\",\"version\":\"" + LOADER_VERSION
						+ "\",\"cachedVersion\":\"" + LOADER_VERSION + "\"}]}",
				StandardCharsets.UTF_8);
	}

	private record Meta(int size, String sha1) {
		ModpackJsons.CompleteModpackContentFields.GroupFileFields field() {
			return new ModpackJsons.CompleteModpackContentFields.GroupFileFields(
					String.valueOf(size), false, sha1, "0");
		}
	}

	private static final class Fixture {
		private final ClientStorage storage;
		private final Map<String, Meta> mods = new LinkedHashMap<>();
		private final Map<String, Meta> configs = new LinkedHashMap<>();
		private int generation;

		private Fixture(ClientStorage storage) {
			this.storage = storage;
		}

		static Fixture create(ClientStorage storage, double scale) throws IOException {
			Fixture fixture = new Fixture(storage);
			Random sizes = new Random(42);
			for (int index = 0; index < MOD_COUNT; index++) {
				double spread = Math.pow((double) MOD_MAX_BYTES / MOD_MIN_BYTES, sizes.nextDouble());
				int size = (int) Math.max(1, Math.round(MOD_MIN_BYTES * spread * scale));
				fixture.mods.put(modPath(index), fixture.store(randomBytes(modSeed(index, 0), size)));
			}
			for (int index = 0; index < CONFIG_COUNT; index++) {
				fixture.configs.put(configPath(index), fixture.store(configBytes(index, 0)));
			}
			return fixture;
		}

		SelectedModpackTarget updated(ClientStorage storage, SelectedModpackTarget parent) throws IOException {
			generation = 1;
			for (int index = 0; index < UPDATED_MODS; index++) {
				int size = mods.get(modPath(index)).size();
				mods.put(modPath(index), store(randomBytes(modSeed(index, generation), size)));
			}
			for (int index = 0; index < UPDATED_CONFIGS; index++) {
				configs.put(configPath(index), store(configBytes(index, generation)));
			}
			return target(storage, parent, Set.of(modPath(MOD_COUNT - 2), modPath(MOD_COUNT - 1)));
		}

		SelectedModpackTarget target(ClientStorage storage, SelectedModpackTarget parent, Set<String> removed)
				throws IOException {
			Map<String, ModpackJsons.CompleteModpackContentFields.GroupFileFields> files = new LinkedHashMap<>();
			for (Map.Entry<String, Meta> entry : mods.entrySet()) {
				if (!removed.contains(entry.getKey())) files.put(entry.getKey(), entry.getValue().field());
			}
			for (Map.Entry<String, Meta> entry : configs.entrySet()) {
				files.put(entry.getKey(), entry.getValue().field());
			}
			ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
			fields.modpackId = PACK;
			fields.modpackName = "Bench";
			fields.loader = LOADER;
			fields.loaderVersion = LOADER_VERSION;
			fields.mcVersion = MC_VERSION;
			ModpackJsons.CompleteModpackContentFields.ModpackGroupFields group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
			group.selection = GroupSelectionMode.REQUIRED;
			group.files = files;
			fields.groups = Map.of("main", group);
			GroupManifest manifest = GroupManifestValidator.validate(fields);
			PackDocument document = parent == null ? TestPacks.document(manifest)
					: TestPacks.document(
							manifest, parent.document().ownershipLedger(), TestPacks.CREATED.plusSeconds(generation));
			TestPacks.stageGeneration(storage, document);
			return SelectedModpackTarget
					.prepare(document, parent == null ? null : MAIN, MAIN, ClientPlatform.current());
		}

		Meta meta(String path) {
			Meta meta = mods.get(path);
			return meta != null ? meta : configs.get(path);
		}

		private Meta store(byte[] bytes) throws IOException {
			String sha1 = HashUtils.sha1(bytes);
			ClientObjectStore.storeObject(storage, sha1, bytes);
			return new Meta(bytes.length, sha1);
		}
	}

	private static long modSeed(int index, int generation) {
		return 0x5EED0000L + index * 31L + generation * 1_000_003L;
	}

	private static byte[] randomBytes(long seed, int size) {
		byte[] bytes = new byte[size];
		new Random(seed).nextBytes(bytes);
		return bytes;
	}

	private static byte[] configBytes(int index, int generation) {
		return String.format(Locale.ROOT, "bench config %03d generation %d\n", index, generation)
				.getBytes(StandardCharsets.UTF_8);
	}
}
