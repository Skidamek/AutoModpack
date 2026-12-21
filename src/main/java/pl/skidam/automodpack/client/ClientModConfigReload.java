package pl.skidam.automodpack.client;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveReloader;
import pl.skidam.automodpack_core.loader.LoaderServices;

/**
 * Loader-native {@code ModConfig} reloader over Forge, NeoForge, and Fabric's ForgeConfigAPIPort
 * {@code ConfigTracker}. Synchronously reloads tracked {@code CLIENT} and {@code COMMON} TOML configs under
 * {@code config/} and fires {@code ModConfigEvent.Reloading}, closing both Forge's NightConfig 3.6.4 atomic-rename
 * blind spot and NeoForge's async debounce window.
 */
public final class ClientModConfigReload implements LiveReloader {
	private static final Logger LOGGER = LogManager.getLogger(ClientModConfigReload.class);
	private static final String CONFIG_PREFIX = "config/";

	private final List<TrackerAdapter> trackers;

	private ClientModConfigReload(List<TrackerAdapter> trackers) {
		this.trackers = List.copyOf(trackers);
	}

	/** Registers the loader-native ModConfig reloader when Forge, NeoForge, or ForgeConfigAPIPort is present. */
	public static void installIfPresent() {
		List<TrackerAdapter> found = new ArrayList<>();
		TrackerAdapter neo = NeoForgeTracker.tryCreate();
		if (neo != null) found.add(neo);
		TrackerAdapter forge = ForgeTracker.tryCreate();
		if (forge != null) found.add(forge);
		if (!found.isEmpty()) {
			LoaderServices.registerLiveReloader(new ClientModConfigReload(found));
			LOGGER.debug("Installed ModConfig live reloader with {} tracker(s)", found.size());
		}
	}

	@Override
	public Phase phase() {
		return Phase.CONFIGS;
	}

	@Override
	public Impact impact() {
		return Impact.SILENT;
	}

	@Override
	public Set<String> claim(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> claimed = new LinkedHashSet<>();
		for (Map.Entry<String, ChangeKind> entry : changes.entrySet()) {
			if (entry.getValue() != ChangeKind.WRITTEN) continue;
			String relative = configRelative(entry.getKey());
			if (relative == null) continue;
			for (TrackerAdapter tracker : trackers) {
				if (tracker.tracksClientOrCommon(relative)) {
					claimed.add(entry.getKey());
					break;
				}
			}
		}
		return claimed;
	}

	@Override
	public Set<String> reload(Path gameDirectory, Map<String, ChangeKind> changes) {
		Set<String> reloaded = new LinkedHashSet<>();
		for (Map.Entry<String, ChangeKind> entry : changes.entrySet()) {
			if (entry.getValue() != ChangeKind.WRITTEN) continue;
			String relative = configRelative(entry.getKey());
			if (relative == null) continue;
			for (TrackerAdapter tracker : trackers) {
				if (!tracker.tracksClientOrCommon(relative)) continue;
				if (tracker.reload(relative)) reloaded.add(entry.getKey());
				break;
			}
		}
		return reloaded;
	}

	private static String configRelative(String logicalPath) {
		if (logicalPath == null || !logicalPath.startsWith(CONFIG_PREFIX)) return null;
		String rest = logicalPath.substring(CONFIG_PREFIX.length());
		return rest.isEmpty() ? null : rest;
	}

	private static boolean isClientOrCommon(Object modConfig, Method getType) {
		try {
			Object type = getType.invoke(modConfig);
			if (type == null) return false;
			String name = type.toString();
			return "CLIENT".equals(name) || "COMMON".equals(name);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return false;
		}
	}

	private interface TrackerAdapter {
		boolean tracksClientOrCommon(String configRelativePath);

		boolean reload(String configRelativePath);
	}

	/** NeoForge 1.21+ and ForgeConfigAPIPort 1.21+ ({@code net.neoforged.fml.config.ConfigTracker}). */
	private static final class NeoForgeTracker implements TrackerAdapter {
		private final Map<?, ?> fileMap;
		private final Method getType;
		private final Method getFullPath;
		private final Method loadConfig;
		private final Function<Object, Object> reloadingEventFactory;

		private NeoForgeTracker(Map<?, ?> fileMap, Method getType, Method getFullPath, Method loadConfig,
				Function<Object, Object> reloadingEventFactory) {
			this.fileMap = fileMap;
			this.getType = getType;
			this.getFullPath = getFullPath;
			this.loadConfig = loadConfig;
			this.reloadingEventFactory = reloadingEventFactory;
		}

		static TrackerAdapter tryCreate() {
			try {
				ClassLoader loader = ClientModConfigReload.class.getClassLoader();
				Class<?> trackerClass = Class.forName("net.neoforged.fml.config.ConfigTracker", false, loader);
				Class<?> modConfigClass = Class.forName("net.neoforged.fml.config.ModConfig", false, loader);
				Class<?> reloadingClass = Class
						.forName("net.neoforged.fml.event.config.ModConfigEvent$Reloading", false, loader);
				Object instance = trackerClass.getField("INSTANCE").get(null);
				Field fileMapField = trackerClass.getDeclaredField("fileMap");
				fileMapField.setAccessible(true);
				Object mapObj = fileMapField.get(instance);
				if (!(mapObj instanceof Map<?, ?> map)) return null;
				Method getType = modConfigClass.getMethod("getType");
				Method getFullPath = modConfigClass.getMethod("getFullPath");
				Method loadConfig = trackerClass
						.getDeclaredMethod("loadConfig", modConfigClass, Path.class, Function.class);
				loadConfig.setAccessible(true);
				Constructor<?> reloadingCtor = reloadingClass.getDeclaredConstructor(modConfigClass);
				reloadingCtor.setAccessible(true);
				Function<Object, Object> factory = config -> {
					try {
						return reloadingCtor.newInstance(config);
					} catch (ReflectiveOperationException e) {
						throw new IllegalStateException("Could not construct ModConfigEvent.Reloading", e);
					}
				};
				return new NeoForgeTracker(map, getType, getFullPath, loadConfig, factory);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
				return null;
			}
		}

		@Override
		public boolean tracksClientOrCommon(String configRelativePath) {
			Object modConfig = fileMap.get(configRelativePath);
			return modConfig != null && isClientOrCommon(modConfig, getType);
		}

		@Override
		public boolean reload(String configRelativePath) {
			Object modConfig = fileMap.get(configRelativePath);
			if (modConfig == null || !isClientOrCommon(modConfig, getType)) return false;
			try {
				Path fullPath = (Path) getFullPath.invoke(modConfig);
				if (fullPath == null) return false;
				loadConfig.invoke(null, modConfig, fullPath, reloadingEventFactory);
				LOGGER.info("Reloaded NeoForge ModConfig {}", configRelativePath);
				return true;
			} catch (InvocationTargetException e) {
				LOGGER.warn("Could not reload NeoForge ModConfig {}", configRelativePath, e.getCause());
				return false;
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				LOGGER.warn("Could not reload NeoForge ModConfig {}", configRelativePath, e);
				return false;
			}
		}
	}

	/** Forge 1.18.2 - 1.20.1 and ForgeConfigAPIPort 1.18 - 1.20 ({@code net.minecraftforge.fml.config.ConfigTracker}). */
	private static final class ForgeTracker implements TrackerAdapter {
		private final Map<?, ?> fileMap;
		private final Method getType;
		private final Method getConfigData;
		private final Method getSpec;
		private final Method fileConfigLoad;
		private final Method specAfterReload;
		private final Method fireEvent;
		private final Method reloadingEvent;

		private ForgeTracker(Map<?, ?> fileMap, Method getType, Method getConfigData, Method getSpec,
				Method fileConfigLoad, Method specAfterReload, Method fireEvent, Method reloadingEvent) {
			this.fileMap = fileMap;
			this.getType = getType;
			this.getConfigData = getConfigData;
			this.getSpec = getSpec;
			this.fileConfigLoad = fileConfigLoad;
			this.specAfterReload = specAfterReload;
			this.fireEvent = fireEvent;
			this.reloadingEvent = reloadingEvent;
		}

		static TrackerAdapter tryCreate() {
			try {
				ClassLoader loader = ClientModConfigReload.class.getClassLoader();
				Class<?> trackerClass = Class.forName("net.minecraftforge.fml.config.ConfigTracker", false, loader);
				Class<?> modConfigClass = Class.forName("net.minecraftforge.fml.config.ModConfig", false, loader);
				Class<?> configEventClass = Class.forName("net.minecraftforge.fml.config.IConfigEvent", false, loader);
				Class<?> configSpecClass = Class.forName("net.minecraftforge.fml.config.IConfigSpec", false, loader);
				Class<?> fileConfigClass = Class
						.forName("com.electronwill.nightconfig.core.file.FileConfig", false, loader);
				Object instance = trackerClass.getField("INSTANCE").get(null);
				Object mapObj = trackerClass.getMethod("fileMap").invoke(instance);
				if (!(mapObj instanceof Map<?, ?> map)) return null;
				Method getType = modConfigClass.getMethod("getType");
				Method getConfigData = modConfigClass.getMethod("getConfigData");
				Method getSpec = modConfigClass.getMethod("getSpec");
				Method fileConfigLoad = fileConfigClass.getMethod("load");
				Method specAfterReload = configSpecClass.getMethod("afterReload");
				Method fireEvent = modConfigClass.getDeclaredMethod("fireEvent", configEventClass);
				fireEvent.setAccessible(true);
				Method reloadingEvent = configEventClass.getMethod("reloading", modConfigClass);
				return new ForgeTracker(
						map, getType, getConfigData, getSpec, fileConfigLoad, specAfterReload, fireEvent,
						reloadingEvent);
			} catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
				return null;
			}
		}

		@Override
		public boolean tracksClientOrCommon(String configRelativePath) {
			Object modConfig = fileMap.get(configRelativePath);
			return modConfig != null && isClientOrCommon(modConfig, getType);
		}

		@Override
		public boolean reload(String configRelativePath) {
			Object modConfig = fileMap.get(configRelativePath);
			if (modConfig == null || !isClientOrCommon(modConfig, getType)) return false;
			try {
				Object data = getConfigData.invoke(modConfig);
				if (data == null || !fileConfigLoad.getDeclaringClass().isInstance(data)) return false;
				fileConfigLoad.invoke(data);
				Object spec = getSpec.invoke(modConfig);
				if (spec != null) specAfterReload.invoke(spec);
				Object event = reloadingEvent.invoke(null, modConfig);
				fireEvent.invoke(modConfig, event);
				LOGGER.info("Reloaded Forge ModConfig {}", configRelativePath);
				return true;
			} catch (InvocationTargetException e) {
				LOGGER.warn("Could not reload Forge ModConfig {}", configRelativePath, e.getCause());
				return false;
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				LOGGER.warn("Could not reload Forge ModConfig {}", configRelativePath, e);
				return false;
			}
		}
	}
}
