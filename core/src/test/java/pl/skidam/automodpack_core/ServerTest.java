package pl.skidam.automodpack_core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.TomlConfigs;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** The standalone server entrypoint installs the server environment before booting the host. */
class ServerTest {
	@TempDir
	Path gameDirectory;

	private ServerConfigFieldsV3 previousConfig;
	private Environment previousEnvironment;
	private String previousDataRoot;
	private NettyServer previousServer;

	@BeforeEach
	void captureProcessState() {
		previousConfig = ServerConfigStore.installed();
		previousEnvironment = Environment.installed();
		previousServer = Hosting.serverOrNull();
		previousDataRoot = System.clearProperty(StoragePaths.DATA_ROOT_PROPERTY);
	}

	@AfterEach
	void restoreProcessState() {
		Hosting.clear();
		if (previousServer != null) Hosting.installServer(previousServer);
		ServerConfigStore.install(previousConfig);
		Environment.restore(previousEnvironment);
		if (previousDataRoot != null) System.setProperty(StoragePaths.DATA_ROOT_PROPERTY, previousDataRoot);
	}

	@Test
	void bootPublishesAServerGenerationUnderTheServerDataRootAndServesIt() throws Exception {
		ServerConfigFieldsV3 config = ServerConfigJsons.standalone();
		assertFalse(config.advertiseVersionsToSync, "a loaderless host has no game versions to advertise");
		config.bindAddress = "127.0.0.1";
		config.bindPort = 0;
		config.connectionMode = ModpackConnectionMode.HTTP;
		config.disableInternalTLS = true;
		TomlConfigs.save(gameDirectory.resolve(StoragePaths.SERVER_CONFIG_FILE), config, ServerConfigFieldsV3.class);
		Path source = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/content.txt");
		Files.createDirectories(source.getParent());
		Files.writeString(source, "pack-content", StandardCharsets.UTF_8);

		Server.Host host = Server.start(gameDirectory);
		try {
			Environment environment = Environment.current();
			assertTrue(environment.isServer());
			assertNull(environment.platform());
			assertNull(environment.loader());
			assertNull(environment.loaderVersion());
			assertNull(environment.mcVersion());

			Path serverDataRoot = gameDirectory.resolve(StoragePaths.SERVER_DATA_DIR).toRealPath();
			assertEquals(serverDataRoot, DataRootResolver.resolve(gameDirectory).root().toRealPath());
			assertFalse(Files.exists(gameDirectory.resolve(StoragePaths.CLIENT_DATA_DIR)));

			PackDocument document = host.executor().currentDocument().orElseThrow();
			assertTrue(document.manifest().groups().get("main").files().containsKey("content.txt"));
			assertEquals("", document.manifest().loader());
			assertEquals("", document.manifest().loaderVersion());
			assertEquals("", document.manifest().mcVersion());

			assertTrue(host.server().isRunning());
			assertTrue(host.server().getPath(GenerationHosting.HEAD_DOCUMENT_KEY).isPresent());
			assertNull(host.server().advertisement().loader);
			assertNull(host.server().advertisement().loaderVersion);
			assertNull(host.server().advertisement().mcVersion);
		} finally {
			host.stop();
		}
	}
}
