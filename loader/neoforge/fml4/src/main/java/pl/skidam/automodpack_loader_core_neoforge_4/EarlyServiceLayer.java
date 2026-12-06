package pl.skidam.automodpack_loader_core_neoforge_4;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.modlauncher.api.ITransformer;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.coremod.ICoreMod;
import net.neoforged.neoforgespi.earlywindow.GraphicsBootstrapper;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;

import pl.skidam.automodpack_loader_core_modlauncher.ModLauncherEarlyServiceBridge;

/**
 * Holds the per-jar child SERVICE module layers built by {@link EarlyServiceBootstrapper}
 * for NeoForge mods that ship "early services" inside the active projection, and
 * replays their mod-locating services (which only the loader's SERVICE layer would
 * normally run) into AutoModpack's own discovery so the mods load in place - without
 * being copied into the standard {@code mods/} directory.
 *
 * <p>
 * {@link EarlyServiceBootstrapper} fires the {@code GraphicsBootstrapper}s. This class
 * exposes the same correctly-named classloaders so {@link EarlyModLocator} can run each
 * jar's {@code IModFileCandidateLocator}s and {@link LazyModLocator} its
 * {@code IDependencyLocator}s, loading whatever inner mods they provide.
 *
 * <p>
 * The ModLauncher-family machinery this shares with legacy Forge - facts, eligibility, the
 * child-layer build, the {@code ITransformationService} forwarding engine and the GAME-classloader
 * bridge - lives in {@link ModLauncherEarlyServiceBridge}. What stays here is fml4-only: its
 * neoforgespi replay, coremod forwarding and mod-file-reader splicing.
 */
public final class EarlyServiceLayer {
	private static final Logger LOGGER = LogManager.getLogger(EarlyServiceLayer.class);

	private EarlyServiceLayer() {}

	private static List<String> serviceImpls(Path jar, String serviceFile) {
		return ModLauncherEarlyServiceBridge.serviceImpls(jar, serviceFile, Fml4EarlyServiceGeneration.PROFILE);
	}

	/**
	 * Runs the hosted jars' {@code IModFileCandidateLocator}s against AutoModpack's discovery pipeline.
	 * This is how mods like Sodium load their real (inner) mod jar - the loader would otherwise only
	 * run this from its SERVICE layer, which a child layer never reaches. The helper lives in
	 * {@link EarlyServiceReplay}; fml10/11 does not call it, because those locators load from FML's
	 * own classloader after the bootstrap append.
	 */
	public static void runCandidateLocators(List<Path> jars, ILaunchContext context, IDiscoveryPipeline pipeline) {
		EarlyServiceReplay.runCandidateLocators(jars, jar -> serviceImpls(jar, Fml4EarlyServiceGeneration.CANDIDATE_LOCATOR_SERVICE), EarlyServiceLayer::classLoaderFor, context, pipeline);
	}

	/**
	 * Runs the hosted jars' {@code IDependencyLocator}s. This is how mods like Ixeris load their real
	 * (inner) mod jar. fml10/11 does not call this; FML enumerates those locators itself.
	 */
	public static void runDependencyLocators(List<Path> jars, List<IModFile> loadedMods, IDiscoveryPipeline pipeline) {
		EarlyServiceReplay.runDependencyLocators(jars, jar -> serviceImpls(jar, Fml4EarlyServiceGeneration.DEPENDENCY_LOCATOR_SERVICE), EarlyServiceLayer::classLoaderFor, loadedMods, pipeline);
	}

	/**
	 * Forwards an early-service jar's {@code IModFileReader}s into the live discovery pipeline, so a
	 * modpack-folder mod that ships a reader for a custom mod-file format can interpret candidates in
	 * place - no copy needed. Instantiates this generation's readers from the jar's child SERVICE
	 * layer and splices them into the pipeline (see {@link EarlyServiceReplay#forwardModFileReaders}).
	 */
	public static void runModFileReaders(Path jar, IDiscoveryPipeline pipeline) {
		ClassLoader cl = ModLauncherEarlyServiceBridge.classLoaderFor(jar);
		if (cl == null) return;
		List<Object> readers = new ArrayList<>();
		for (String impl : serviceImpls(jar, Fml4EarlyServiceGeneration.MOD_FILE_READER_SERVICE)) {
			try {
				readers.add(Class.forName(impl, true, cl).getDeclaredConstructor().newInstance());
			} catch (Throwable t) {
				throw new IllegalStateException("[AutoModpack] Failed to instantiate IModFileReader " + impl + " from " + jar.getFileName()
						+ "; refusing to continue with the mod silently missing", t);
			}
		}
		EarlyServiceReplay.forwardModFileReaders(readers, jar.getFileName().toString(), pipeline);
	}

	/**
	 * Whether this jar's early services can all be run from the active projection. It must declare at
	 * its root at least one service we actively run in place (a {@code GraphicsBootstrapper}, a
	 * candidate/dependency locator, an {@code IModFileReader}, or a coremod's {@code ICoreMod}) AND
	 * ship no service outside {@link Fml4EarlyServiceGeneration#HANDLEABLE_SERVICES}. Anything else is
	 * left for the copy-to-standard path rather than being half-loaded in place.
	 */
	public static boolean eligibleForInPlace(Path jar) {
		return ModLauncherEarlyServiceBridge.eligibleForInPlace(jar, Fml4EarlyServiceGeneration.PROFILE);
	}

	/**
	 * Whether the jar is itself a loadable mod - it declares a root {@code neoforge.mods.toml} - as
	 * opposed to a thin outer jar whose real mod is nested or absent (e.g. Sodium's split jar, or
	 * Sinytra Connector's locator jar). A coremod jar that IS a standalone mod is added to the GAME
	 * layer as its real self (loading normally) and so is left out of the GAME-layer bridge; a
	 * non-standalone one has its outer classes bridged there instead.
	 */
	public static boolean isStandaloneModFile(Path jar) {
		return Boolean.TRUE.equals(ModLauncherEarlyServiceBridge.facts(jar, Fml4EarlyServiceGeneration.PROFILE).extra());
	}

	/**
	 * Instantiates each in-place jar's declared {@code ITransformationService}(s), from the earlywindow
	 * bootstrap phase (itself a {@code GraphicsBootstrapper.bootstrap()} callback). Does NOT call any
	 * lifecycle method on them - {@link AutoModpackTransformationService}, a real, natively
	 * ServiceLoader-discovered {@code ITransformationService} (see its class javadoc), drives
	 * {@code onLoad}/{@code initialize}/{@code beginScanning}/{@code completeScan}/{@code transformers}
	 * on these instances itself, forwarding each call at the exact moment ModLauncher's own {@code
	 * TransformationServicesHandler} makes it - which is always correctly ordered relative to
	 * everything else (window-provider assignment, other services' onLoad/initialize) because that
	 * ordering is ModLauncher's own native invariant, not something we have to reconstruct by picking a
	 * hook point ourselves.
	 */
	public static void instantiateTransformationServices() {
		ModLauncherEarlyServiceBridge.instantiateTransformationServices(Fml4EarlyServiceGeneration.PROFILE);
	}

	/**
	 * Instantiates the {@code ICoreMod}s shipped by the registered early-service jars (from their
	 * child SERVICE layer, where the outer classes live) and collects their transformers. Called by
	 * {@link AutoModpackCoreMod} during FML's {@code transformers()} pass.
	 *
	 * <p>
	 * This is how a modpack-folder coremod (e.g. Sinytra Connector, whose own mixins rely on its
	 * coremod to remap their {@code @Shadow} targets) runs in place. {@code ICoreMod} is a NeoForge/FML
	 * SPI, not a ModLauncher one - FML's own {@code transformers()} pass collects it directly (not via
	 * native {@code ServiceLoader} discovery the way {@code ITransformationService} is), and a modpack
	 * jar's coremod is never part of that scan. AutoModpack, however, sits on the SERVICE layer and IS
	 * scanned - so it forwards the modpack coremods' transformers as its own. (A modpack jar's own
	 * {@code ITransformationService} transformers are forwarded separately, by {@link
	 * AutoModpackTransformationService#transformers()}.)
	 */
	public static List<ITransformer<?>> collectForwardedTransformers() {
		List<ITransformer<?>> transformers = new ArrayList<>();
		for (Path jar : ModLauncherEarlyServiceBridge.registeredJars()) {
			ClassLoader cl = ModLauncherEarlyServiceBridge.classLoaderFor(jar);

			// A coremod's transformers (e.g. Sinytra Connector's @Shadow name->SRG remap that its
			// own mixins need to apply). Most early-service jars ship none.
			for (String impl : serviceImpls(jar, Fml4EarlyServiceGeneration.COREMOD_SERVICE)) {
				try {
					ICoreMod coremod = (ICoreMod) Class.forName(impl, true, cl).getDeclaredConstructor().newInstance();
					int before = transformers.size();
					for (ITransformer<?> transformer : coremod.getTransformers()) {
						transformers.add(transformer);
					}
					LOGGER.debug("[AutoModpack] Forwarding {} transformer(s) from in-place coremod {} ({})", transformers.size() - before, impl,
							jar.getFileName());
				} catch (Throwable t) {
					throw new IllegalStateException("[AutoModpack] Failed to run in-place coremod " + impl + " from " + jar.getFileName()
							+ "; refusing to continue with the mod silently missing", t);
				}
			}
			// A transformation service's transformers are forwarded separately, by
			// AutoModpackTransformationService#transformers() - that service is itself natively
			// ServiceLoader-discovered the same way a real ITransformationService would be, so
			// ModLauncher calls its transformers() directly; forwarding them again here would register
			// every one of them twice.
		}
		return transformers;
	}

	/**
	 * Points the GAME classloader at each in-place early-service jar's child SERVICE layer. The
	 * mechanics and the per-jar skip decision live on {@link ModLauncherEarlyServiceBridge} and
	 * {@link Fml4EarlyServiceGeneration#skipGameBridge(Path)}.
	 */
	public static void bridgeEarlyServicesToGameLayer() {
		ModLauncherEarlyServiceBridge.bridgeEarlyServicesToGameLayer(Fml4EarlyServiceGeneration.PROFILE.skipGameBridge());
	}

	/**
	 * Whether this jar ships a coremod ({@code ICoreMod}). Such a jar (e.g. Sinytra Connector)
	 * runs its own mod discovery and its coremod transformers are collected by FML's
	 * {@code transformers()} pass before the GAME layer exists, so they are forwarded from the
	 * child SERVICE layer by {@link AutoModpackCoreMod}. A non-standalone coremod's outer classes
	 * (which its own mixins live in) reach the GAME layer through {@link
	 * #bridgeEarlyServicesToGameLayer()}, not a copy.
	 */
	public static boolean isCoremodJar(Path jar) {
		return !ModLauncherEarlyServiceBridge.serviceImpls(jar, Fml4EarlyServiceGeneration.COREMOD_SERVICE, Fml4EarlyServiceGeneration.PROFILE).isEmpty();
	}

	public static boolean isEarlyServiceJar(Path jar) {
		return ModLauncherEarlyServiceBridge.isEarlyServiceJar(jar);
	}

	/** The child SERVICE layer classloader of a hosted jar, or null if it never registered - the replay source this generation binds to. */
	static ClassLoader classLoaderFor(Path jar) {
		return ModLauncherEarlyServiceBridge.classLoaderFor(jar);
	}

	/**
	 * Resolves every eligible jar into ONE shared child configuration/layer/classloader (via {@link
	 * ModLauncherEarlyServiceBridge#buildChildLayers}), then fires the jars' own {@code
	 * GraphicsBootstrapper}s on it.
	 *
	 * <p>
	 * Lives here rather than on {@link EarlyServiceBootstrapper} so the bootstrapper stays free of
	 * ModLauncher/securejarhandler bytecode: the universal outer jar registers both generations'
	 * bootstrappers under the same services, ServiceLoader links every provider it instantiates, and
	 * those classes do not exist on the flat-classloader generation - linking them there would crash
	 * the launch. Only the fml4 generation ever executes into this class, so only it ever links it.
	 */
	static void bootstrapJars(List<Path> jars, ModuleLayer serviceLayer, String[] arguments) {
		List<Path> registered = ModLauncherEarlyServiceBridge.buildChildLayers(jars, serviceLayer, Fml4EarlyServiceGeneration.PROFILE.childLoaderName());

		for (Path jar : registered) {
			for (String impl : serviceImpls(jar, Fml4EarlyServiceGeneration.GRAPHICS_BOOTSTRAPPER_SERVICE)) {
				try {
					GraphicsBootstrapper bootstrapper = (GraphicsBootstrapper) Class.forName(impl, true, classLoaderFor(jar)).getDeclaredConstructor().newInstance();
					LOGGER.debug("[AutoModpack] Invoking in-place GraphicsBootstrapper {} ({}) from {}", impl, bootstrapper.name(), jar.getFileName());
					bootstrapper.bootstrap(arguments);
				} catch (Throwable t) {
					throw new IllegalStateException(
							"[AutoModpack] In-place GraphicsBootstrapper " + impl + " from " + jar.getFileName() + " failed; refusing to continue", t);
				}
			}
		}
	}
}
