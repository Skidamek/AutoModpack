package pl.skidam.automodpack_loader_core_neoforge;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.neoforged.fml.jarcontents.JarContents;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFile;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

import pl.skidam.automodpack_core.loader.ConnectorFallback;
import pl.skidam.automodpack_core.loader.GenerationProbes;
import pl.skidam.automodpack_core.loader.LoaderServices;

/**
 * Generation guard and linkage: see {@link GenerationProbes}. The fml.jarcontents types in the body sit behind
 * the guard, and the per-generation ILaunchContext/IDiscoveryPipeline descriptors are never resolved by loading
 * this class. Preload runs before mod discovery, so the load plan is already published here.
 */
public class EarlyModLocator implements IModFileCandidateLocator {
	private static final Logger LOGGER = LogManager.getLogger(EarlyModLocator.class);

	@Override
	public void findCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
		// Coexists with the fml4 locators in the universal outer jar; only 21.10+ may act.
		if (!GenerationProbes.NEOFORGE_EARLYSERVICES) return;

		try {
			addCandidates(context, pipeline);
		} catch (Throwable t) {
			LOGGER.error("[AutoModpack] Early-service bootstrap failed", t);
			throw new RuntimeException("AutoModpack early-service bootstrap failed", t);
		}
	}

	/** Adds this launch's projected mods to discovery; hosted early-service shims are skipped (their locators contribute the real mod). */
	private static void addCandidates(ILaunchContext context, IDiscoveryPipeline pipeline) {
		List<Path> unclaimablePaths = new ArrayList<>();
		for (Path path : LoaderServices.loadPlan().mods()) {
			// A standalone early-service jar is a regular mod file. A split service shim is not:
			// FML enumerates its candidate/dependency locator after we append at bootstrap.
			if (EarlyServiceLayer.isEarlyServiceJar(path)) {
				if (!EarlyServiceLayer.isStandaloneModFile(path)) continue;
				try {
					IModFile modFile = pipeline
							.readModFile(JarContents.ofPath(path), ModFileDiscoveryAttributes.DEFAULT);
					if (modFile != null) pipeline.addModFile(modFile);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
				continue;
			}

			// Unclaimed Fabric jars plus Connector placeholders (FML-readable toml that Connector remaps).
			Optional<IModFile> claimed = pipeline
					.addPath(path, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ALWAYS);
			if (claimed.isEmpty() || isConnectorPlaceholder(claimed.get())) unclaimablePaths.add(path);
		}
		ConnectorFallback.offer(unclaimablePaths);
	}

	private static boolean isConnectorPlaceholder(IModFile modFile) {
		return modFile.getModFileInfo() != null
				&& ConnectorFallback.isPlaceholder(modFile.getModFileInfo().getFileProperties());
	}

	/**
	 * Appends the hosted jars to FMLLoader's classloader chain (see {@link #appendToFmlClassLoaderChain})
	 * and registers them for the service locators; returns the loader that sees them.
	 */
	static ClassLoader host(List<Path> earlyServiceJars) {
		ClassLoader childLoader = appendToFmlClassLoaderChain(earlyServiceJars);
		EarlyServiceLayer.register(earlyServiceJars);
		return childLoader;
	}

	/** Instantiates every {@code service} implementation the hosted jars declare, in service-file order, and hands each to {@code call}. */
	static <T> void invokeHosted(List<Path> jars, ClassLoader loader, String service, Class<T> type, Consumer<T> call) {
		for (Path jar : jars) {
			for (String impl : EarlyServiceLayer.serviceImpls(jar, service)) {
				try {
					T hosted = type.cast(Class.forName(impl, true, loader).getDeclaredConstructor().newInstance());
					LOGGER.debug(
							"[AutoModpack] Invoking in-place {} {} from {}", type.getSimpleName(), impl,
							jar.getFileName());
					call.accept(hosted);
				} catch (Throwable t) {
					throw new IllegalStateException("Hosted early service " + impl + " from " + jar + " failed", t);
				}
			}
		}
	}

	/**
	 * Registers these jars exactly like {@code FMLLoader.loadEarlyServices()}: each path becomes a
	 * native early-service mod file, its contents grow FMLLoader's flat classloader chain, and the mod
	 * file joins {@code earlyServicesJars} so dependency locators can inspect its nested jars later.
	 * FML keeps all three operations private, so this mirrors them through reflection.
	 *
	 * <p>
	 * This also bridges to the game layer: {@code FMLLoader} later builds the GAME
	 * {@code TransformingClassLoader} with {@code setFallbackClassLoader(currentClassLoader)}, and
	 * since this grows that same {@code currentClassLoader} chain first, game code resolves these
	 * jars' classes through that native fallback with no further action needed.
	 */
	private static ClassLoader appendToFmlClassLoaderChain(List<Path> jars) {
		try {
			Class<?> fmlLoaderClass = Class.forName("net.neoforged.fml.loading.FMLLoader");
			Object current = fmlLoaderClass.getMethod("getCurrent").invoke(null);

			Class<?> earlyServiceDiscovery = Class.forName("net.neoforged.fml.loading.EarlyServiceDiscovery");
			Method createEarlyServiceModFile = earlyServiceDiscovery
					.getDeclaredMethod("createEarlyServiceModFile", Path.class);
			createEarlyServiceModFile.setAccessible(true);

			Class<?> modFileClass = Class.forName("net.neoforged.fml.loading.moddiscovery.ModFile");
			Method getContents = modFileClass.getMethod("getContents");
			List<Object> earlyServiceModFiles = new ArrayList<>(jars.size());
			List<Object> jarContentsList = new ArrayList<>(jars.size());
			for (Path jar : jars) {
				Object modFile = createEarlyServiceModFile.invoke(null, jar);
				earlyServiceModFiles.add(modFile);
				jarContentsList.add(getContents.invoke(modFile));
			}

			Method appendLoader = fmlLoaderClass.getDeclaredMethod("appendLoader", String.class, List.class);
			appendLoader.setAccessible(true);
			appendLoader.invoke(current, "automodpack modpack early services", jarContentsList);

			Field earlyServicesJars = fmlLoaderClass.getDeclaredField("earlyServicesJars");
			earlyServicesJars.setAccessible(true);
			@SuppressWarnings("unchecked")
			List<Object> registered = (List<Object>) earlyServicesJars.get(current);
			registered.addAll(earlyServiceModFiles);

			Method getCurrentClassLoader = fmlLoaderClass.getMethod("getCurrentClassLoader");
			return (ClassLoader) getCurrentClassLoader.invoke(current);
		} catch (Throwable t) {
			throw new IllegalStateException(
					"[AutoModpack] Cannot host early-service jars " + jars.stream().map(Path::getFileName).toList()
							+ " on FML's classloader chain",
					t);
		}
	}

	@Override
	public int getPriority() {
		return IModFileCandidateLocator.HIGHEST_SYSTEM_PRIORITY;
	}
}
