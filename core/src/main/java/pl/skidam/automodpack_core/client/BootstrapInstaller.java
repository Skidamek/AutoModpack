package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.storage.StoragePaths.BOOTSTRAP_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.update.ClientStorage;

/** One-shot import of a human-dropped instance-root bootstrap file into client runtime state. */
public final class BootstrapInstaller {
	private static final Logger LOGGER = LogManager.getLogger(BootstrapInstaller.class);

	private BootstrapInstaller() {}

	public static Optional<Receipt> importIfPresent(ClientStorage storage, ClientConfigFieldsV3 clientConfig) {
		Path instanceRootBootstrap = storage.gameDirectory().resolve(BOOTSTRAP_FILE.getFileName());
		if (Files.isRegularFile(instanceRootBootstrap) && !instanceRootBootstrap.equals(storage.bootstrapFile())) {
			LOGGER.warn(
					"Ignoring instance-root {}; packs can write that path. Place the file at {}",
					BOOTSTRAP_FILE.getFileName(), BOOTSTRAP_FILE);
		}
		if (!Files.isRegularFile(storage.bootstrapFile())) return Optional.empty();

		String json;
		try {
			json = Files.readString(storage.bootstrapFile(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to read bootstrap file " + storage.bootstrapFile().toAbsolutePath().normalize(), e);
		}
		List<String> unknown = ConfigTools.unknownKeys(json, ConnectionJsons.KnownHostsBootstrapFields.class);
		if (!unknown.isEmpty()) {
			LOGGER.warn(
					"{}: unknown keys ignored: {}", storage.bootstrapFile().getFileName(), String.join(", ", unknown));
		}
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools
				.parse(json, ConnectionJsons.KnownHostsBootstrapFields.class);
		final BootstrapConfig.Validated bootstrap;
		try {
			bootstrap = BootstrapConfig.validate(fields);
		} catch (IllegalArgumentException e) {
			throw new ConfigTools.ConfigException(
					"Invalid bootstrap file " + storage.bootstrapFile().toAbsolutePath().normalize(), e);
		}

		String originKey = AddressHelpers.formatAddress(bootstrap.origin());
		String previousModpackId = storage.activeModpackId();
		ConnectionJsons.ConnectionInfo previousConnection = null;
		ConnectionJsons.CertificateTrustEntry previousTrust;
		try {
			previousTrust = OriginTrustStore.get(storage, bootstrap.origin());
			if (bootstrap.statesPins()) {
				OriginTrustStore.replace(
						storage, bootstrap.origin(), bootstrap.fingerprint(), bootstrap.signingFingerprint(),
						ConnectionJsons.Reason.SEED);
			}
			if (bootstrap.installsModpack()) {
				previousConnection = ConnectionStore.getConnection(storage, bootstrap.modpackId());
				ConnectionJsons.ConnectionInfo seeded = new ConnectionJsons.ConnectionInfo(
						bootstrap.origin(), bootstrap.endpoint(), bootstrap.connectionMode(), null);
				seeded.path = bootstrap.path();
				seeded.documentsPath = bootstrap.documentsPath();
				ConnectionStore.saveConnection(storage, bootstrap.modpackId(), seeded);
				storage.writePendingInstall(bootstrap.modpackId());
			}
			if (bootstrap.hasSecret()) {
				if (!bootstrap.installsModpack()) {
					throw new ConfigTools.ConfigException("Bootstrap secret requires an installable modpack");
				}
				ConnectionStore.saveClientSecret(
						storage, bootstrap.modpackId(), bootstrap.origin(), new Secrets.Secret(bootstrap.secret(), 0L));
			}
			if (bootstrap.hasServerName()) {
				ServerListFile
						.upsert(storage.gameDirectory().resolve("servers.dat"), bootstrap.serverName(), originKey);
			}
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to import bootstrap connection state", e);
		}

		if (bootstrap.hasSigningFingerprint()) {
			LOGGER.info(
					"Imported seeded Server fingerprint for origin {} ({})", originKey,
					NetUtils.shortenFingerprint(bootstrap.signingFingerprint()));
		}
		if (bootstrap.hasFingerprint()) {
			if (previousTrust == null) {
				LOGGER.info(
						"Imported seeded certificate pin for origin {} ({})", originKey,
						NetUtils.shortenFingerprint(bootstrap.fingerprint()));
			} else {
				LOGGER.info(
						"Replaced seeded certificate pin for origin {}: {} -> {}", originKey,
						NetUtils.shortenFingerprint(previousTrust.fingerprint),
						NetUtils.shortenFingerprint(bootstrap.fingerprint()));
			}
		}
		if (bootstrap.installsModpack()) {
			String oldOrigin = previousConnection == null || previousConnection.origin == null ? "none"
					: AddressHelpers.formatAddress(previousConnection.origin);
			String oldEndpoint = previousConnection == null || previousConnection.endpoint == null ? "none"
					: AddressHelpers.formatAddress(previousConnection.endpoint);
			LOGGER.info(
					"Seed selection {} -> {}; connection origin {} -> {}; endpoint {} -> {}", previousModpackId,
					bootstrap.modpackId(), oldOrigin, originKey, oldEndpoint,
					AddressHelpers.formatAddress(bootstrap.endpoint()));
		}

		try {
			Files.delete(storage.bootstrapFile());
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Bootstrap state was saved but the bootstrap file could not be deleted", e);
		}

		return Optional.of(new Receipt(bootstrap, clientConfig));
	}

	public record Receipt(BootstrapConfig.Validated bootstrap, ClientConfigFieldsV3 clientConfig) {
		public boolean installsModpack() {
			return bootstrap.installsModpack();
		}
	}
}
