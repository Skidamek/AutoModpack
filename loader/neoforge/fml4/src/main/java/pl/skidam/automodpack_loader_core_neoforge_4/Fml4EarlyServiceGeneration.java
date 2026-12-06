package pl.skidam.automodpack_loader_core_neoforge_4;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LoaderServicePaths;
import pl.skidam.automodpack_loader_core_modlauncher.EarlyServiceProfile;

/**
 * NeoForge fml4's slice of the shared ModLauncher early-service bridge: the neoforgespi service files
 * it hosts, its standalone-mod probe, and its display/argument names. Every type here is a string,
 * a JDK type or a shared core type, so loading this class never links a NeoForge SPI class; the
 * loader-internal probe below degrades to its built-in fallback when the constant is absent.
 */
final class Fml4EarlyServiceGeneration {

	private Fml4EarlyServiceGeneration() {}

	static final String ARGUMENT_PREFIX = "automodpack_early_services_neoforge";

	static final String GRAPHICS_BOOTSTRAPPER_SERVICE = LoaderServicePaths.NEOFORGE_GRAPHICS_BOOTSTRAPPER;
	static final String CANDIDATE_LOCATOR_SERVICE = LoaderServicePaths.NEOFORGE_CANDIDATE_LOCATOR;
	static final String DEPENDENCY_LOCATOR_SERVICE = LoaderServicePaths.NEOFORGE_DEPENDENCY_LOCATOR;
	static final String LANGUAGE_LOADER_SERVICE = LoaderServicePaths.NEOFORGE_LANGUAGE_LOADER;
	static final String COREMOD_SERVICE = LoaderServicePaths.NEOFORGE_COREMOD;
	static final String TRANSFORMATION_SERVICE = LoaderServicePaths.TRANSFORMATION_SERVICE;
	static final String MOD_FILE_READER_SERVICE = LoaderServicePaths.NEOFORGE_MOD_FILE_READER;

	// Services that require active work to run in place (fired/invoked/forwarded by EarlyServiceLayer).
	// A jar must declare at least one of these at its root to be worth bootstrapping in place; these
	// are also exactly the services whose impl class names we read.
	static final List<String> ACTIVELY_RUN_SERVICES = List.of(GRAPHICS_BOOTSTRAPPER_SERVICE, CANDIDATE_LOCATOR_SERVICE, DEPENDENCY_LOCATOR_SERVICE,
			MOD_FILE_READER_SERVICE, COREMOD_SERVICE, TRANSFORMATION_SERVICE);

	// Every service we can host from the active projection, so a mod shipping only these never needs
	// copying: the actively-run ones above, plus language loaders (passive - picked up from the GAME
	// layer). ImmediateWindowProvider is deliberately NOT here: NeoForge picks the provider and
	// creates the window in one call, before anything we can do from the active projection.
	static final Set<String> HANDLEABLE_SERVICES = Stream.concat(ACTIVELY_RUN_SERVICES.stream(), Stream.of(LANGUAGE_LOADER_SERVICE))
			.collect(Collectors.toUnmodifiableSet());

	private static final Logger LOGGER = LogManager.getLogger(Fml4EarlyServiceGeneration.class);

	private static volatile Set<String> cachedHandledServices;

	// Every service the running loader version actually handles, read from the loader itself
	// (TransformerDiscovererConstants.SERVICES, plus ICoreMod/IModLanguageLoader which FML handles
	// outside that set) rather than a hand-maintained cross-version list. The force-copy decision
	// counts only services in here: one the loader doesn't handle can't be fixed by copying either.
	private static Set<String> resolvedHandledServices() {
		Set<String> services = cachedHandledServices;
		if (services != null) return services;
		services = computeHandledServices();
		cachedHandledServices = services;
		return services;
	}

	private static Set<String> computeHandledServices() {
		Set<String> handled = new HashSet<>();
		try {
			Class<?> constants = Class.forName("net.neoforged.fml.loading.TransformerDiscovererConstants");
			Object services = constants.getField("SERVICES").get(null);
			if (services instanceof Set<?> names) {
				for (Object name : names) {
					// SERVICES holds dotted class names (Class.getName()); a service file is the same.
					handled.add("META-INF/services/" + String.valueOf(name).replace('/', '.'));
				}
			}
		} catch (Throwable t) {
			// Optional probe: the internal constant may be absent or renamed on a loader version, so the
			// fallback below is the intended path there, not a degraded boot.
			LOGGER.warn("[AutoModpack] Could not read the loader's early-service list (the internal constant may be absent on this version); using the built-in fallback", t);
			handled.addAll(HANDLEABLE_SERVICES);
			handled.add(MOD_FILE_READER_SERVICE);
			handled.add(LoaderServicePaths.NEOFORGE_IMMEDIATE_WINDOW_PROVIDER);
		}
		handled.add(COREMOD_SERVICE); // ICoreMod - collected by FML's coremod pass
		handled.add(LANGUAGE_LOADER_SERVICE); // IModLanguageLoader
		return Set.copyOf(handled);
	}

	static final EarlyServiceProfile PROFILE = new EarlyServiceProfile(TRANSFORMATION_SERVICE, resolvedHandledServices(), ACTIVELY_RUN_SERVICES, HANDLEABLE_SERVICES,
			"FML Early Services", fs -> Files.exists(fs.getPath("META-INF/neoforge.mods.toml")), facts -> true, Fml4EarlyServiceGeneration::skipGameBridge);

	private static boolean skipGameBridge(Path jar) {
		// A standalone coremod that is itself a mod (root neoforge.mods.toml) was added to the
		// GAME layer as its real self by EarlyModLocator, so its outer classes already resolve
		// there - bridging would redirect them to the child, whose loader does NOT transform
		// classes (mixins into that mod would silently stop applying). Everything else - plain
		// early services (Sodium) AND non-standalone coremods whose outer jar owns the mixins
		// (Sinytra Connector) - resolves through the bridge, with no game-library copy.
		return EarlyServiceLayer.isCoremodJar(jar) && EarlyServiceLayer.isStandaloneModFile(jar);
	}
}
