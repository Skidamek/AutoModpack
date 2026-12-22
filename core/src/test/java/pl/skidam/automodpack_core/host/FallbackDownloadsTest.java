package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.modpack.candidate.PackOwnedFiles;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.Availability;
import pl.skidam.automodpack_core.signing.SigningKeyStore;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Verifies {@code [network] fallback-downloads} omission, fail-closed checks, and static export parity. */
class FallbackDownloadsTest {

	@TempDir
	Path root;

	private ThreadPoolExecutor pool;
	private Environment previousEnvironment;

	@BeforeEach
	void setUp() {
		previousEnvironment = Environment.installed();
		Environment.install(
				EnvironmentType.SERVER, ModPlatform.FABRIC, "0.16.0", "1.21.1", null, "5.0.0", false, null, false);
		pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
	}

	@AfterEach
	void tearDown() {
		Environment.restore(previousEnvironment);
		if (pool != null) pool.shutdownNow();
	}

	@Test
	void theOptionRoundTrips() throws Exception {
		Path file = root.resolve("server.toml");
		ServerConfigJsons.ServerConfigFieldsV3 defaults = TomlConfigs.readOrCreate(
				file, ServerConfigJsons.ServerConfigFieldsV3.class, ServerConfigJsons.ServerConfigFieldsV3::new);
		assertTrue(defaults.fallbackDownloads);

		defaults.fallbackDownloads = false;
		TomlConfigs.save(file, defaults, ServerConfigJsons.ServerConfigFieldsV3.class);

		ServerConfigJsons.ServerConfigFieldsV3 reread = TomlConfigs
				.read(file, ServerConfigJsons.ServerConfigFieldsV3.class)
				.orElseThrow();
		assertFalse(reread.fallbackDownloads);
	}

	@Test
	void switchedOffTheHostSendsOnlyConfigsAndFilesPlayersCannotGetElsewhere() throws Exception {
		Path groupMain = root.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main");
		Path directMod = groupMain.resolve("mods/direct.jar");
		Path optOutMod = groupMain.resolve("mods/optout.jar");
		Path customMod = groupMain.resolve("mods/custom.jar");
		Path shader = groupMain.resolve("shaderpacks/sky.zip");
		Path dataPack = groupMain.resolve("config/openloader/data/loot.zip");
		Path configFile = groupMain.resolve("config/example.toml");
		Files.createDirectories(directMod.getParent());
		Files.createDirectories(shader.getParent());
		Files.createDirectories(dataPack.getParent());
		Files.writeString(dataPack, "data-pack-bytes", StandardCharsets.UTF_8);
		Files.writeString(directMod, "direct-jar-bytes", StandardCharsets.UTF_8);
		Files.writeString(optOutMod, "optout-jar-bytes", StandardCharsets.UTF_8);
		Files.writeString(customMod, "custom-jar-bytes", StandardCharsets.UTF_8);
		Files.writeString(shader, "shader-zip-bytes", StandardCharsets.UTF_8);
		Files.writeString(configFile, "setting = true\n", StandardCharsets.UTF_8);

		String directSha1 = HashUtils.getHash(directMod);
		String optOutSha1 = HashUtils.getHash(optOutMod);
		String customSha1 = HashUtils.getHash(customMod);
		String shaderSha1 = HashUtils.getHash(shader);
		String dataPackSha1 = HashUtils.getHash(dataPack);
		String configSha1 = HashUtils.getHash(configFile);

		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		serverConfig.fallbackDownloads = false;
		serverConfig.validateSecrets = false;

		PlatformSourceLookup lookup = new PlatformSourceLookup() {
			@Override
			public Map<String, Long> platformSizes(Collection<Query> queries) {
				return Map.of(directSha1, directMod.toFile().length(), shaderSha1, shader.toFile().length());
			}

			@Override
			public Availabilities availability(Collection<Query> queries) {
				return new Availabilities(
						Map.of(
								directSha1, Availability.DOWNLOAD, shaderSha1, Availability.DOWNLOAD, dataPackSha1,
								Availability.DOWNLOAD, optOutSha1, Availability.BROWSER, customSha1,
								Availability.UNLISTED),
						Set.of());
			}
		};

		AtomicReference<GenerationHosting> boundHosting = new AtomicReference<>();
		ModpackExecutor executor = executor(serverConfig, lookup, boundHosting::set);
		ModpackExecutor.PublishResult result = executor.publish();
		ModpackExecutor.Published published = assertInstanceOf(ModpackExecutor.Published.class, result);
		assertNull(published.hostingSwapFailure());

		GenerationHosting bound = boundHosting.get();
		assertNotNull(bound);
		assertTrue(bound.hosted(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
		assertTrue(bound.hosted(GenerationHosting.JOURNAL_KEY).isPresent());
		assertTrue(bound.hosted(configSha1).isPresent());
		assertTrue(bound.hosted(customSha1).isPresent());
		assertTrue(bound.hosted(directSha1).isEmpty(), "directly served mod must be omitted from live host");
		assertTrue(bound.hosted(shaderSha1).isEmpty(), "directly served shader must be omitted from live host");
		assertTrue(bound.hosted(dataPackSha1).isEmpty(), "a data pack a mod loads from its own folder counts too");
		assertTrue(bound.hosted(optOutSha1).isEmpty(), "CurseForge opt-out mod must be omitted from live host");

		Path exportDir = root.resolve("http-export");
		HttpExporter.Result exportResult = executor.exportHttp(exportDir, false);
		HttpExporter.Result.Exported exported = assertInstanceOf(HttpExporter.Result.Exported.class, exportResult);
		assertEquals(4, exported.omittedCount());
		assertFalse(Files.exists(exportDir.resolve("objects").resolve(directSha1)));
		assertFalse(Files.exists(exportDir.resolve("objects").resolve(shaderSha1)));
		assertFalse(Files.exists(exportDir.resolve("objects").resolve(optOutSha1)));
		assertTrue(Files.exists(exportDir.resolve("objects").resolve(customSha1)));
		assertTrue(Files.exists(exportDir.resolve("objects").resolve(configSha1)));
	}

	@Test
	void anOutageWithholdsUncheckedFilesAtStartAndTheRecheckHostsThem() throws Exception {
		Path mod = write("mods/private.jar", "private-mod-bytes");
		Path configFile = write("config/example.toml", "setting = true\n");
		String modSha1 = HashUtils.getHash(mod);
		String configSha1 = HashUtils.getHash(configFile);
		AtomicReference<Function<String, Availability>> answer = new AtomicReference<>(MODRINTH_DOWN);
		AtomicReference<GenerationHosting> bound = new AtomicReference<>();
		ModpackExecutor executor = executor(withoutPlatformFiles(), answering(answer), bound::set);

		ModpackExecutor.Published first = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
		assertNull(first.hostingSwapFailure(), "an outage must not keep a server from starting");
		assertTrue(bound.get().hosted(configSha1).isPresent());
		assertTrue(bound.get().hosted(modSha1).isEmpty(), "an unchecked file could be a platform's");
		assertInstanceOf(
				HttpExporter.Result.Refused.class, executor.exportHttp(root.resolve("http-export"), false),
				"a mirror has no later recheck, so it refuses");

		executor.recheckPlatforms();
		assertTrue(bound.get().hosted(modSha1).isEmpty());
		answer.set(ALL_UNLISTED);
		executor.recheckPlatforms();
		assertTrue(bound.get().hosted(modSha1).isPresent(), "an unlisted file is served once the platforms answer");
	}

	@Test
	void aPublishDuringAnOutageKeepsThePreviousPackUntilTheRecheck() throws Exception {
		write("mods/first.jar", "first-mod-bytes");
		AtomicReference<Function<String, Availability>> answer = new AtomicReference<>(ALL_UNLISTED);
		AtomicReference<GenerationHosting> bound = new AtomicReference<>();
		ModpackExecutor executor = executor(withoutPlatformFiles(), answering(answer), bound::set);
		executor.publish();
		GenerationHosting previous = bound.get();

		String addedSha1 = HashUtils.getHash(write("mods/second.jar", "second-mod-bytes"));
		answer.set(MODRINTH_DOWN);
		ModpackExecutor.Published second = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
		assertNotNull(second.hostingSwapFailure());
		assertSame(previous, bound.get());

		answer.set(ALL_UNLISTED);
		executor.recheckPlatforms();
		assertTrue(bound.get().hosted(addedSha1).isPresent());
	}

	@Test
	void aWithdrawnFileIsNamedAndNeverSent() throws Exception {
		write("mods/first.jar", "first-mod-bytes");
		AtomicReference<Function<String, Availability>> answer = new AtomicReference<>(ALL_UNLISTED);
		AtomicReference<GenerationHosting> bound = new AtomicReference<>();
		ModpackExecutor executor = executor(withoutPlatformFiles(), answering(answer), bound::set);
		executor.publish();
		GenerationHosting previous = bound.get();

		String pulledSha1 = HashUtils.getHash(write("mods/pulled.jar", "pulled-mod-bytes"));
		answer.set(sha1 -> sha1.equals(pulledSha1) ? Availability.WITHDRAWN : Availability.UNLISTED);
		ModpackExecutor.Published refused = assertInstanceOf(ModpackExecutor.Published.class, executor.publish());
		assertTrue(refused.hostingSwapFailure().getMessage().contains("mods/pulled.jar"));
		assertSame(previous, bound.get(), "players keep the pack that works");
		assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(root.resolve("http-export"), false));

		ModpackExecutor restarted = executor(withoutPlatformFiles(), answering(answer), bound::set);
		assertNull(
				assertInstanceOf(ModpackExecutor.Loaded.class, restarted.loadLast()).hostingSwapFailure(),
				"a file pulled later must not keep a server from starting");
		assertTrue(bound.get().hosted(pulledSha1).isEmpty());
	}

	@Test
	void rebindAppliesTheOptionInBothDirections() throws Exception {
		Path mod = write("mods/direct.jar", "direct-mod-bytes");
		String modSha1 = HashUtils.getHash(mod);
		AtomicReference<Function<String, Availability>> answer = new AtomicReference<>(sha1 -> Availability.DOWNLOAD);
		AtomicReference<GenerationHosting> bound = new AtomicReference<>();
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		ModpackExecutor executor = executor(serverConfig, answering(answer), bound::set);
		executor.publish();
		assertTrue(bound.get().hosted(modSha1).isPresent());

		serverConfig.fallbackDownloads = false;
		assertEquals(0, executor.rebind());
		assertTrue(bound.get().hosted(modSha1).isEmpty());

		serverConfig.fallbackDownloads = true;
		executor.rebind();
		assertTrue(bound.get().hosted(modSha1).isPresent());

		serverConfig.fallbackDownloads = false;
		answer.set(MODRINTH_DOWN);
		assertEquals(1, executor.rebind(), "the option applies during an outage too");
		assertTrue(bound.get().hosted(modSha1).isEmpty());
	}

	@Test
	void anExportLeavesOutBrowserOnlyFilesOnlyWhenTheHostDoesNotServeThem() throws Exception {
		String optOutSha1 = HashUtils.getHash(write("mods/optout.jar", "optout-mod-bytes"));
		AtomicReference<Function<String, Availability>> answer = new AtomicReference<>(sha1 -> Availability.BROWSER);
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		serverConfig.validateSecrets = false;
		ModpackExecutor executor = executor(serverConfig, answering(answer), hosting -> {});
		executor.publish();

		Path complete = root.resolve("complete");
		executor.exportHttp(complete, false);
		assertTrue(Files.exists(complete.resolve("objects").resolve(optOutSha1)));

		serverConfig.fallbackDownloads = false;
		Path reduced = root.resolve("reduced");
		executor.exportHttp(reduced, false);
		assertFalse(Files.exists(reduced.resolve("objects").resolve(optOutSha1)));
	}

	@Test
	void aFailedLookupNeverPassesForUnlistedFilesInAnExport() throws Exception {
		write("mods/direct.jar", "direct-mod-bytes");
		PlatformSourceLookup failing = queries -> { throw new IllegalStateException("lookup failed"); };
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		serverConfig.validateSecrets = false;
		ModpackExecutor executor = executor(serverConfig, failing, hosting -> {});
		executor.publish();

		HttpExporter.Result.Exported exported = assertInstanceOf(
				HttpExporter.Result.Exported.class, executor.exportHttp(root.resolve("complete"), false));
		assertEquals(0, exported.omittedCount());
		serverConfig.fallbackDownloads = false;
		assertInstanceOf(HttpExporter.Result.Refused.class, executor.exportHttp(root.resolve("reduced"), false));
	}

	private static final Function<String, Availability> MODRINTH_DOWN = sha1 -> null;
	private static final Function<String, Availability> ALL_UNLISTED = sha1 -> Availability.UNLISTED;

	private static PlatformSourceLookup answering(AtomicReference<Function<String, Availability>> answer) {
		return new PlatformSourceLookup() {
			@Override
			public Map<String, Long> platformSizes(Collection<Query> queries) {
				Map<String, Long> sizes = new HashMap<>();
				for (Query query : queries) {
					if (answer.get().apply(query.sha1()) == Availability.DOWNLOAD) {
						sizes.put(query.sha1(), query.size());
					}
				}
				return sizes;
			}

			@Override
			public Availabilities availability(Collection<Query> queries) {
				Map<String, Availability> known = new HashMap<>();
				for (Query query : queries) {
					Availability availability = answer.get().apply(query.sha1());
					if (availability != null) known.put(query.sha1(), availability);
				}
				return new Availabilities(known, Set.of(DownloadSource.Provider.MODRINTH));
			}
		};
	}

	private static ServerConfigJsons.ServerConfigFieldsV3 withoutPlatformFiles() {
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = new ServerConfigJsons.ServerConfigFieldsV3();
		serverConfig.fallbackDownloads = false;
		serverConfig.validateSecrets = false;
		return serverConfig;
	}

	private Path write(String path, String content) throws Exception {
		Path file = root.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main").resolve(path);
		Files.createDirectories(file.getParent());
		return Files.writeString(file, content, StandardCharsets.UTF_8);
	}

	private ModpackExecutor executor(
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig,
			PlatformSourceLookup lookup,
			ModpackExecutor.HostingBinder binder) {
		Path generationRoot = root.resolve(StoragePaths.SERVER_DIR);
		DataRootResolver.Location location = DataRootResolver.resolve(root);
		GenerationStore store = new GenerationStore(
				generationRoot, location.layout().objectsDirectory(), location, null);
		return new ModpackExecutor(
				root, root.resolve(StoragePaths.HOST_MODPACK_DIR), generationRoot,
				new ModpackExecutor.Deps(
						store, new ModpackCandidateScanner()::scan, pool, binder, () -> serverConfig, () -> null,
						lookup, () -> PackOwnedFiles.NONE,
						new SigningKeyStore(root.resolve(StoragePaths.SIGNING_KEY_FILE))));
	}
}
