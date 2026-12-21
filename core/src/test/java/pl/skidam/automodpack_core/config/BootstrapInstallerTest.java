package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.BootstrapConfig;
import pl.skidam.automodpack_core.client.BootstrapInstaller;
import pl.skidam.automodpack_core.client.ConnectionStore;
import pl.skidam.automodpack_core.client.OriginTrustStore;
import pl.skidam.automodpack_core.client.ServerListFile;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

/** Bootstrap install file import, trust seeding, server list entry, and drop-file rejection. */

class BootstrapInstallerTest {

	private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

	@TempDir
	Path dir;

	@Test
	void importsInstallFileThenDeletesIt() throws Exception {
		Path game = Files.createDirectory(dir.resolve("game"));
		Path data = Files.createDirectory(dir.resolve("data"));
		ClientStorage storage = TestDataRoot.open(game, data);
		String secret = Secrets.generateSecret().secret();
		ConnectionJsons.KnownHostsBootstrapFields fields = BootstrapConfig.install(
				AddressHelpers.parseOrigin("play.example.com"), null, "abc1234",
				AddressHelpers.parseEndpoint("downloads.example.com:25564"), ModpackConnectionMode.HTTP, secret,
				"Pack Server");
		fields.fingerprint = FINGERPRINT;
		Durable.rebuildable(
				storage.bootstrapFile(), ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
				.write(fields);
		storage.writePendingInstall("oldpack1");
		BootstrapInstaller.Receipt receipt = BootstrapInstaller
				.importIfPresent(storage, new ClientConfigJsons.ClientConfigFieldsV3())
				.orElseThrow();
		assertFalse(Files.exists(storage.bootstrapFile()));
		assertEquals("abc1234", storage.pendingInstallId());
		assertTrue(receipt.bootstrap().hasSecret());
		assertEquals("SEED", OriginTrustStore.get(storage, AddressHelpers.parseOrigin("play.example.com")).reason);
		assertEquals(
				"downloads.example.com:25564",
				AddressHelpers.formatAddress(ConnectionStore.getConnection(storage, "abc1234").endpoint));
		assertEquals(
				secret,
				ConnectionStore.getClientSecret(storage, "abc1234", AddressHelpers.parseOrigin("play.example.com"))
						.secret());
		List<ServerListFile.Entry> servers = ServerListFile.read(game.resolve("servers.dat"));
		assertEquals(1, servers.size());
		assertEquals("Pack Server", servers.get(0).name());
		assertEquals("play.example.com:25565", servers.get(0).ip());
	}

	@Test
	void ignoresInstanceRootDropFileAndLeavesMissingOrOriginOnlyFilesAlone() throws Exception {
		Path game = Files.createDirectory(dir.resolve("root-game"));
		Path data = Files.createDirectory(dir.resolve("root-data"));
		ClientStorage storage = TestDataRoot.open(game, data);
		ConnectionJsons.KnownHostsBootstrapFields evil = new ConnectionJsons.KnownHostsBootstrapFields();
		evil.origin = "evil.example.com";
		Durable.rebuildable(
				game.resolve("automodpack-bootstrap.json"), ConnectionJsons.KnownHostsBootstrapFields.class,
				"Bootstrap export").write(evil);
		assertTrue(BootstrapInstaller.importIfPresent(storage, new ClientConfigJsons.ClientConfigFieldsV3()).isEmpty());
		assertTrue(Files.exists(game.resolve("automodpack-bootstrap.json")));
		assertNull(OriginTrustStore.get(storage, AddressHelpers.parseOrigin("evil.example.com")));
		Path originGame = Files.createDirectory(dir.resolve("origin-game"));
		ClientStorage originStorage = TestDataRoot.open(originGame, Files.createDirectory(dir.resolve("origin-data")));
		ConnectionJsons.KnownHostsBootstrapFields origin = new ConnectionJsons.KnownHostsBootstrapFields();
		origin.origin = "play.example.com";
		Durable.rebuildable(
				originStorage.bootstrapFile(), ConnectionJsons.KnownHostsBootstrapFields.class, "Bootstrap export")
				.write(origin);
		BootstrapInstaller.Receipt receipt = BootstrapInstaller
				.importIfPresent(originStorage, new ClientConfigJsons.ClientConfigFieldsV3())
				.orElseThrow();
		assertFalse(receipt.bootstrap().hasFingerprint());
		assertNull(OriginTrustStore.get(originStorage, AddressHelpers.parseOrigin("play.example.com")));
		assertFalse(Files.exists(originGame.resolve("servers.dat")));
		Path missingGame = Files.createDirectory(dir.resolve("missing-game"));
		ClientStorage missingStorage = TestDataRoot
				.open(missingGame, Files.createDirectory(dir.resolve("missing-data")));
		assertTrue(
				BootstrapInstaller.importIfPresent(missingStorage, new ClientConfigJsons.ClientConfigFieldsV3())
						.isEmpty());
	}
}
