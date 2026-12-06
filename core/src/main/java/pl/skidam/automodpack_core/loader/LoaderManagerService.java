package pl.skidam.automodpack_core.loader;

import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;

public interface LoaderManagerService {
	/** The side this JVM runs as; a mod's own declared side is {@code ModEnvironment}. */

	ModPlatform getPlatformType();

	String getLoaderVersion();

	EnvironmentType getEnvironmentType();

	boolean isDevelopmentEnvironment();

	String getModVersion(String modId);

	/** True when this loader runs {@code Preload} before scanning {@code mods/} for regular mod candidates. */
	default boolean runsBeforeModsDiscovery() {
		return false;
	}
}
