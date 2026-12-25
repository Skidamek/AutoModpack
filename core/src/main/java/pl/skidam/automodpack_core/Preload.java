package pl.skidam.automodpack_core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.client.BootRecovery;
import pl.skidam.automodpack_core.client.DetachedUpdateHelper;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.RuntimeJar;
import pl.skidam.automodpack_core.client.SelfUpdater;
import pl.skidam.automodpack_core.client.UpdateRecovery;
import pl.skidam.automodpack_core.config.ConfigUtils;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.loader.ImplStore;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.LoaderManagerService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ModpackLoaderService;
import pl.skidam.automodpack_core.protocol.FetchCache;
import pl.skidam.automodpack_core.protocol.OneCrl;
import pl.skidam.automodpack_core.protocol.Trust;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.SelfUpdateSwap;

/**
 * The loader-side prelaunch: seed the process constants, recover the instance-level self-update, then hand the
 * client's boot recovery to {@link BootRecovery} and start the launch's update work. Everything after the constants
 * is either the adapter's one-line delegations or the update phase ({@link ModpackSync}); the entrypoints construct
 * this and nothing else.
 */
public class Preload {
	private static final Logger LOGGER = LogManager.getLogger(Preload.class);

	private final ModpackLoaderService modpackLoader;
	private ClientStorage storage;
	private boolean trustedBootstrapApply;
	private boolean bootAsIs;

	public Preload(LoaderManagerService loaderManager, ModpackLoaderService modpackLoader) {
		this.modpackLoader = modpackLoader;
		try {
			long start = System.currentTimeMillis();
			LOGGER.debug("Prelaunching AutoModpack...");
			initializeEnvironment(loaderManager, modpackLoader);
			FetchCache.useDirectory(DataRootResolver.resolve(GameDirectory.current()).layout().fetchCacheDirectory());
			Trust.start();
			// The refresh is fire-and-forget, so it must not run while the game is still loading classes (see Deferred).
			// Servers keep the zero-network bundled OneCRL floor from Trust.start() without fetching Mozilla on boot.
			if (Environment.current().isClient()) Deferred.shared().run(OneCrl::startRefresh);
			RuntimeJar.prepareForBoot();
			recoverPendingSelfUpdate();
			if (Environment.current().isClient()) {
				storage = ClientStorage.open(GameDirectory.current());
				BootRecovery.BootDecision decision = new BootRecovery(
						storage, modpackLoader, LoaderServices.preloadProgress()).recover();
				DetachedUpdateHelper.mirrorRecentRuns(GameDirectory.current());
				trustedBootstrapApply = decision.trustedBootstrapApply();
				bootAsIs = decision.bootAsIs();
			} else {
				ServerConfigStore.install(ConfigUtils.loadOrCreateServerConfig());
			}
			updateAll();
			LOGGER.debug("AutoModpack prelaunched! took " + (System.currentTimeMillis() - start) + "ms");
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/** Both roles run their real jars from mods/, so the instance-level swap recovers before any role machinery wakes up. */
	private void recoverPendingSelfUpdate() {
		Path gameDirectory = GameDirectory.current();
		recoverPendingSelfUpdate(
				gameDirectory, DataRootResolver.resolve(gameDirectory),
				(directory, dataLocation) -> SelfUpdateSwap
						.recover(directory, dataLocation, Environment.current().thisModJar()),
				UpdateRecovery::handoffToHelper);
	}

	@FunctionalInterface
	interface SelfUpdateRecovery {
		SelfUpdateSwap.Recovery recover(Path gameDirectory, DataRootResolver.Location dataLocation) throws IOException;
	}

	static void recoverPendingSelfUpdate(
			Path gameDirectory,
			DataRootResolver.Location dataLocation,
			SelfUpdateRecovery recovery,
			Runnable handoffToHelper) {
		SelfUpdateSwap.Recovery result;
		try {
			result = recovery.recover(gameDirectory, dataLocation);
		} catch (IOException e) {
			throw new IllegalStateException("Cannot recover the pending AutoModpack self-update", e);
		}
		if (result == SelfUpdateSwap.Recovery.HELD) {
			LOGGER.error(
					"The pending AutoModpack self-update cannot replace its superseded jar while this game runs from it; the detached helper finishes the swap after this game exits");
			handoffToHelper.run();
		} else if (result == SelfUpdateSwap.Recovery.BUSY) {
			LOGGER.debug(
					"Another process is already recovering the pending AutoModpack self-update; leaving it to the next boot");
		}
	}

	private void updateAll() throws Exception {
		if (Environment.current().isServer()) {
			SelfUpdater.update();
			return;
		}
		new ModpackSync(storage, modpackLoader, LoaderServices.preloadProgress())
				.launch(trustedBootstrapApply, bootAsIs);
		// The sync self-updates only toward its pack's server; a jar that still has no impl for this game tries the
		// newest build that has one before the mount site reports the missing impl through the loader.
		Environment environment = Environment.current();
		if (!ImplStore.runningJarCovers(environment.loader(), environment.mcVersion())) SelfUpdater.update();
	}

	private void initializeEnvironment(LoaderManagerService loaderManager, ModpackLoaderService modpackLoader)
			throws IOException {
		Environment.beginPrelaunch();
		LoaderServices.installModpackLoader(modpackLoader);
		Path thisModJar = GameDirectory.instanceJar(GameDirectory.current(), JarUtils.getJarPath(this.getClass()));
		Environment.install(
				loaderManager.getEnvironmentType(), loaderManager.getPlatformType(),
				loaderManager.getPlatformType().toString().toLowerCase(Locale.ROOT),
				loaderManager.getModVersion("minecraft"), loaderManager.getLoaderVersion(),
				JarFacts.getModVersion(thisModJar), loaderManager.isDevelopmentEnvironment(), thisModJar,
				loaderManager.runsBeforeModsDiscovery());
	}
}
