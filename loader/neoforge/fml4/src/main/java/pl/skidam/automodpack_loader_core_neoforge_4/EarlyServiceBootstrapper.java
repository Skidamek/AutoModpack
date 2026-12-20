package pl.skidam.automodpack_loader_core_neoforge_4;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.neoforged.fml.loading.progress.ProgressMeter;
import net.neoforged.fml.loading.progress.StartupNotificationManager;
import net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper;

import pl.skidam.automodpack_core.Preload;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.loader.TargetId;
import pl.skidam.automodpack_loader_core_neoforge_4.loader.LoaderManager;
import pl.skidam.automodpack_loader_core_neoforge_4.mods.ModpackLoader;

/**
 * Generation guard and linkage: see {@link GenerationProbes}. Everything generation-specific (SecureJar,
 * cpw.mods.cl, the module-layer build) stays in {@link EarlyServiceLayer}, which only the fml4 generation ever
 * executes into and therefore ever links.
 */
public class EarlyServiceBootstrapper implements GraphicsBootstrapper {
	private static final Logger LOGGER = LogManager.getLogger(EarlyServiceBootstrapper.class);

	@Override
	public String name() {
		return "automodpack";
	}

	@Override
	public void bootstrap(String[] arguments) {
		// Coexists with the 21.10+ bootstrapper in the universal outer jar; only the ModLauncher-era generation may act.
		if (!GenerationProbes.NEOFORGE_FML4) return;

		// FMLLoader.getDist() is unreliable this early, so the dist comes from --launchTarget instead;
		// an incorrect dist here makes Preload.updateAll() skip publishing the load plan.
		EarlyLaunchEnvironment.captureFromArguments(arguments, "--fml.neoForgeVersion");

		// TargetId throws when the id cannot be resolved: a launch without a target id must crash,
		// not silently run on an unknown combination.
		TargetId.id("neoforge", EarlyLaunchEnvironment.MC_VERSION);

		// Run our own update/reconcile step first: it decides what this launch loads, and the
		// early-service hosting below hosts only jars from that decision. Preload failures must crash
		// the launch; swallowing them would boot without the pack.
		try (StartupProgress ignored = StartupProgress.open()) {
			new Preload(new LoaderManager(), new ModpackLoader());
		}

		try {
			EarlyServiceLayer.bootstrap(arguments);
		} catch (Throwable t) {
			LOGGER.error("[AutoModpack] Early-service bootstrap failed", t);
			throw new RuntimeException("AutoModpack early-service bootstrap failed", t);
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
