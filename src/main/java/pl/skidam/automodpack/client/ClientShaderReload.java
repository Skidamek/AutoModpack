package pl.skidam.automodpack.client;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.update.ActivePacks;

/**
 * Shallow live reloader for Iris and Oculus shaders. Calls only the single static {@code Iris.reload()} entry point on
 * the render thread, chaining after any deferred login resource reload so shaders are never compiled twice.
 */
public final class ClientShaderReload implements LiveReloader {
	private static final Logger LOGGER = LogManager.getLogger(ClientShaderReload.class);
	private static final List<String> IRIS_CLASSES = List.of("net.irisshaders.iris.Iris", "net.coderbot.iris.Iris");

	private final Method reloadMethod;

	private ClientShaderReload(Method reloadMethod) {
		this.reloadMethod = reloadMethod;
	}

	/** Registers the shader reloader when Iris or Oculus is present on the client classpath. */
	public static void installIfPresent() {
		Method reload = findReloadMethod();
		if (reload != null) LoaderServices.registerLiveReloader(new ClientShaderReload(reload));
	}

	private static Method findReloadMethod() {
		ClassLoader loader = ClientShaderReload.class.getClassLoader();
		for (String name : IRIS_CLASSES) {
			try {
				Class<?> iris = Class.forName(name, false, loader);
				Method method = iris.getMethod("reload");
				LOGGER.debug("Installed Iris/Oculus live shader reloader via {}", name);
				return method;
			} catch (ClassNotFoundException | NoSuchMethodException | LinkageError ignored) {
				// Not present on this loader/version.
			}
		}
		return null;
	}

	@Override
	public Phase phase() {
		return Phase.SHADERS;
	}

	@Override
	public Impact impact() {
		return Impact.DISRUPTIVE;
	}

	@Override
	public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> claimed = new LinkedHashSet<>();
		boolean configWritten = false;
		for (Map.Entry<String, ChangeKind> entry : changes.entrySet()) {
			// Skip deleted iris.properties/oculus.properties so Iris does not recreate a removed file from memory.
			if (ActivePacks.isShaderConfigPath(entry.getKey()) && entry.getValue() == ChangeKind.WRITTEN) {
				claimed.add(entry.getKey());
				configWritten = true;
			}
		}
		ActivePacks packs = gameDirectory == null ? null : ActivePacks.read(gameDirectory);
		for (String path : changes.keySet()) {
			if (!ActivePacks.isShaderPackPath(path)) continue;
			if (configWritten || (packs != null && packs.isActiveShaderPath(path))) {
				claimed.add(path);
			}
		}
		return claimed;
	}

	@Override
	public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> claimed = claim(gameDirectory, changes);
		if (claimed.isEmpty()) return Set.of();
		if (ClientOptionsReload.enqueueAfterPendingResourceReload(this::invokeReloadLogging)) {
			LOGGER.debug("Chaining Iris/Oculus shader reload after deferred resource reload");
			return claimed;
		}
		return invokeOnRenderThread() ? claimed : Set.of();
	}

	private boolean invokeOnRenderThread() {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) return false;
		if (minecraft.isSameThread()) return invokeReloadLogging();
		CompletableFuture<Boolean> done = new CompletableFuture<>();
		try {
			minecraft.execute(() -> done.complete(invokeReloadLogging()));
		} catch (RuntimeException e) {
			LOGGER.warn("Could not schedule Iris/Oculus shader reload", e);
			return false;
		}
		try {
			return Boolean.TRUE.equals(done.get());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException e) {
			LOGGER.warn("Iris/Oculus shader reload failed", e.getCause());
			return false;
		}
	}

	private boolean invokeReloadLogging() {
		try {
			reloadMethod.invoke(null);
			LOGGER.debug("Reloaded Iris/Oculus shaders");
			return true;
		} catch (InvocationTargetException e) {
			LOGGER.warn("Could not reload Iris/Oculus shaders", e.getCause());
			return false;
		} catch (IllegalAccessException | RuntimeException | LinkageError e) {
			LOGGER.warn("Could not reload Iris/Oculus shaders", e);
			return false;
		}
	}
}
