package pl.skidam.automodpack_loader_core_forge;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LoaderServicePaths;
import pl.skidam.automodpack_core.loader.ServiceJarIndex;
import pl.skidam.automodpack_loader_core_modlauncher.EarlyServiceProfile;

/**
 * Legacy Forge's slice of the shared ModLauncher early-service bridge: the forgespi service files it
 * hosts, its own native-exclusion rule, and its display/argument names. Every type here is a string
 * or a shared core type, so loading this class never links a Forge SPI class; the reflective probes
 * below degrade to their built-in fallbacks when a loader version lacks the field.
 */
final class ForgeEarlyServiceGeneration {

	private ForgeEarlyServiceGeneration() {}

	static final String ARGUMENT_PREFIX = "automodpack_early_services";

	static final String CANDIDATE_LOCATOR_SERVICE = LoaderServicePaths.FORGE_MOD_LOCATOR;
	static final String DEPENDENCY_LOCATOR_SERVICE = LoaderServicePaths.FORGE_DEPENDENCY_LOCATOR;
	static final String LANGUAGE_LOADER_SERVICE = LoaderServicePaths.FORGE_LANGUAGE_PROVIDER;
	static final String TRANSFORMATION_SERVICE = LoaderServicePaths.TRANSFORMATION_SERVICE;

	// Services requiring active work: candidate/dependency locators are replayed, and a
	// transformation service's lifecycle is forwarded (see AutoModpackTransformationService).
	static final List<String> ACTIVELY_RUN_SERVICES = List
			.of(CANDIDATE_LOCATOR_SERVICE, DEPENDENCY_LOCATOR_SERVICE, TRANSFORMATION_SERVICE);

	// Every service hostable from the active projection without copying: the actively-run ones above,
	// plus language providers (passive - picked up from the GAME layer).
	static final Set<String> HANDLEABLE_SERVICES = Stream
			.concat(ACTIVELY_RUN_SERVICES.stream(), Stream.of(LANGUAGE_LOADER_SERVICE))
			.collect(Collectors.toUnmodifiableSet());

	private static final Logger LOGGER = LogManager.getLogger(ForgeEarlyServiceGeneration.class);

	// The services the running Forge's ModDirTransformerDiscoverer claims for the SERVICE layer, read from its SERVICES
	// field (1.19.2+; 1.18.2 hardcodes the check, hence the fallback in computeNativeExclusionServices).
	private static final Set<String> NATIVE_EXCLUSION_SERVICES = computeNativeExclusionServices();

	// Every service this Forge version handles: the natively excluded set, plus IDependencyLocator (run post-discovery) and language providers.
	private static Set<String> handledServices() {
		Set<String> services = new HashSet<>(NATIVE_EXCLUSION_SERVICES);
		services.add(DEPENDENCY_LOCATOR_SERVICE);
		services.add(LANGUAGE_LOADER_SERVICE);
		return Set.copyOf(services);
	}

	private static Set<String> computeNativeExclusionServices() {
		Set<String> excluded = new HashSet<>();
		try {
			Class<?> discoverer = Class.forName("net.minecraftforge.fml.loading.ModDirTransformerDiscoverer");
			Field field = discoverer.getDeclaredField("SERVICES");
			field.setAccessible(true);
			Object services = field.get(null);
			if (services instanceof Set<?> names) {
				for (Object name : names) {
					// SERVICES holds dotted class names; we compare full service-file paths elsewhere.
					excluded.add("META-INF/services/" + name);
				}
			}
		} catch (Throwable t) {
			// Optional probe: the SERVICES field exists on 1.19.2+ only, so its absence on an older
			// loader is expected and the built-in list is a correct fallback, not a degraded boot.
			LOGGER.warn(
					"[AutoModpack] Could not read the loader's early-service list (not present before 1.19.2); using the built-in fallback ({}: {})",
					t.getClass().getName(), t.getMessage());
			excluded.add(CANDIDATE_LOCATOR_SERVICE);
			excluded.add(TRANSFORMATION_SERVICE);
		}
		return Set.copyOf(excluded);
	}

	static final EarlyServiceProfile PROFILE = new EarlyServiceProfile(
			TRANSFORMATION_SERVICE, handledServices(), ACTIVELY_RUN_SERVICES, HANDLEABLE_SERVICES,
			"AutoModpack Early Services", null, ForgeEarlyServiceGeneration::nativelyServiceClaimed, jar -> false);

	private static boolean nativelyServiceClaimed(ServiceJarIndex.Facts<?> facts) {
		for (String service : facts.serviceImpls().keySet()) {
			if (NATIVE_EXCLUSION_SERVICES.contains(service)) return true;
		}
		return false;
	}
}
