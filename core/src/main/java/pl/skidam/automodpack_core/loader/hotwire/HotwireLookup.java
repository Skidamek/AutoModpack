package pl.skidam.automodpack_core.loader.hotwire;

import java.util.function.BooleanSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.LiveModService;

/**
 * Finds Hotwire for live mod loading. This class names no Hotwire type, so it loads on every loader and Java version;
 * {@link HotwireApiService}, which does, loads only once Hotwire's API is known to be there.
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
	 * @param onGameThread whether the caller is on the game thread, where Hotwire's answers complete
	 */
	public static LiveModService findOrNull(BooleanSupplier onGameThread) {
		if ("false".equalsIgnoreCase(System.getProperty(PROPERTY))) {
			LOGGER.info("Hotwire live loading is off (-D{}=false)", PROPERTY);
			return null;
		}
		try {
			Class.forName(API, false, HotwireLookup.class.getClassLoader());
		} catch (ClassNotFoundException e) {
			return null;
		}
		try {
			LiveModService service = HotwireApiService.connect(onGameThread);
			LOGGER.info("Hotwire is installed; in-game modpack changes try to load their mods live");
			return service;
		} catch (LinkageError | RuntimeException e) {
			LOGGER.warn("Hotwire is installed, but its API could not be reached; modpack changes ask for a restart", e);
			return null;
		}
	}
}
