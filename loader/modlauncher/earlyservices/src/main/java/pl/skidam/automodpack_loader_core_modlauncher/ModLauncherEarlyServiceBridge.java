package pl.skidam.automodpack_loader_core_modlauncher;

import java.io.IOException;
import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import cpw.mods.cl.JarModuleFinder;
import cpw.mods.cl.ModuleClassLoader;
import cpw.mods.jarhandling.SecureJar;
import cpw.mods.modlauncher.api.IEnvironment;
import cpw.mods.modlauncher.api.IModuleLayerManager;
import cpw.mods.modlauncher.api.ITransformationService;
import cpw.mods.modlauncher.api.IncompatibleEnvironmentException;
import joptsimple.OptionSpecBuilder;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.ServiceJarIndex;

/**
 * The ModLauncher-family half of both loaders' {@code EarlyServiceLayer}: the shared bootstrap, the child-layer build,
 * the GAME-classloader bridge, the in-place {@code ITransformationService} forwarding and the child-layer registry are
 * identical across legacy Forge and NeoForge fml4 and live here once; each loader's {@code EarlyServiceLayer} keeps only
 * its SPI-specific constants, eligibility rules and locator replay.
 *
 * <p>
 * Compiled against legacy Forge's republished ModLauncher and relocated into both jars: every {@code cpw.mods.*} type
 * here is erasure-identical in modlauncher 9/10 (Forge) and 11 (NeoForge fml4). The flat-classloader NeoForge
 * generation never links this class.
 *
 * <p>
 * Hosting the jars in place instead of copying them into {@code mods/} is deliberate: a copy breaks the promise that
 * {@code mods/} stays clean and needs stale-copy and Windows-lock recovery for jars the loader holds open.
 */
public final class ModLauncherEarlyServiceBridge {
	private static final Logger LOGGER = LogManager.getLogger(ModLauncherEarlyServiceBridge.class);

	private ModLauncherEarlyServiceBridge() {}

	// A handled modpack jar's child SERVICE layer classloader/layer, plus its own module name on
	// that (shared) layer, so the GAME-layer bridge can scope its work to this jar alone.
	private record JarService(ClassLoader classLoader, ModuleLayer layer, String moduleName) {}

	// Maps each handled modpack jar to its child-layer classloader/layer. Populated by each loader's
	// bootstrapper (NeoForge fml4's EarlyServiceBootstrapper, Forge's bootstrap()).
	private static final Map<Path, JarService> JAR_SERVICES = new ConcurrentHashMap<>();

	// Registration order, kept beside JAR_SERVICES because a ConcurrentHashMap cannot preserve it.
	// Replay order is the projection's order, so two launches of the same pack do the same work in
	// the same sequence instead of following a hash map's whim.
	private static final List<Path> REGISTRATION_ORDER = new CopyOnWriteArrayList<>();

	// ITransformationService instances instantiated in place per jar, kept so the forwarding service
	// injected into ModLauncher (each loader's AutoModpackTransformationService) can run their
	// completeScan at the native, post-discovery time - when its returned resources still reach the
	// GAME/PLUGIN layers.
	private static final Map<Path, List<ITransformationService>> TRANSFORMATION_SERVICES = new ConcurrentHashMap<>();

	// The GAME-layer bridge must run exactly once, from the injected launch plugin's
	// initializeLaunch (see EarlyServiceBridgePlugin), before Mixin loads any outer class.
	private static final AtomicBoolean GAME_BRIDGE_DONE = new AtomicBoolean(false);

	// Every package routed from GAME's parentLoaders into a child SERVICE layer, across all bridged
	// jars. Shared (not per-jar) so a child's fallback wrapper (see NonReentrantGameFallback) refuses
	// ANY package we routed away from GAME, regardless of which child loader owns it - otherwise
	// GAME -> childA -> (fallback) -> GAME -> childB could still ping-pong.
	private static final Set<String> BRIDGED_PACKAGES = ConcurrentHashMap.newKeySet();

	public static void register(Path jar, ClassLoader serviceClassLoader, ModuleLayer childLayer, String moduleName) {
		Path key = canonical(jar);
		JAR_SERVICES.put(key, new JarService(serviceClassLoader, childLayer, moduleName));
		if (!REGISTRATION_ORDER.contains(key)) REGISTRATION_ORDER.add(key);
	}

	public static boolean isEarlyServiceJar(Path jar) {
		return jar != null && JAR_SERVICES.containsKey(canonical(jar));
	}

	public static ClassLoader classLoaderFor(Path jar) {
		if (jar == null) return null;
		JarService service = JAR_SERVICES.get(canonical(jar));
		return service == null ? null : service.classLoader();
	}

	public static List<Path> registeredJars() {
		return List.copyOf(REGISTRATION_ORDER);
	}

	// Per-jar facts come from the shared ServiceJarIndex, scoped to the generation's handled and
	// replayed services so a legacy/removed SPI cannot make a jar look unhostable.
	public static ServiceJarIndex.Facts<?> facts(Path jar, EarlyServiceProfile profile) {
		ServiceJarIndex.ExtraFacts<Boolean> extraFacts = profile.extraFacts();
		if (extraFacts == null) {
			return ServiceJarIndex.facts(jar, profile.handledServices(), profile.activelyRunServices());
		}
		return ServiceJarIndex.facts(jar, profile.handledServices(), profile.activelyRunServices(), extraFacts);
	}

	public static List<String> serviceImpls(Path jar, String serviceFile, EarlyServiceProfile profile) {
		return facts(jar, profile).implsOf(serviceFile);
	}

	/**
	 * Whether this jar's early services can all run from the active projection: it must declare at
	 * least one actively-run service, ship no service outside the generation's handleable set, and
	 * pass the generation's own native-claim rule.
	 */
	public static boolean eligibleForInPlace(Path jar, EarlyServiceProfile profile) {
		ServiceJarIndex.Facts<?> facts = facts(jar, profile);
		return !facts.serviceImpls().isEmpty() && profile.handleableServices().containsAll(facts.services())
				&& profile.nativelyServiceClaimed().test(facts);
	}

	public static void forEachRegistered(BiConsumer<Path, ClassLoader> consumer) {
		for (Path jar : REGISTRATION_ORDER) {
			JarService service = JAR_SERVICES.get(jar);
			if (service != null) consumer.accept(jar, service.classLoader());
		}
	}

	// Stable key so a jar matches whether reached via a relative or absolute path. Purely lexical
	// (no toRealPath()): writer and readers all derive paths from listing the same modpack mods/
	// folder, so lexical equality already holds and a real filesystem stat is avoided.
	public static Path canonical(Path jar) {
		return jar.toAbsolutePath().normalize();
	}

	/**
	 * The client-side bootstrap every ModLauncher-family generation shares: selects the active projection's eligible
	 * jars, builds one shared child SERVICE layer, hands the registered jars to the generation's own replay, then
	 * instantiates its transformation services and schedules the GAME-layer bridge. A dedicated server has no active
	 * projection, so it hosts nothing.
	 *
	 * <p>
	 * {@code replayHosted} is the generation's only extra step (fml4 fires the jars' own {@code GraphicsBootstrapper}s
	 * once the layer exists); everything else is identical across legacy Forge and fml4, so it lives here once.
	 */
	public static void bootstrap(EarlyServiceProfile profile, Consumer<List<Path>> replayHosted) {
		// Early-service hosting serves the client's active projection; a dedicated server has none.
		if (!Environment.current().isClient()) return;

		// Preload owns what this launch loads; host early services only for jars on that list, so a
		// projection that was skipped (no active state, pinned conflicts, standard-mods duplicates)
		// is never half-bootstrapped.
		List<Path> earlyServiceJars = LoaderServices.loadPlan()
				.mods()
				.stream()
				.filter(jar -> eligibleForInPlace(jar, profile))
				.toList();
		if (earlyServiceJars.isEmpty()) return;

		LOGGER.info(
				"[AutoModpack] Bootstrapping {} early-service mod(s) from the active projection in place",
				earlyServiceJars.size());

		ModuleLayer serviceLayer = ModLauncherEarlyServiceBridge.class.getModule().getLayer();
		if (serviceLayer == null) {
			throw new IllegalStateException(
					"[AutoModpack] Not running on a module layer, cannot bootstrap early services in place");
		}

		List<Path> registered = buildChildLayers(earlyServiceJars, serviceLayer, profile.childLoaderName());
		replayHosted.accept(registered);
		instantiateTransformationServices(profile);
		EarlyServiceBridgePlugin.registerFirst(() -> bridgeEarlyServicesToGameLayer(profile.skipGameBridge()));
	}

	/**
	 * Resolves the jars into ONE shared child configuration/layer/classloader, mirroring the loader's own SERVICE-layer
	 * {@code Configuration.resolveAndBind}, so a split or dependent early-service jar resolves as it would natively. If
	 * the batch fails (e.g. duplicate automatic module names), each jar is retried alone; cross-jar {@code requires}
	 * edges are lost in that degraded mode. A jar that fails every attempt throws: a silently absent mod is refused.
	 * {@code loaderName} is the child {@link ModuleClassLoader}'s display name.
	 */
	public static List<Path> buildChildLayers(List<Path> jars, ModuleLayer serviceLayer, String loaderName) {
		if (jars.isEmpty()) return List.of();
		if (buildAndRegister(jars, serviceLayer, loaderName) == null) return List.copyOf(jars);

		List<Path> registered = new ArrayList<>();
		List<String> unresolvable = new ArrayList<>();
		Throwable cause = null;
		for (Path jar : jars) {
			Throwable failure = buildAndRegister(List.of(jar), serviceLayer, loaderName);
			if (failure == null) {
				registered.add(jar);
			} else {
				unresolvable.add(jar.getFileName().toString());
				cause = failure;
			}
		}
		// A jar that cannot resolve on any layer would load silently absent from the game otherwise.
		if (!unresolvable.isEmpty()) {
			throw new IllegalStateException(
					"[AutoModpack] Could not build a service layer for early-service jar(s) " + unresolvable
							+ "; fix or remove them from the modpack",
					cause);
		}
		return List.copyOf(registered);
	}

	/** Builds and registers one child layer; returns the failure that prevented it, or {@code null} on success. */
	private static Throwable buildAndRegister(List<Path> jars, ModuleLayer serviceLayer, String loaderName) {
		try {
			SecureJar[] secureJars = new SecureJar[jars.size()];
			List<String> moduleNames = new ArrayList<>(jars.size());
			for (int i = 0; i < jars.size(); i++) {
				SecureJar secureJar = SecureJar.from(jars.get(i));
				secureJars[i] = secureJar;
				moduleNames.add(secureJar.name());
			}

			Configuration configuration = serviceLayer.configuration()
					.resolveAndBind(JarModuleFinder.of(secureJars), ModuleFinder.of(), moduleNames);

			List<ModuleLayer> parentLayers = flattenParents(serviceLayer);

			ModuleClassLoader classLoader = new ModuleClassLoader(loaderName, configuration, parentLayers);
			classLoader.setFallbackClassLoader(ModLauncherEarlyServiceBridge.class.getClassLoader());
			ModuleLayer childLayer = ModuleLayer
					.defineModules(configuration, List.of(serviceLayer), name -> classLoader)
					.layer();

			for (int i = 0; i < jars.size(); i++) {
				register(jars.get(i), classLoader, childLayer, moduleNames.get(i));
			}
			return null;
		} catch (Throwable t) {
			LOGGER.error(
					"[AutoModpack] Could not build a service layer for early-service jar(s) {}",
					jars.stream().map(Path::getFileName).toList(), t);
			return t;
		}
	}

	private static List<ModuleLayer> flattenParents(ModuleLayer layer) {
		List<ModuleLayer> result = new ArrayList<>();
		Deque<ModuleLayer> queue = new ArrayDeque<>();
		queue.add(layer);
		while (!queue.isEmpty()) {
			ModuleLayer current = queue.poll();
			if (!result.contains(current)) {
				result.add(current);
				queue.addAll(current.parents());
			}
		}
		return result;
	}

	public static void addTransformationService(Path jar, ITransformationService service) {
		Path key = canonical(jar);
		TRANSFORMATION_SERVICES.computeIfAbsent(key, k -> new ArrayList<>()).add(service);
		if (!REGISTRATION_ORDER.contains(key)) REGISTRATION_ORDER.add(key);
	}

	/**
	 * Instantiates every registered jar's declared transformation services for forwarding. Does NOT call any lifecycle
	 * method on them: {@code AutoModpackTransformationService}, a real natively ServiceLoader-discovered
	 * {@code ITransformationService}, drives {@code onLoad}/{@code initialize}/{@code beginScanning}/{@code completeScan}/
	 * {@code transformers} itself, forwarding each call at the exact moment ModLauncher's own
	 * {@code TransformationServicesHandler} makes it - which is always correctly ordered relative to everything else
	 * (window-provider assignment, other services' onLoad/initialize) because that ordering is ModLauncher's own native
	 * invariant, not something we reconstruct by picking a hook point ourselves.
	 */
	public static void instantiateTransformationServices(EarlyServiceProfile profile) {
		forEachRegistered((jar, classLoader) -> {
			for (String impl : serviceImpls(jar, profile.transformationService(), profile)) {
				try {
					ITransformationService service = (ITransformationService) Class.forName(impl, true, classLoader)
							.getDeclaredConstructor()
							.newInstance();
					addTransformationService(jar, service);
					LOGGER.debug(
							"[AutoModpack] Instantiated in-place transformation service {} ({})", impl,
							jar.getFileName());
				} catch (Throwable t) {
					throw new IllegalStateException(
							"[AutoModpack] Failed to instantiate in-place transformation service " + impl + " from "
									+ jar.getFileName() + "; refusing to continue with the mod silently missing",
							t);
				}
			}
		});
	}

	/** Each test starts from no registered service; a launch registers once and never forgets. */
	static void clearTransformationServices() {
		TRANSFORMATION_SERVICES.clear();
	}

	public interface ServiceAction {
		void run(ITransformationService service);
	}

	public interface ServiceQuery<R> {
		List<R> run(ITransformationService service);
	}

	/**
	 * Runs {@code action} against every in-place transformation service with ModLauncher's own semantics: it catches
	 * nothing around a stage, so whatever a service throws fails the launch, here after one line naming that service.
	 */
	public static void forEachTransformationService(String verb, ServiceAction action) {
		for (Path jar : REGISTRATION_ORDER) {
			List<ITransformationService> services = TRANSFORMATION_SERVICES.get(jar);
			if (services == null) continue;
			for (ITransformationService service : services) {
				try {
					action.run(service);
				} catch (Throwable t) {
					LOGGER.error(
							"[AutoModpack] In-place transformation service {} ({}) failed in {}", service.name(),
							jar.getFileName(), verb);
					throw t;
				}
				LOGGER.debug(
						"[AutoModpack] Ran in-place transformation-service {} for {} ({})", verb,
						service.getClass().getName(), jar.getFileName());
			}
		}
	}

	/**
	 * ModLauncher hands every service's {@code onLoad} the names of all services it discovered, so one can stand down for
	 * another (mixin-booster for Connector's {@code connector_loader}). It never discovered the in-place ones, so their
	 * names join its own here: otherwise two in-place services that coordinate by name both take over Mixin.
	 */
	public static void onLoad(IEnvironment environment, Set<String> nativeServices) {
		Set<String> services = new HashSet<>(nativeServices);
		for (Path jar : REGISTRATION_ORDER) {
			List<ITransformationService> inPlace = TRANSFORMATION_SERVICES.get(jar);
			if (inPlace == null) continue;
			for (ITransformationService service : inPlace) services.add(service.name());
		}
		Set<String> allServices = Collections.unmodifiableSet(services);
		// As TransformationServiceDecorator.onLoad and TransformationServicesHandler.validateTransformationServices: an
		// incompatible environment marks the service invalid, and any invalid service fails the launch by name.
		List<String> invalid = new ArrayList<>();
		forEachTransformationService("onLoad", service -> {
			try {
				service.onLoad(environment, allServices);
			} catch (IncompatibleEnvironmentException e) {
				LOGGER.error("[AutoModpack] In-place transformation service {} failed to load", service.name(), e);
				invalid.add(service.name());
			}
		});
		if (!invalid.isEmpty()) throw new IllegalStateException("Invalid Services found " + String.join(",", invalid));
	}

	/**
	 * ModLauncher offers its command-line options only to the services it discovered, so an in-place service's options
	 * ride under the forwarding service's prefix, scoped by its own name; its values then come back through the same
	 * option result, which is never null where an in-place service expects one.
	 */
	public static void arguments(BiFunction<String, String, OptionSpecBuilder> argumentBuilder) {
		forEachTransformationService(
				"arguments", service -> service.arguments(
						(option, description) -> argumentBuilder.apply(service.name() + "." + option, description)));
	}

	public static void argumentValues(ITransformationService.OptionResult option) {
		forEachTransformationService("argumentValues", service -> service.argumentValues(option));
	}

	public static <R> List<R> collectFromTransformationServices(String verb, ServiceQuery<R> query) {
		List<R> results = new ArrayList<>();
		forEachTransformationService(verb, service -> {
			List<R> produced = query.run(service);
			if (produced == null || produced.isEmpty()) return;
			results.addAll(produced);
			LOGGER.debug(
					"[AutoModpack] Forwarded {} {} result(s) from in-place transformation service {}", produced.size(),
					verb, service.getClass().getName());
		});
		return results;
	}

	/** Runs one already-instantiated locator with the caller's generation-specific SPI arguments. */
	@FunctionalInterface
	public interface LocatorInvoker {
		void invoke(Object locator, String impl, Path jar) throws Exception;
	}

	/**
	 * Instantiates every impl of {@code serviceFile} declared by {@code jar}, in file order, and runs
	 * it through {@code invoker}. A jar without a registered classloader, an instantiation failure and
	 * any invoker failure all crash naming the jar: a silently absent mod is never acceptable.
	 */
	public static void runLocators(
			Path jar,
			String serviceFile,
			String kind,
			EarlyServiceProfile profile,
			LocatorInvoker invoker) {
		ClassLoader classLoader = classLoaderFor(jar);
		if (classLoader == null) {
			throw new IllegalStateException(
					"[AutoModpack] No early-service class loader registered for " + jar + "; cannot run its " + kind);
		}
		for (String impl : serviceImpls(jar, serviceFile, profile)) {
			Object locator;
			try {
				locator = Class.forName(impl, true, classLoader).getDeclaredConstructor().newInstance();
			} catch (Throwable t) {
				throw new IllegalStateException(
						"[AutoModpack] Failed to load " + kind + " " + impl + " from " + jar.getFileName()
								+ "; refusing to continue with the mod silently missing",
						t);
			}
			try {
				invoker.invoke(locator, impl, jar);
			} catch (Throwable t) {
				throw new IllegalStateException(
						"[AutoModpack] " + kind + " " + impl + " from " + jar.getFileName()
								+ " failed; refusing to continue with the mod silently missing",
						t);
			}
		}
	}

	/**
	 * Points the GAME classloader at each in-place jar's child SERVICE layer, the layer its services were bootstrapped
	 * on, so the outer classes resolve to the single already-initialised child copy. The inner GAME-layer mod references
	 * outer classes that natively resolve through the SERVICE ancestor; our child is a sibling, so each outer package
	 * becomes a {@code parentLoaders} delegate and each jar's {@code resolvedRoots} entry is added, because Mixin reads
	 * mixin classes as resources. Runs from an {@link EarlyServiceBridgePlugin} {@code initializeLaunch} during
	 * announceLaunch - after the GAME {@code TransformingClassLoader} exists but before Mixin prep loads outer
	 * classes - and is idempotent via {@link #GAME_BRIDGE_DONE}, claimed only with the real GAME classloader in hand.
	 * Each loader's {@code skipJar} decides what is not bridged: NeoForge fml4 skips a standalone coremod added to the
	 * GAME layer as its real self; legacy Forge registers only jars natively excluded from discovery and skips none.
	 */
	public static void bridgeEarlyServicesToGameLayer(Predicate<Path> skipJar) {
		if (GAME_BRIDGE_DONE.get()) return;

		ClassLoader gameClassLoader = resolveGameClassLoader();
		if (!(gameClassLoader instanceof ModuleClassLoader)) {
			// The GAME TransformingClassLoader is not in scope yet (e.g. a launch plugin's
			// addResources runs before it is built). Our launch plugin's initializeLaunch retries
			// later, so do NOT consume the one-shot flag.
			return;
		}

		// We hold the real GAME classloader; claim the bridge exactly once.
		if (!GAME_BRIDGE_DONE.compareAndSet(false, true)) return;

		Map<String, ClassLoader> gameParentLoaders = ModuleClassLoaderAccess.parentLoaders(gameClassLoader);
		Map<String, Object> gamePackageLookup = ModuleClassLoaderAccess.packageLookup(gameClassLoader);
		Map<String, Object> gameResolvedRoots = ModuleClassLoaderAccess.resolvedRoots(gameClassLoader);
		// The GAME module layer, needed to wire JPMS read edges (see linkModuleReads). Resolved from
		// ModLauncher's layer manager, not FMLLoader.getGameLayer() - see gameLayerOrNull.
		ModuleLayer gameLayer = gameLayerOrNull();

		for (Map.Entry<Path, JarService> entry : JAR_SERVICES.entrySet()) {
			Path jar = entry.getKey();
			ClassLoader childLoader = entry.getValue().classLoader();
			// A caller-rejected jar is left alone (see the per-loader EarlyServiceLayer for whose
			// jars are skipped and why), as is anything without a ModuleClassLoader child.
			if (skipJar.test(jar) || !(childLoader instanceof ModuleClassLoader)) continue;

			try {
				// All jars share ONE child loader/layer (see the per-loader bootstrapper), so scope
				// the bridge to THIS jar's own module - iterating the loader's whole packageLookup
				// would also bridge the packages of jars skipped above.
				Module module = entry.getValue().layer().findModule(entry.getValue().moduleName()).orElse(null);
				if (module == null) continue;
				Set<String> childServable = ModuleClassLoaderAccess.packageLookup(childLoader).keySet();
				int bridged = 0;
				int skipped = 0;
				int nativeRouted = 0;
				int unservable = 0;
				for (String pkg : module.getPackages()) {
					// A package GAME's packageLookup already owns is a real GAME module (e.g. an
					// inner mod jar added by its own IDependencyLocator) - packageLookup has
					// precedence over parentLoaders in loadClass, so leave it alone. Stealing it here
					// would make GAME route the package to us while the inner class actually lives on
					// GAME, and our fallback would bounce right back (StackOverflowError - seen live
					// with Ixeris' outer bootstrapper vs. its inner ...-mod.jar).
					if (gamePackageLookup.containsKey(pkg)) {
						skipped++;
						continue;
					}
					// GAME's parentLoaders may already route this package natively (an
					// ancestor-layer module owns it - e.g. a duplicate installation of the same
					// mod sitting in standard mods/, claimed by the SERVICE layer). Native
					// resolution predates us and works; the bridge only ever ADDS routes.
					if (gameParentLoaders.containsKey(pkg)) {
						nativeRouted++;
						continue;
					}
					// The child's live packageLookup is what its loadClass consults; a package it
					// doesn't claim can never be served by it, so routing it there is a dead end.
					if (!childServable.contains(pkg)) {
						unservable++;
						continue;
					}
					// Route the outer package to the child (single class identity).
					gameParentLoaders.put(pkg, childLoader);
					BRIDGED_PACKAGES.add(pkg);
					bridged++;
				}
				// Resources: findResourceList never consults parentLoaders, only the loader's own
				// resolvedRoots, so add this jar's reference too - otherwise Mixin can't read an
				// outer-jar mixin class's bytecode (a resource) and config prep crashes.
				Object root = ModuleClassLoaderAccess.resolvedRoots(childLoader).get(entry.getValue().moduleName());
				if (root != null) gameResolvedRoots.put(entry.getValue().moduleName(), root);
				// The child layer's parents are only [SERVICE, BOOT] (built before GAME existed), so
				// it can't see minecraft/neoforge; point its fallback at a wrapper around GAME now
				// that GAME exists, so an outer class referencing net.minecraft.* resolves - but a
				// class in a package WE routed to some child never bounces back into GAME (see
				// NonReentrantGameFallback).
				((ModuleClassLoader) childLoader).setFallbackClassLoader(
						new NonReentrantGameFallback(gameClassLoader, childLoader, BRIDGED_PACKAGES));
				LOGGER.debug(
						"[AutoModpack] Bridged {} outer package(s) of {} to its early-service layer for in-place class/resource sharing{}",
						bridged, jar.getFileName(),
						skipped > 0 ? " (" + skipped + " shared package(s) left to the GAME layer)" : "");
				logBridgeDiagnostics(
						jar, entry.getValue().moduleName(), childLoader, module, bridged, skipped, nativeRouted,
						unservable);
				// Classloader routing makes the outer classes loadable; JPMS still checks module
				// readability at access time, so wire the read edges a real ancestor layer would give.
				linkModuleReads(gameLayer, entry.getValue().layer(), jar);
			} catch (Throwable t) {
				throw new IllegalStateException(
						"[AutoModpack] Failed to bridge " + jar.getFileName() + " to the GAME layer", t);
			}
		}
	}

	/**
	 * Bridge-time verification: descriptor packages and the child's LIVE {@code packageLookup} come from one
	 * {@code Configuration}, so a "ghost" (in the descriptor, absent from the live map) should be impossible per
	 * securejarhandler's constructor. Ghosts are never routed; this logs any live divergence.
	 */
	private static void logBridgeDiagnostics(
			Path jar,
			String moduleName,
			ClassLoader childLoader,
			Module module,
			int bridged,
			int skipped,
			int nativeRouted,
			int unservable) {
		try {
			Set<String> ghosts = new HashSet<>(module.getPackages());
			ghosts.removeAll(ModuleClassLoaderAccess.packageLookup(childLoader).keySet());
			LOGGER.debug(
					"[AutoModpack] Bridge diag: jar={} module={} childLoader=0x{} routed={} skippedGameOwned={} skippedNativeRoute={} skippedUnservable={} ghost={}",
					jar.getFileName(), moduleName, Integer.toHexString(System.identityHashCode(childLoader)), bridged,
					skipped, nativeRouted, unservable, ghosts.size());
			if (!ghosts.isEmpty()) {
				// Packages present in the module descriptor but absent from the child loader's
				// construction-time packageLookup - a securejarhandler lazy-metadata scan-timing quirk
				// seen only with automatic modules (e.g. Ixeris/asynclogger) under live multi-module
				// resolution. Benign: the additive bridge never touches unrouted packages, so their
				// native resolution is untouched and the classes still load (verified in prod). DEBUG
				// only, so it does not spam production every boot.
				LOGGER.debug(
						"[AutoModpack] Bridge diag: {} ghost package(s) of {} left unrouted (in descriptor, absent from live packageLookup; served natively). First 10: {}",
						ghosts.size(), jar.getFileName(),
						ghosts.stream().sorted().limit(10).collect(Collectors.toList()));
			}
		} catch (Throwable t) {
			LOGGER.warn("[AutoModpack] Bridge diag failed for {}", jar.getFileName(), t);
		}
	}

	/**
	 * Wires JPMS read edges both ways between the GAME layer and a bridged jar's child SERVICE layer. Natively they
	 * form across the SERVICE-&gt;GAME parent boundary via {@code requires}; our child layer is a sibling, so without
	 * them the inner mod hits {@code IllegalAccessError} once {@code ImmediateWindowHandler.acceptGameLayer} runs
	 * {@code updateModuleReads} - on any client launch. Added broadly because the inner module is often automatic;
	 * a read edge only grants access.
	 */
	private static void linkModuleReads(ModuleLayer gameLayer, ModuleLayer childLayer, Path jar) {
		if (gameLayer == null || childLayer == null) return;
		Set<Module> gameModules = gameLayer.modules();
		Set<Module> childModules = childLayer.modules();
		for (Module child : childModules) {
			for (Module game : gameModules) {
				ModuleClassLoaderAccess.addReads(game, child); // inner mod -> outer class
				ModuleClassLoaderAccess.addReads(child, game); // outer class -> minecraft/neoforge
			}
		}
		LOGGER.debug(
				"[AutoModpack] Linked JPMS module reads for {}: {} child module(s) <-> {} game module(s)",
				jar.getFileName(), childModules.size(), gameModules.size());
	}

	/**
	 * The GAME layer at announceLaunch. Deliberately not {@code FMLLoader.getGameLayer()}, which FML publishes only in
	 * {@code beforeStart}, after our plugin's {@code initializeLaunch}; the layer already exists, reached through
	 * ModLauncher's {@code IModuleLayerManager} by plain reflection.
	 */
	private static ModuleLayer gameLayerOrNull() {
		boolean hosted = !registeredJars().isEmpty();
		IModuleLayerManager manager;
		try {
			Object launcher = ModuleClassLoaderAccess.launcherInstance();
			Object managerOpt = launcher.getClass().getMethod("findLayerManager").invoke(launcher);
			@SuppressWarnings("unchecked")
			IModuleLayerManager resolved = ((Optional<IModuleLayerManager>) managerOpt).orElse(null);
			manager = resolved;
		} catch (Throwable t) {
			if (!hosted) return null;
			throw new IllegalStateException(
					"[AutoModpack] Could not resolve ModLauncher's module layer manager; in-place early-service jars cannot be wired to the GAME layer",
					t);
		}
		if (manager == null) {
			if (!hosted) return null;
			throw new IllegalStateException(
					"[AutoModpack] ModLauncher has no module layer manager; in-place early-service jars cannot be wired to the GAME layer");
		}
		ModuleLayer layer = manager.getLayer(IModuleLayerManager.Layer.GAME).orElse(null);
		if (layer == null && hosted) {
			throw new IllegalStateException(
					"[AutoModpack] ModLauncher's GAME layer is missing; in-place early-service jars cannot be wired to it");
		}
		return layer;
	}

	/**
	 * Resolves the GAME {@code TransformingClassLoader}: ModLauncher sets it as the thread context loader before
	 * {@code launch()}, so it is in scope at announceLaunch and during transformation. Falls back to
	 * {@link #gameLayerOrNull()}, whose layer manager carries no "mod discovery completed" precondition.
	 */
	private static ClassLoader resolveGameClassLoader() {
		ClassLoader ctx = Thread.currentThread().getContextClassLoader();
		if (ctx instanceof ModuleClassLoader) return ctx;
		ModuleLayer gameLayer = gameLayerOrNull();
		if (gameLayer != null) {
			for (Module module : gameLayer.modules()) {
				ClassLoader cl = module.getClassLoader();
				if (cl instanceof ModuleClassLoader) return cl;
			}
		}
		return null;
	}

	/**
	 * A child SERVICE layer's fallback. Delegates to GAME normally, but refuses outright a class whose package WE routed
	 * into {@code gameParentLoaders}: that package's authority is a child that already failed, so GAME would route it
	 * straight back and recurse. Resources are unaffected: {@code findResourceList} consults only {@code resolvedRoots},
	 * so {@link #getResource}/{@link #getResources} delegate to GAME unconditionally.
	 */
	private static final class NonReentrantGameFallback extends ClassLoader {
		private final ClassLoader gameClassLoader;
		private final ClassLoader childLoader; // the loader whose fallback this wrapper is (diagnostics only)
		private final Set<String> bridgedPackages;
		// Packages already reported by the refusal diagnostics (rate limit: one WARN per package).
		private final Set<String> reportedPackages = ConcurrentHashMap.newKeySet();

		NonReentrantGameFallback(ClassLoader gameClassLoader, ClassLoader childLoader, Set<String> bridgedPackages) {
			super(null); // only the two delegation paths below matter; no JDK platform-loader parent needed
			this.gameClassLoader = gameClassLoader;
			this.childLoader = childLoader;
			this.bridgedPackages = bridgedPackages;
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			int lastDot = name.lastIndexOf('.');
			String pkg = lastDot < 0 ? "" : name.substring(0, lastDot);
			if (bridgedPackages.contains(pkg)) {
				logRefusal(name, pkg);
				throw new ClassNotFoundException(name); // a child was already the authority for this package
			}
			return gameClassLoader.loadClass(name);
		}

		/**
		 * A refusal here means the child that owns this bridged package could not serve the class -
		 * normally impossible for a class that exists in the jar. Log (once per package) the three
		 * facts that discriminate the possible causes: whether OUR child's live {@code packageLookup}
		 * claims the package at this moment (false = the map diverged from bridge time), and which
		 * loader GAME's {@code parentLoaders} currently routes the package to (not our child = an
		 * identity mismatch; the class fell through the wrong child's fallback).
		 */
		private void logRefusal(String name, String pkg) {
			if (!reportedPackages.add(pkg)) return;
			try {
				boolean childOwnsPkg = ModuleClassLoaderAccess.packageLookup(childLoader).containsKey(pkg);
				ClassLoader routed = ModuleClassLoaderAccess.parentLoaders(gameClassLoader).get(pkg);
				LOGGER.warn(
						"[AutoModpack] Fallback refused {} (package {}): wrapper's child=0x{}, child packageLookup containsKey(pkg)={}, GAME parentLoaders maps pkg to {}",
						name, pkg, Integer.toHexString(System.identityHashCode(childLoader)), childOwnsPkg,
						routed == null ? "null" : "0x" + Integer.toHexString(System.identityHashCode(routed)));
			} catch (Throwable t) {
				LOGGER.warn("[AutoModpack] Fallback refused {} (package {}); diagnostics failed", name, pkg, t);
			}
		}

		@Override
		public URL getResource(String name) {
			return gameClassLoader.getResource(name);
		}

		@Override
		public Enumeration<URL> getResources(String name) throws IOException {
			return gameClassLoader.getResources(name);
		}
	}
}
