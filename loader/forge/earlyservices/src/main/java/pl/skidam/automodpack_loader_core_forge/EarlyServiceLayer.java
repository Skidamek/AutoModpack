package pl.skidam.automodpack_loader_core_forge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraftforge.fml.loading.FMLLoader;
import net.minecraftforge.forgespi.locating.IDependencyLocator;
import net.minecraftforge.forgespi.locating.IModFile;
import net.minecraftforge.forgespi.locating.IModLocator;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_loader_core_forge.mods.ModpackLoader;
import pl.skidam.automodpack_loader_core_modlauncher.EarlyServiceBridgePlugin;
import pl.skidam.automodpack_loader_core_modlauncher.ModLauncherEarlyServiceBridge;

/**
 * Forge's analog of the NeoForge fml4 {@code EarlyServiceLayer}: both loaders run on the same
 * ModLauncher/securejarhandler module-layer machinery ({@code cpw.mods.*}), so the core mechanism -
 * a shared child SERVICE {@link ModuleLayer} for the modpack's early-service jars, bridged into the
 * GAME classloader - is unchanged. Forge has no pre-ModLauncher hook, so {@link #bootstrap} instead
 * runs from {@link AutoModpackTransformationService#onLoad}, the earliest point ModLauncher hands
 * control to AutoModpack. Forge's {@code ICoreMod} coremod system is not supported (rare, JS-based,
 * not a per-jar SPI).
 *
 * <p>
 * Handled services - {@code ITransformationService} (forwarded by
 * {@link AutoModpackTransformationService}), {@code IModLocator}, and {@code IDependencyLocator} -
 * let a mod shipping only these load straight from the active projection with no copy.
 *
 * <p>
 * The ModLauncher-family machinery this shares with NeoForge fml4 - facts, eligibility, the
 * child-layer build, the {@code ITransformationService} forwarding engine and the GAME-classloader
 * bridge - lives in {@link ModLauncherEarlyServiceBridge}. What stays here is Forge-only: its
 * forgespi locator replay and the legacy hosted-dependency pass.
 */
public final class EarlyServiceLayer {
	private static final Logger LOGGER = LogManager.getLogger(EarlyServiceLayer.class);

	// Forge's early-service bootstrap must run exactly once; its locator pass can ask more than once.
	private static final AtomicBoolean BOOTSTRAPPED = new AtomicBoolean(false);

	private EarlyServiceLayer() {}

	// FML's launch argument map, captured from our dispatchers' initArguments so hosted locators get
	// the same call natively-visible ones get. Null before FML's discovery setup; replaying without it
	// would run a locator with incomplete state, so that is a hard failure (see runInitArguments).
	private static volatile Map<String, ?> launchArguments;

	// Candidate locator instances, keyed by jar and impl. Forge 1.18.2 serves its candidate and
	// dependency passes from the same IModLocator list and calls both hooks on one instance; reusing
	// them here keeps a stateful locator from seeing a second, empty one.
	private static final Map<LocatorKey, Object> CANDIDATE_INSTANCES = new ConcurrentHashMap<>();

	private record LocatorKey(Path jar, String impl) {}

	public static void captureLaunchArguments(Map<String, ?> arguments) {
		launchArguments = arguments;
	}

	/**
	 * Builds one shared child SERVICE layer for every eligible modpack-folder early-service jar,
	 * registers it, instantiates each jar's declared {@code ITransformationService}(s) (forwarded
	 * lazily by {@link AutoModpackTransformationService}), and replays each jar's candidate/dependency
	 * locators so their real (inner) mods are discovered. Idempotent - safe to call from every
	 * {@link EarlyModLocator} invocation.
	 */
	public static void bootstrap() {
		if (!BOOTSTRAPPED.compareAndSet(false, true)) return;

		// Early-service hosting serves the client's active projection; a dedicated server has none.
		if (!Environment.current().isClient()) return;

		try {
			// Preload owns what this launch loads; host early services only for jars on that list, so a
			// projection that was skipped (no active state, pinned conflicts, standard-mods duplicates)
			// is never half-bootstrapped.
			List<Path> earlyServiceJars = ModpackLoader.modsToLoad.stream()
					.filter(jar -> ModLauncherEarlyServiceBridge.eligibleForInPlace(jar, ForgeEarlyServiceGeneration.PROFILE)).toList();
			if (earlyServiceJars.isEmpty()) return;

			LOGGER.info("[AutoModpack] Bootstrapping {} early-service mod(s) from the active projection in place", earlyServiceJars.size());

			ModuleLayer serviceLayer = EarlyServiceLayer.class.getModule().getLayer();
			if (serviceLayer == null) {
				LOGGER.warn("[AutoModpack] Not running on a module layer, cannot bootstrap early services in place");
				return;
			}

			ModLauncherEarlyServiceBridge.buildChildLayers(earlyServiceJars, serviceLayer, ForgeEarlyServiceGeneration.PROFILE.childLoaderName());
			ModLauncherEarlyServiceBridge.instantiateTransformationServices(ForgeEarlyServiceGeneration.PROFILE);
			EarlyServiceBridgePlugin.registerFirst(() -> ModLauncherEarlyServiceBridge.bridgeEarlyServicesToGameLayer(ForgeEarlyServiceGeneration.PROFILE.skipGameBridge()));
		} catch (Throwable t) {
			LOGGER.error("[AutoModpack] Early-service bootstrap failed", t);
			// Bootstrap failures must crash the launch; swallowing them would boot without the pack (see the NeoForge twins).
			throw new RuntimeException("AutoModpack early-service bootstrap failed", t);
		}
	}

	/**
	 * Runs the {@code IModLocator}s declared inside an early-service jar, merging their results into
	 * {@code out} - how a modpack-folder split-jar mod loads its real (inner) mod jar.
	 *
	 * <p>
	 * Invoked by reflection, not a static cast: {@code scanMods()}'s return type differs between
	 * Forge 1.18.2 and ~1.19+ ({@code ModFileOrException} doesn't exist pre-1.19), and this module
	 * compiles once against a single forgespi version for both.
	 *
	 * <p>
	 * Each instance is also kept for 1.18.2's dependency pass (see
	 * {@link #runLegacyHostedDependencyLocators}), and gets {@code initArguments} first, exactly as
	 * FML calls it on the natively-discovered instance before discovery.
	 */
	public static void runCandidateLocators(Path jar, List<Object> out) {
		ModLauncherEarlyServiceBridge.runLocators(jar, ForgeEarlyServiceGeneration.CANDIDATE_LOCATOR_SERVICE, "candidate locator", ForgeEarlyServiceGeneration.PROFILE,
				(locator, impl, source) -> {
					runInitArguments(locator, impl, source);
					CANDIDATE_INSTANCES.put(new LocatorKey(source, impl), locator);
					LOGGER.debug("[AutoModpack] Running in-place candidate locator {} from {}", impl, source.getFileName());
					List<?> result = (List<?>) locator.getClass().getMethod("scanMods").invoke(locator);
					out.addAll(result);
				});
	}

	/**
	 * Replays every registered early-service jar's declared dependency locators into {@code out} - the
	 * whole hosted dependency pass for Forge 1.19+, whose forgespi has a standalone
	 * {@code IDependencyLocator} with {@code scanMods(Iterable)}.
	 */
	public static void runHostedDependencyLocators(Iterable<IModFile> loadedMods, List<IModFile> out) {
		for (Path jar : ModLauncherEarlyServiceBridge.registeredJars()) {
			runDependencyLocators(jar, loadedMods, out);
		}
	}

	/**
	 * Forge 1.19+ only. Replays exactly the {@code IDependencyLocator} services a jar declares - the
	 * set FML would have ServiceLoaded natively. A class merely exposing {@code scanMods(Iterable)}
	 * is not enough: on ~1.19+ the candidate {@code IModLocator} interface has no such method, so a
	 * provider that happens to carry one is not a provider FML would ever run.
	 */
	private static void runDependencyLocators(Path jar, Iterable<IModFile> loadedMods, List<IModFile> out) {
		ModLauncherEarlyServiceBridge.runLocators(jar, ForgeEarlyServiceGeneration.DEPENDENCY_LOCATOR_SERVICE, "dependency locator", ForgeEarlyServiceGeneration.PROFILE,
				(locator, impl, source) -> {
					runInitArguments(locator, impl, source);
					LOGGER.debug("[AutoModpack] Running in-place dependency locator {} from {}", impl, source.getFileName());
					Method scanMods;
					try {
						scanMods = locator.getClass().getMethod("scanMods", Iterable.class);
					} catch (Throwable t) {
						throw new IllegalStateException("[AutoModpack] Dependency locator " + impl + " from " + source.getFileName()
								+ " does not implement scanMods(Iterable); refusing to skip the mod it supplies", t);
					}
					invokeScanMods(scanMods, locator, impl, source, loadedMods, out);
				});
	}

	/**
	 * Forge 1.18.2's dependency pass: that generation has no standalone {@code IDependencyLocator},
	 * so a dependency locator is an {@code IModLocator} that carries its logic in
	 * {@code scanMods(Iterable)} (its no-arg {@code scanMods()}, run in the candidate phase, finds
	 * nothing). FML calls both hooks on the same instance, so the candidate instance is reused here
	 * with the state and arguments it already received. Instances without the hook are plain
	 * candidate locators and are skipped, exactly as FML skips them.
	 */
	public static void runLegacyHostedDependencyLocators(Iterable<IModFile> loadedMods, List<IModFile> out) {
		for (Path jar : ModLauncherEarlyServiceBridge.registeredJars()) {
			if (ModLauncherEarlyServiceBridge.classLoaderFor(jar) == null) continue;
			for (String impl : ModLauncherEarlyServiceBridge.serviceImpls(jar, ForgeEarlyServiceGeneration.CANDIDATE_LOCATOR_SERVICE,
					ForgeEarlyServiceGeneration.PROFILE)) {
				Object locator = CANDIDATE_INSTANCES.get(new LocatorKey(jar, impl));
				if (locator == null)
					throw new IllegalStateException(
							"[AutoModpack] Candidate locator " + impl + " from " + jar.getFileName() + " did not run in the candidate pass; refusing to skip the dependency hook FML would have run");
				Method scanMods;
				try {
					scanMods = locator.getClass().getMethod("scanMods", Iterable.class);
				} catch (NoSuchMethodException e) {
					// Optional hook: a candidate-only IModLocator has no scanMods(Iterable), so FML runs
					// nothing for it in the dependency pass either; skipping it is correct, not a failure.
					LOGGER.debug("[AutoModpack] Candidate locator {} from {} declares no scanMods(Iterable), nothing to run in the dependency pass", impl, jar.getFileName());
					continue;
				} catch (Throwable t) {
					throw new IllegalStateException("[AutoModpack] Dependency locator " + impl + " from " + jar.getFileName() + " failed; refusing to continue with the mod silently missing", t);
				}
				LOGGER.debug("[AutoModpack] Running in-place dependency locator {} (candidate instance) from {}", impl, jar.getFileName());
				invokeScanMods(scanMods, locator, impl, jar, loadedMods, out);
			}
		}
	}

	private static void runInitArguments(Object locator, String impl, Path jar) {
		Map<String, ?> arguments = launchArguments;
		if (arguments == null)
			throw new IllegalStateException("[AutoModpack] FML never supplied launch arguments before replaying " + impl + " from " + jar.getFileName() + "; refusing to run it with incomplete state");
		try {
			locator.getClass().getMethod("initArguments", Map.class).invoke(locator, arguments);
		} catch (Throwable t) {
			throw new IllegalStateException("[AutoModpack] initArguments failed for in-place locator " + impl + " from " + jar.getFileName() + "; refusing to continue", t);
		}
	}

	private static void invokeScanMods(Method scanMods, Object locator, String impl, Path jar, Iterable<IModFile> loadedMods, List<IModFile> out) {
		try {
			@SuppressWarnings("unchecked")
			List<IModFile> result = (List<IModFile>) scanMods.invoke(locator, loadedMods);
			if (result != null) out.addAll(result);
		} catch (Throwable t) {
			throw new IllegalStateException("[AutoModpack] Dependency locator " + impl + " from " + jar.getFileName() + " failed; refusing to continue with the mod silently missing", t);
		}
	}

	public static List<Path> registeredJars() {
		return ModLauncherEarlyServiceBridge.registeredJars();
	}

	/**
	 * Fixes both ends of FML's dependency pass on Forge 1.19+.
	 *
	 * <p>
	 * Front: the embedded impl mod file is moved ahead of every other dependency locator, in
	 * particular Forge's {@code JarInJarDependencyLocator}, which expands its nested MixinExtras.
	 * Natively that impl is a candidate-phase mod file, so every dependency locator sees it; the
	 * in-place flow adds it during the dependency pass, and only an explicit move reproduces that
	 * guarantee. Failing to establish it crashes: a mixin class missing its library fails far from
	 * the cause.
	 *
	 * <p>
	 * Back: {@link HostedDependencyLocator} is appended after every native locator, so the hosted
	 * jars' dependency locators run against the complete native mod list, including the jar-in-jar
	 * modules JarInJar just contributed. Connector natively enforces the same position for itself
	 * by sorting this list from its candidate locator; a hosted Connector is not in the list, so
	 * its sort can never move it. A locator at this position does not get its own output expanded
	 * by JarInJar - native locators after JarInJar, Connector included, have the same boundary.
	 *
	 * <p>
	 * Both ends are handled in one reflection step so they cannot straddle a native locator's own
	 * reordering, and the front move happens even when no hosted dependency locator exists.
	 */
	public static void orderDependencyLocators() {
		boolean hostedDependencyPass = ModLauncherEarlyServiceBridge.registeredJars().stream()
				.anyMatch(jar -> !ModLauncherEarlyServiceBridge.serviceImpls(jar, ForgeEarlyServiceGeneration.DEPENDENCY_LOCATOR_SERVICE,
						ForgeEarlyServiceGeneration.PROFILE).isEmpty());
		List<IDependencyLocator> locators = pinFirstLocator("dependencyLocatorList", DependencyLocatorDispatcher.class, "dependency locator",
				"[AutoModpack] Could not order FML's dependency locators; refusing to launch with the embedded impl or hosted locators in an unproven position");

		if (hostedDependencyPass && locators.stream().noneMatch(HostedDependencyLocator.class::isInstance)) locators.add(new HostedDependencyLocator());
		LOGGER.debug("[AutoModpack] Dependency locators ordered: embedded impl first{} ({} locator(s))", hostedDependencyPass ? ", hosted pass last" : "", locators.size());
	}

	/**
	 * Forge 1.18.2's dependency pass is its mod locator list, and this locator's dependency hook runs
	 * during FML's iteration of that same list. Moving the dispatcher to the front makes the embedded
	 * impl mod file visible to {@code JarInJarDependencyLocator} there too, matching
	 * {@link #orderDependencyLocators()} on 1.19+. A {@link Collections#swap} leaves the list's mod
	 * count untouched, so it is safe while FML iterates it; the element moved back is one FML has
	 * already visited, so no candidate locator is skipped.
	 */
	public static void pinLegacyModLocatorFirst() {
		List<IModLocator> locators = pinFirstLocator("modLocatorList", ModLocatorDispatcher.class, "mod locator",
				"[AutoModpack] Could not move the embedded impl mod locator ahead of JarInJar; refusing to launch with its nested MixinExtras unexpanded");
		LOGGER.debug("[AutoModpack] Embedded impl mod locator pinned first ({} locator(s))", locators.size());
	}

	private static <T> List<T> pinFirstLocator(String fieldName, Class<?> type, String description, String failureMessage) {
		try {
			Method getDiscoverer = FMLLoader.class.getDeclaredMethod("getModDiscoverer");
			getDiscoverer.setAccessible(true);
			Object discoverer = getDiscoverer.invoke(null);
			Field field = discoverer.getClass().getDeclaredField(fieldName);
			field.setAccessible(true);
			@SuppressWarnings("unchecked")
			List<T> locators = (List<T>) field.get(discoverer);
			int index = 0;
			while (index < locators.size() && !type.isInstance(locators.get(index))) index++;
			if (index >= locators.size()) throw new IllegalStateException("AutoModpack's own " + description + " is missing from FML's list");
			if (index > 0) {
				Collections.swap(locators, 0, index);
				LOGGER.debug("[AutoModpack] Moved the embedded impl {} to the front (was at position {})", description, index);
			}
			return locators;
		} catch (Throwable t) {
			throw new IllegalStateException(failureMessage, t);
		}
	}

	/**
	 * Points the GAME classloader at each in-place early-service jar's child SERVICE layer, wiring
	 * {@code cpw.mods.cl} parentLoaders/resolvedRoots and JPMS module reads so GAME-layer code (e.g.
	 * Mixin) can see and load the early-service jar's outer classes/resources.
	 */
	public static void bridgeEarlyServicesToGameLayer() {
		// Every registered jar is one native Forge would exclude from mod discovery (see
		// eligibleForInPlace), so none of them has a GAME-layer twin to shadow - bridge them all.
		ModLauncherEarlyServiceBridge.bridgeEarlyServicesToGameLayer(ForgeEarlyServiceGeneration.PROFILE.skipGameBridge());
	}

	public static boolean isEarlyServiceJar(Path jar) {
		return ModLauncherEarlyServiceBridge.isEarlyServiceJar(jar);
	}

}
