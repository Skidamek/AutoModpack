package pl.skidam.automodpack_core;

import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_CONFIG_FILE;

import java.io.IOException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.host.HostRole;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.protocol.FetchCache;
import pl.skidam.automodpack_core.protocol.Trust;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.storage.StorageLeftovers;
import pl.skidam.automodpack_core.storage.StoragePaths;

public class Server {
	private static final Logger LOGGER = LogManager.getLogger(Server.class);

	// Standalone hosting uses the same instance layout as the modded server.
	public static void main(String[] args) throws IOException {

		NettyServer server = new NettyServer(GameDirectory.current());
		Hosting.installServer(server);

		try {
			ServerConfigStore.install(
					TomlConfigs.readOrCreate(
							SERVER_CONFIG_FILE, ServerConfigJsons.ServerConfigFieldsV3.class,
							ServerConfigJsons::standalone));
		} catch (ConfigTools.ConfigException e) {
			LOGGER.error("Failed to load standalone host configuration: {}", e.getMessage());
			System.exit(1);
		}

		StorageLeftovers.warnAbout(GameDirectory.current().resolve(StoragePaths.AUTOMODPACK_DIR));

		if (ServerConfigStore.current().bindPort == -1) {
			LOGGER.error("Host port not set in config!");
			System.exit(1);
		}

		FetchCache.useDirectory(DataRootResolver.resolve(GameDirectory.current(), true).layout().fetchCacheDirectory());
		Trust.start();
		Hosting.installExecutor(
				new ModpackExecutor(
						GameDirectory.current(),
						HostRole.ownedElsewhere(EnvironmentType.SERVER, GameDirectory.current()),
						server.signingKeys()));
		var generation = Hosting.executor().publish();

		try {
			HostRole.requireServed(generation);
		} catch (IllegalStateException e) {
			LOGGER.error("Failed to serve modpack: {}", e.getMessage(), e.getCause());
			System.exit(1);
		}

		if (generation instanceof ModpackExecutor.Published || generation instanceof ModpackExecutor.NoChanges) {
			LOGGER.info("Modpack generation completed!");
		} else if (generation instanceof ModpackExecutor.PublishResult.NothingToPublish nothing) {
			// A host with nothing to host has no world to keep running for, and exiting 0 reads as a clean shutdown to
			// whatever supervises it. Say why and leave non-zero.
			LOGGER.error("This host has no modpack to serve: {}", nothing.absence().detail());
			System.exit(1);
		} else if (generation instanceof ModpackExecutor.Rejected rejected) {
			LOGGER.error("Failed to generate modpack: {}", rejected.detail(), rejected.cause());
			System.exit(1);
		}

		LOGGER.info("Starting server on port {}", ServerConfigStore.current().bindPort);
		server.start();
		if (!server.isRunning()) {
			LOGGER.error("Modpack host failed to start");
			System.exit(1);
		}
		while (server.isRunning()) {
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				LOGGER.error("Interrupted server thread", e);
			}
		}
		Hosting.executor().stop();
	}
}
