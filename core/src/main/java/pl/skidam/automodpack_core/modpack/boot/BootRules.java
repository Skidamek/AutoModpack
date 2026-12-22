package pl.skidam.automodpack_core.modpack.boot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.VersionRules;

/**
 * The client a pack is checked against: its loader, that loader's version rules, and the mods every client has without
 * the pack. A present mod without a known version satisfies every range, so an unknown never becomes a warning.
 */
public final class BootRules {
	private static final Logger LOGGER = LogManager.getLogger(BootRules.class);
	static final String ANY_VERSION = "";

	private final String loader;
	private final VersionRules versions;
	private final Map<String, String> provided = new TreeMap<>();
	private final Map<String, Boolean> verdicts = new HashMap<>();
	private final List<DeclaredMod> ownMods;

	/** A null {@code mcVersion} or {@code loaderVersion} is one the pack does not tell its players. */
	public BootRules(String loader, VersionRules versions, String mcVersion, String loaderVersion, JarFacts ownJar) {
		this.loader = loader;
		this.versions = versions;
		provided.put("minecraft", mcVersion == null ? ANY_VERSION : mcVersion);
		provided.put(isFabric() ? "fabricloader" : loader, loaderVersion == null ? ANY_VERSION : loaderVersion);
		provided.put("automodpack", ANY_VERSION);
		if (isFabric()) {
			provided.put("java", ANY_VERSION);
			// Fabric Loader brings its own MixinExtras.
			provided.put("mixinextras", ANY_VERSION);
		}
		ownMods = ownJar == null ? List.of() : ownJar.mods().stream().filter(this::loads).toList();
	}

	boolean isFabric() {
		return loader.equals("fabric");
	}

	/** Whether some loader reads this pack path as an override of the mods' own rules. */
	public static boolean isOverrideFile(String logicalPath) {
		return logicalPath.equals(DependencyOverrides.FABRIC_FILE)
				|| logicalPath.equals(DependencyOverrides.NEOFORGE_FILE);
	}

	/** The override file this loader reads, or null when it has none. */
	public String overrideFile() {
		if (isFabric()) return DependencyOverrides.FABRIC_FILE;
		return loader.equals("neoforge") ? DependencyOverrides.NEOFORGE_FILE : null;
	}

	/** The mods inside AutoModpack's own jar, which every client has. */
	List<DeclaredMod> ownMods() {
		return ownMods;
	}

	Map<String, String> provided() {
		return provided;
	}

	boolean loads(DeclaredMod mod) {
		return mod.loader().equals(loader);
	}

	/** Whether Sinytra Connector would load this mod on a Forge-like loader. */
	boolean loadsThroughConnector(DeclaredMod mod) {
		return !isFabric() && mod.loader().equals("fabric");
	}

	static boolean isConnector(DeclaredMod mod) {
		return Set.of("connector", "connectormod").contains(mod.id());
	}

	boolean satisfies(String modId, String version, List<String> ranges) {
		if (version.equals(ANY_VERSION) || ranges.isEmpty()) return true;
		return ranges.stream().anyMatch(range -> satisfies(modId, version, range));
	}

	private boolean satisfies(String modId, String version, String range) {
		return verdicts.computeIfAbsent(modId + '\n' + version + '\n' + range, key -> {
			try {
				return versions.satisfies(modId, version, range);
			} catch (IllegalArgumentException e) {
				LOGGER.warn(
						"Could not check version {} of {} against '{}', so the group check takes it as a match: {}",
						version, modId, range, e.getMessage());
				return true;
			}
		});
	}
}
