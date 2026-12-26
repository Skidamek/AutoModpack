package pl.skidam.automodpack_core;

import static pl.skidam.automodpack_core.storage.StoragePaths.SERVER_CONFIG_FILE;

import java.nio.file.Path;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.fs.JarUtils;
import pl.skidam.automodpack_core.host.HostRole;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.host.PackOutcomes;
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

	/** A started standalone host; the owner runs it until the server stops, then stops the executor. */
	public record Host(NettyServer server, ModpackExecutor executor) {
		public void stop() {
			server.stop();
			executor.stop();
		}
	}

	/** A boot refusal the entrypoint reports and maps to exit code 1. */
	static final class StartupException extends Exception {
		StartupException(String message) {
			super(message);
		}

		StartupException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	// Standalone hosting uses the same instance layout as the modded server.
	public static void main(String[] args) {
		Host host;
		try {
			host = start(GameDirectory.current());
		} catch (StartupException failure) {
			LOGGER.error(failure.getMessage(), failure.getCause());
			System.exit(1);
			return;
		}
		try {
			while (host.server().isRunning()) {
				try {
					Thread.sleep(1000);
				} catch (InterruptedException e) {
					LOGGER.error("Interrupted server thread", e);
				}
			}
		} finally {
			host.executor().stop();
		}
	}

	static Host start(Path gameDirectory) throws StartupException {
		installEnvironment();
		NettyServer server = new NettyServer(gameDirectory);
		Hosting.installServer(server);
		ModpackExecutor executor = null;
		try {
			try {
				ServerConfigStore.install(
						TomlConfigs.readOrCreate(
								gameDirectory.resolve(SERVER_CONFIG_FILE), ServerConfigJsons.ServerConfigFieldsV3.class,
								ServerConfigJsons::standalone));
			} catch (ConfigTools.ConfigException e) {
				throw new StartupException("Failed to load standalone host configuration: " + e.getMessage());
			}

			StorageLeftovers.warnAbout(gameDirectory.resolve(StoragePaths.AUTOMODPACK_DIR));

			if (ServerConfigStore.current().bindPort == -1) {
				throw new StartupException("Host port not set in config!");
			}

			FetchCache.useDirectory(DataRootResolver.resolve(gameDirectory).layout().fetchCacheDirectory());
			Trust.start();
			executor = new ModpackExecutor(
					gameDirectory, HostRole.ownedElsewhere(EnvironmentType.SERVER, gameDirectory),
					server.signingKeys());
			Hosting.installExecutor(executor);
			var generation = executor.publish();

			try {
				HostRole.requireServed(generation);
			} catch (IllegalStateException e) {
				throw new StartupException("Failed to serve modpack: " + e.getMessage(), e.getCause());
			}

			if (generation instanceof PackOutcomes.Published || generation instanceof PackOutcomes.NoChanges) {
				LOGGER.info("Modpack generation completed!");
			} else if (generation instanceof PackOutcomes.PublishResult.NothingToPublish nothing) {
				// A host with nothing to host has no world to keep running for, and exiting 0 reads as a clean shutdown
				// to whatever supervises it. Say why and leave non-zero.
				throw new StartupException("This host has no modpack to serve: " + nothing.absence().detail());
			} else if (generation instanceof PackOutcomes.Rejected rejected) {
				throw new StartupException("Failed to generate modpack: " + rejected.detail(), rejected.cause());
			}

			LOGGER.info("Starting server on port {}", ServerConfigStore.current().bindPort);
			server.start();
			if (!server.isRunning()) {
				throw new StartupException("Modpack host failed to start");
			}
			return new Host(server, executor);
		} catch (StartupException | RuntimeException | Error failure) {
			if (executor != null) executor.stop();
			server.stop();
			Hosting.clear();
			throw failure;
		}
	}

	private static void installEnvironment() {
		Path thisModJar = JarUtils.getJarPath(Server.class);
		Environment.install(EnvironmentType.SERVER, null, null, null, null, ownModVersion(), false, thisModJar, false);
	}

	private static String ownModVersion() {
		String version = Server.class.getPackage().getImplementationVersion();
		return version == null || version.isBlank() ? null : version;
	}
}
