package pl.skidam.automodpack_core.config;

import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_CONFIG_FILE;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.ConfigTools;

public class ConfigUtils {

	/** One completed server-config reload: the config now installed as the running server config and whether hosting must restart. */
	public record ReloadedServerConfig(
			ServerConfigJsons.ServerConfigFieldsV3 config,
			boolean connectionSettingsChanged) {}

	/** Reads, normalizes and saves the server config file, then swaps it into the running document. Empty when no file exists; throws when it cannot be read, parsed or saved, leaving the running document untouched. */
	public static Optional<ReloadedServerConfig> reloadServerConfig() {
		return reloadServerConfig(SERVER_CONFIG_FILE);
	}

	/** The game-directory-aware sibling for callers that hold an explicit instance root. */
	public static Optional<ReloadedServerConfig> reloadServerConfig(Path serverConfigFile) {
		Optional<ServerConfigJsons.ServerConfigFieldsV3> read = TomlConfigs
				.read(serverConfigFile, ServerConfigJsons.ServerConfigFieldsV3.class);
		if (read.isEmpty()) return Optional.empty();
		ServerConfigJsons.ServerConfigFieldsV3 config = read.get();
		saveServerConfig(serverConfigFile, config);
		boolean connectionSettingsChanged = connectionRuntimeChanged(ServerConfigStore.current(), config);
		ServerConfigStore.install(config);
		return Optional.of(new ReloadedServerConfig(config, connectionSettingsChanged));
	}

	private static boolean connectionRuntimeChanged(
			ServerConfigJsons.ServerConfigFieldsV3 previous,
			ServerConfigJsons.ServerConfigFieldsV3 current) {
		return previous.connectionMode != current.connectionMode || previous.bindPort != current.bindPort
				|| previous.modpackHost != current.modpackHost
				|| previous.disableInternalTLS != current.disableInternalTLS
				|| previous.bandwidthLimit != current.bandwidthLimit
				|| !Objects.equals(previous.bindAddress, current.bindAddress);
	}

	public static ServerConfigJsons.ServerConfigFieldsV3 loadOrCreateServerConfig() {
		ServerConfigJsons.ServerConfigFieldsV3 config = TomlConfigs.readOrCreate(
				SERVER_CONFIG_FILE, ServerConfigJsons.ServerConfigFieldsV3.class,
				ServerConfigJsons.ServerConfigFieldsV3::new);
		// Seeded on first load only. Handshake still accepts this server's loader if the file later omits it.
		if (config.acceptedLoaders == null || config.acceptedLoaders.isEmpty()) {
			config.acceptedLoaders = new HashSet<>(Set.of(Environment.current().loader()));
			saveServerConfig(config);
		}
		return config;
	}

	/** Saves by reconciliation: the admin's comments and layout survive; only real value changes splice. */
	private static void saveServerConfig(ServerConfigJsons.ServerConfigFieldsV3 config) {
		saveServerConfig(SERVER_CONFIG_FILE, config);
	}

	private static void saveServerConfig(Path serverConfigFile, ServerConfigJsons.ServerConfigFieldsV3 config) {
		try {
			TomlConfigs.save(serverConfigFile, config, ServerConfigJsons.ServerConfigFieldsV3.class);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save server configuration", e);
		}
	}

	/** Loaders advertised in the login handshake: the file's extra names plus this server's loader. */
	public static Set<String> advertisedLoaders(ServerConfigJsons.ServerConfigFieldsV3 config) {
		LinkedHashSet<String> accepted = new LinkedHashSet<>();
		if (config != null && config.acceptedLoaders != null) {
			for (String loader : config.acceptedLoaders) {
				if (loader == null || loader.isBlank()) continue;
				accepted.add(loader);
			}
		}
		String loader = Environment.current().loader();
		if (loader != null && !loader.isBlank()) accepted.add(loader);
		return accepted;
	}
}
