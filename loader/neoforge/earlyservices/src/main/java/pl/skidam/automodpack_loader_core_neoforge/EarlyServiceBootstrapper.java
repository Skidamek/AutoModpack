package pl.skidam.automodpack_loader_core_neoforge;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLConfig;
import net.neoforged.fml.loading.FMLLoader;
import net.neoforged.fml.loading.VersionInfo;
import net.neoforged.fml.loading.progress.ProgressMeter;
import net.neoforged.fml.loading.progress.StartupNotificationManager;
import net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper;

import pl.skidam.automodpack_core.Preload;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.loader.TargetId;
import pl.skidam.automodpack_loader_core_neoforge.loader.LoaderManager;
import pl.skidam.automodpack_loader_core_neoforge.mods.ModpackLoader;

/**
 * Generation guard and linkage: see {@link GenerationProbes}; generation-specific work lives in
 * {@link EarlyServiceLayer}, which only this generation executes into and therefore ever links.
 * {@link EarlyBootstrap} (EarlyBootstrapper, FML 12.0.10+ / NeoForge 26.3.0.66+) covers every env, while
 * GraphicsBootstrapper is client-only from that FML on; both call {@link #run}, which executes once;
 * only the pass that wins hosts, and it decides which hosted bootstrappers we invoke.
 *
 * <p>
 * FML 10/11 strips {@code --fml.mcVersion} into {@link VersionInfo} before this callback, so the bootstrap
 * argument list does not carry it. Userdev leaves the fields empty until GameLocator, and the Minecraft jar is
 * already on the classpath with {@code version.json} - the same file GameLocator reads.
 */
public class EarlyServiceBootstrapper implements GraphicsBootstrapper {
	private static final Logger LOGGER = LogManager.getLogger(EarlyServiceBootstrapper.class);

	private static final AtomicBoolean RAN = new AtomicBoolean();
	private static final boolean GRAPHICS_TAKES_PROGRAM_ARGS = declaresProgramArgsOverload();

	@Override
	public String name() {
		return "automodpack";
	}

	@Override
	public void bootstrap(String[] arguments) {
		// Before FML 12.0.10 this graphics pass is the earliest hook. FML enumerated GraphicsBootstrappers before we append, so the hosted ones are replayed here.
		run(
				jars -> EarlyModLocator.invokeHosted(
						jars, EarlyModLocator.host(jars), EarlyServiceLayer.GRAPHICS_BOOTSTRAPPER_SERVICE,
						GraphicsBootstrapper.class, hosted -> replayGraphics(hosted, arguments)));
	}

	/** Preloads once per launch, then hands the client's eligible projection jars to {@code hostJars}. */
	static void run(Consumer<List<Path>> hostJars) {
		if (!GenerationProbes.NEOFORGE_EARLYSERVICES) return;
		if (!RAN.compareAndSet(false, true)) return;

		FMLLoader loader = FMLLoader.getCurrent();
		EarlyLaunchEnvironment.IS_CLIENT = loader.getDist() == Dist.CLIENT;
		VersionInfo versions = loader.getVersionInfo();
		EarlyLaunchEnvironment.MC_VERSION = versions.mcVersion();
		EarlyLaunchEnvironment.LOADER_VERSION = versions.neoForgeVersion();
		if (EarlyLaunchEnvironment.MC_VERSION == null) {
			EarlyLaunchEnvironment.MC_VERSION = classpathMinecraftVersion();
			// The version.json that supplied it is whichever jar's came first on the classpath, and a wrong id resolves to a different target silently.
			LOGGER.warn(
					"[AutoModpack] No --fml.mcVersion given; taking the Minecraft version from the classpath as {}",
					EarlyLaunchEnvironment.MC_VERSION);
		}

		TargetId.id("neoforge", EarlyLaunchEnvironment.MC_VERSION);

		try (StartupProgress ignored = StartupProgress.open()) {
			new Preload(new LoaderManager(), new ModpackLoader());
		}
		// FML read its config before this hook, and the update may have changed it. FML 4-9 read it again themselves.
		FMLConfig.load();

		try {
			if (!Environment.current().isClient()) return;
			List<Path> earlyServiceJars = LoaderServices.loadPlan()
					.mods()
					.stream()
					.filter(EarlyServiceLayer::eligibleForInPlace)
					.toList();
			if (earlyServiceJars.isEmpty()) return;
			LOGGER.info(
					"[AutoModpack] Bootstrapping {} early-service mod(s) from the active projection in place",
					earlyServiceJars.size());
			hostJars.accept(earlyServiceJars);
		} catch (Throwable t) {
			LOGGER.error("[AutoModpack] Early-service bootstrap failed", t);
			throw new RuntimeException("AutoModpack early-service bootstrap failed", t);
		}
	}

	private static void replayGraphics(GraphicsBootstrapper hosted, String[] arguments) {
		// The call site below links only when taken, and it is taken only where the overload exists.
		if (GRAPHICS_TAKES_PROGRAM_ARGS) hosted.bootstrap(FMLLoader.getCurrent().getProgramArgs());
		else hosted.bootstrap(arguments);
	}

	/** By name: naming ProgramArgs.class here would fail class init before FML 12.0.10, which lacks it. */
	private static boolean declaresProgramArgsOverload() {
		for (Method method : GraphicsBootstrapper.class.getMethods()) {
			if (method.getName().equals("bootstrap") && method.getParameterCount() == 1
					&& method.getParameterTypes()[0].getName().equals("net.neoforged.fml.loading.ProgramArgs")) {
				return true;
			}
		}
		return false;
	}

	private static String classpathMinecraftVersion() {
		ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
		if (classLoader == null) classLoader = EarlyServiceBootstrapper.class.getClassLoader();
		try (InputStream in = classLoader.getResourceAsStream("version.json")) {
			if (in == null) return null;
			JsonObject json = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8))
					.getAsJsonObject();
			return json.getAsJsonPrimitive("id").getAsString();
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private static final class StartupProgress implements PreloadProgress, AutoCloseable {
		private static final String BAR_NAME = "[AutoModpack]";
		private ProgressMeter meter = StartupNotificationManager.prependProgressBar(BAR_NAME, 0);

		static StartupProgress open() {
			StartupProgress progress = new StartupProgress();
			LoaderServices.installPreloadProgress(progress);
			return progress;
		}

		@Override
		public synchronized void stage(String label) {
			if (meter == null) return;
			if (meter.steps() != 0) {
				meter.complete();
				meter = StartupNotificationManager.prependProgressBar(BAR_NAME, 0);
			}
			meter.label(label);
		}

		@Override
		public synchronized void progress(String label, int completed, int total) {
			if (meter == null) return;
			if (total <= 0) {
				stage(label);
				return;
			}
			if (meter.steps() != total) {
				meter.complete();
				meter = StartupNotificationManager.prependProgressBar(BAR_NAME, total);
			}
			meter.setAbsolute(Math.max(0, Math.min(completed, total)));
			meter.label(label);
		}

		@Override
		public synchronized void close() {
			LoaderServices.installPreloadProgress(null);
			if (meter != null) {
				meter.complete();
				meter = null;
			}
		}
	}
}
