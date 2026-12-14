package pl.skidam.automodpack_core.client;

import java.net.InetSocketAddress;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;

public final class BootstrapConfig {
	private BootstrapConfig() {}

	public static Validated validate(ConnectionJsons.KnownHostsBootstrapFields fields) {
		if (fields == null) throw new IllegalArgumentException("Bootstrap configuration is missing");
		if (fields.origin == null || fields.origin.isBlank()) {
			throw new IllegalArgumentException("Bootstrap origin is required");
		}

		InetSocketAddress origin = AddressHelpers.parseOrigin(fields.origin);
		String fingerprint = fields.fingerprint == null || fields.fingerprint.isBlank() ? null
				: NetUtils.normalizeFingerprint(fields.fingerprint);
		String signingFingerprint = fields.signingFingerprint == null || fields.signingFingerprint.isBlank() ? null
				: NetUtils.normalizeFingerprint(fields.signingFingerprint);
		boolean hasEndpoint = fields.endpoint != null && !fields.endpoint.isBlank();
		boolean hasModpackId = fields.modpackId != null && !fields.modpackId.isBlank();
		String secret = Secrets.normalizeProvisioningSecret(fields.secret);
		String serverName = normalizeServerName(fields.serverName);

		if (!hasEndpoint) {
			if (hasModpackId) throw new IllegalArgumentException("Bootstrap modpackId requires an endpoint");
			if (fields.connectionMode != null) {
				throw new IllegalArgumentException("Bootstrap connectionMode requires an endpoint");
			}
			if (secret != null) throw new IllegalArgumentException("Bootstrap secret requires an endpoint");
			return new Validated(origin, fingerprint, signingFingerprint, null, null, null, null, serverName);
		}

		if (!hasModpackId || !ModpackId.isValid(fields.modpackId)) {
			throw new IllegalArgumentException("Bootstrap endpoint requires a valid modpackId");
		}
		if (fields.connectionMode == null) {
			throw new IllegalArgumentException("Bootstrap endpoint requires connectionMode");
		}
		InetSocketAddress endpoint = AddressHelpers.parseEndpoint(fields.endpoint);
		return new Validated(
				origin, fingerprint, signingFingerprint, fields.modpackId, endpoint, fields.connectionMode, secret,
				serverName);
	}

	/** The endpoint a bootstrap install advertises: the explicit one, or what the config and connection mode say this host serves. */
	public static InetSocketAddress resolveEndpoint(
			InetSocketAddress origin,
			ServerConfigJsons.ServerConfigFieldsV3 config,
			String explicitEndpoint,
			ModpackConnectionMode mode) {
		if (explicitEndpoint != null && !explicitEndpoint.isBlank()) {
			return AddressHelpers.parseEndpoint(explicitEndpoint);
		}

		String host = config.advertisedEndpointHost != null && !config.advertisedEndpointHost.isBlank()
				? config.advertisedEndpointHost.trim()
				: origin.getHostString();
		int port;
		if (config.advertisedEndpointPort > 0) {
			port = config.advertisedEndpointPort;
		} else if (mode == ModpackConnectionMode.HOLEPUNCH) {
			port = origin.getPort();
		} else if (mode == ModpackConnectionMode.MAGIC) {
			port = config.bindPort > 0 ? config.bindPort : origin.getPort();
		} else if (config.bindPort > 0) {
			port = config.bindPort;
		} else {
			throw new IllegalArgumentException(
					"HTTP bootstrap install requires an explicit endpoint or configured bindPort / advertisedEndpointPort");
		}
		return AddressHelpers.parseEndpoint(AddressHelpers.formatAddress(AddressHelpers.format(host, port)));
	}

	public static ConnectionJsons.KnownHostsBootstrapFields pin(
			InetSocketAddress origin,
			String fingerprint,
			String signingFingerprint,
			String serverName) {
		return validated(fields(origin, fingerprint, signingFingerprint, null, null, null, null, serverName));
	}

	public static ConnectionJsons.KnownHostsBootstrapFields install(
			InetSocketAddress origin,
			String fingerprint,
			String modpackId,
			InetSocketAddress endpoint,
			ModpackConnectionMode connectionMode,
			String secret) {
		return install(origin, fingerprint, null, modpackId, endpoint, connectionMode, secret, null);
	}

	public static ConnectionJsons.KnownHostsBootstrapFields install(
			InetSocketAddress origin,
			String fingerprint,
			String signingFingerprint,
			String modpackId,
			InetSocketAddress endpoint,
			ModpackConnectionMode connectionMode,
			String secret,
			String serverName) {
		return validated(
				fields(
						origin, fingerprint, signingFingerprint, modpackId, endpoint, connectionMode, secret,
						serverName));
	}

	/** The normalized form of {@code fields}, so an export always writes what an import accepts. */
	private static ConnectionJsons.KnownHostsBootstrapFields validated(
			ConnectionJsons.KnownHostsBootstrapFields fields) {
		Validated validated = validate(fields);
		return fields(
				validated.origin(), validated.fingerprint(), validated.signingFingerprint(), validated.modpackId(),
				validated.endpoint(), validated.connectionMode(), validated.secret(), validated.serverName());
	}

	private static ConnectionJsons.KnownHostsBootstrapFields fields(
			InetSocketAddress origin,
			String fingerprint,
			String signingFingerprint,
			String modpackId,
			InetSocketAddress endpoint,
			ModpackConnectionMode connectionMode,
			String secret,
			String serverName) {
		ConnectionJsons.KnownHostsBootstrapFields fields = new ConnectionJsons.KnownHostsBootstrapFields();
		fields.origin = AddressHelpers.formatAddress(origin);
		fields.fingerprint = fingerprint;
		fields.signingFingerprint = signingFingerprint;
		fields.modpackId = modpackId;
		fields.endpoint = endpoint == null ? null : AddressHelpers.formatAddress(endpoint);
		fields.connectionMode = connectionMode;
		fields.secret = secret;
		fields.serverName = serverName;
		return fields;
	}

	private static String normalizeServerName(String serverName) {
		return serverName == null || serverName.isBlank() ? null : serverName.trim();
	}

	public record Validated(
			InetSocketAddress origin,
			String fingerprint,
			String signingFingerprint,
			String modpackId,
			InetSocketAddress endpoint,
			ModpackConnectionMode connectionMode,
			String secret,
			String serverName) {
		public boolean installsModpack() {
			return endpoint != null;
		}

		public boolean hasSecret() {
			return secret != null && !secret.isBlank();
		}

		public boolean hasFingerprint() {
			return fingerprint != null && !fingerprint.isBlank();
		}

		public boolean hasSigningFingerprint() {
			return signingFingerprint != null && !signingFingerprint.isBlank();
		}

		/** Whether this bootstrap states the origin's pins at all; when it does, it replaces both. */
		public boolean statesPins() {
			return hasFingerprint() || hasSigningFingerprint();
		}

		public boolean hasServerName() {
			return serverName != null && !serverName.isBlank();
		}
	}
}
