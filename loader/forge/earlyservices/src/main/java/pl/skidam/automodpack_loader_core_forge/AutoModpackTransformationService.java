package pl.skidam.automodpack_loader_core_forge;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.ITransformer;

import pl.skidam.automodpack_core.Preload;
import pl.skidam.automodpack_core.loader.EarlyLaunchEnvironment;
import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.TargetId;
import pl.skidam.automodpack_loader_core_forge.loader.LoaderManager;
import pl.skidam.automodpack_loader_core_forge.mods.ModpackLoader;
import pl.skidam.automodpack_loader_core_modlauncher.GenerationTransformationService;
import pl.skidam.automodpack_loader_core_modlauncher.ModLauncherEarlyServiceBridge;
import pl.skidam.automodpack_loader_core_modlauncher.ModuleClassLoaderAccess;

/**
 * Forge's real, {@code META-INF/services}-shipped {@link cpw.mods.modlauncher.api.ITransformationService}: the base
 * forwards every ordinary lifecycle call to the in-place services, while {@code onLoad} - the earliest hook Forge
 * gives any mod, before {@link AutoModpackModLocator#scanCandidates} - detects the target id, runs the update/reconcile
 * step and builds the early-service child layer, so a mod-list change is already reflected in this boot's later
 * folder discovery.
 */
public class AutoModpackTransformationService extends GenerationTransformationService {

	static final String NAME = ForgeEarlyServiceGeneration.ARGUMENT_PREFIX;

	@Override
	public String name() {
		return NAME;
	}

	@Override
	protected boolean active() {
		return GenerationProbes.FORGE_PRESENT;
	}

	@Override
	public void onLoad(IEnvironment env, Set<String> otherServices) {
		if (!active()) return;

		// FMLLoader.versionInfo()/getDist() are still null at onLoad() (processArguments/initialize
		// have not run yet). ModLauncher already has the real launch args in ArgumentHandler; the
		// JVM's sun.java.command does not when Prism launches through ForgeWrapper by reflection.
		// ModLauncher's stored args are authoritative; the JVM's view fills whatever they miss.
		EarlyLaunchEnvironment.captureFromArguments(ModuleClassLoaderAccess.launchArguments(), "--fml.forgeVersion");
		EarlyLaunchEnvironment
				.captureFromArguments(System.getProperty("sun.java.command", "").split("\\s+"), "--fml.forgeVersion");

		TargetId.id("forge", EarlyLaunchEnvironment.MC_VERSION);

		AutoCloseable progress = openStartupProgress();
		try {
			new Preload(new LoaderManager(), new ModpackLoader());
		} finally {
			closeQuietly(progress);
		}
		EarlyServiceLayer.bootstrap();
		ModLauncherEarlyServiceBridge.onLoad(env, otherServices);
	}

	private static AutoCloseable openStartupProgress() {
		try {
			Class.forName(
					"net.minecraftforge.fml.loading.progress.StartupNotificationManager", false,
					AutoModpackTransformationService.class.getClassLoader());
		} catch (ClassNotFoundException | LinkageError e) {
			return null;
		}
		return ForgeStartupProgress.open();
	}

	private static void closeQuietly(AutoCloseable progress) {
		if (progress == null) return;
		try {
			progress.close();
		} catch (Exception ignored) {
			// Best-effort cleanup of the early progress bar.
		}
	}

	@Override
	public List<ITransformer> transformers() {
		return active()
				? ModLauncherEarlyServiceBridge.collectFromTransformationServices(
						"transformers", service -> new ArrayList<>(service.transformers()))
				: List.of();
	}
}
