package pl.skidam.automodpack_core.loader.hotwire;

import java.io.IOException;
import java.io.InputStream;
import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveModService;

/**
 * Finds Hotwire for live mod loading, on whatever loader it runs. This class names no Hotwire type, so it loads on every
 * loader and Java version; {@link HotwireApiService}, which does, is linked only once Hotwire's API is known to be there.
 */
public final class HotwireLookup {
	private static final Logger LOGGER = LogManager.getLogger(HotwireLookup.class);
	private static final String API = "dev.moon.hotwire.api.HotwireApi";
	/** {@code -Dautomodpack.hotwire=false} keeps Hotwire out of AutoModpack's changes while it stays installed. */
	public static final String PROPERTY = "automodpack.hotwire";

	private HotwireLookup() {}

	/**
	 * The service when Hotwire is installed and the player did not turn it off, else null.
	 *
	 * @param mods         the class loader the game's mods are on
	 * @param onGameThread whether the caller is on the game thread, where Hotwire's answers complete
	 */
	public static LiveModService findOrNull(ClassLoader mods, BooleanSupplier onGameThread) {
		if ("false".equalsIgnoreCase(System.getProperty(PROPERTY))) {
			LOGGER.info("Hotwire live loading is off (-D{}=false)", PROPERTY);
			return null;
		}
		try {
			Class.forName(API, false, mods);
		} catch (ClassNotFoundException e) {
			return null;
		}
		try {
			LiveModService service = (LiveModService) new AdapterLoader(mods)
					.loadClass(HotwireApiService.class.getName())
					.getMethod("connect", BooleanSupplier.class)
					.invoke(null, onGameThread);
			LOGGER.info("Hotwire is installed; in-game modpack changes try to load their mods live");
			return service;
		} catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
			LOGGER.warn("Hotwire is installed, but its API could not be reached; modpack changes ask for a restart", e);
			return null;
		}
	}

	/**
	 * Defines the adapter on top of the mods. Forge and NeoForge put core on a layer below them, so core's own copy of
	 * the class could never link to Hotwire there; from here both are visible.
	 */
	private static final class AdapterLoader extends ClassLoader {
		private static final String ADAPTER = HotwireApiService.class.getName();

		AdapterLoader(ClassLoader mods) {
			super(mods);
		}

		@Override
		protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
			if (!name.equals(ADAPTER) && !name.startsWith(ADAPTER + "$")) return super.loadClass(name, resolve);
			synchronized (getClassLoadingLock(name)) {
				Class<?> loaded = findLoadedClass(name);
				return loaded != null ? loaded : define(name);
			}
		}

		private Class<?> define(String name) throws ClassNotFoundException {
			String file = name.substring(name.lastIndexOf('.') + 1) + ".class";
			try (InputStream in = HotwireLookup.class.getResourceAsStream(file)) {
				if (in == null) throw new ClassNotFoundException(name);
				byte[] bytes = in.readAllBytes();
				return defineClass(name, bytes, 0, bytes.length);
			} catch (IOException e) {
				throw new ClassNotFoundException(name, e);
			}
		}
	}
}
