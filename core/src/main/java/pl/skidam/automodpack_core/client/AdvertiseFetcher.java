package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.EndpointPaths;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.Marker;

/** Fetches GET /advertise over a TLS lane under the standard trust ladder, signed under the origin's signing pin when one is known. */
public final class AdvertiseFetcher {
	private static final String ESSENTIAL_RELAY_SUFFIX = ".essential-sps";

	private AdvertiseFetcher() {}

	public static boolean isEssentialRelayHost(InetSocketAddress origin) {
		if (origin == null) return false;
		String host = origin.getHostString();
		return host != null && host.toLowerCase(Locale.ROOT).endsWith(ESSENTIAL_RELAY_SUFFIX);
	}

	public static ConnectionJsons.ConnectionInfo resolveAdvertisedConnection(
			InetSocketAddress origin,
			InetSocketAddress connectedAddress,
			String expectedFingerprint,
			String expectedSigningFingerprint,
			WireJsons.RouteFields route) {
		if (route == null || route.mode == null) return null;
		InetSocketAddress base = connectedAddress == null ? origin : connectedAddress;
		String effectiveHost = route.host == null || route.host.isBlank() ? AddressHelpers.endpointHost(base, origin)
				: route.host;
		int effectivePort = route.port == null ? base.getPort() : route.port;
		if (effectivePort < 1 || effectivePort > 65535) {
			throw new IllegalArgumentException("Invalid modpack endpoint port: " + effectivePort);
		}
		String basePath = EndpointPaths.normalizeOrNull(route.path);
		String documentsPath = EndpointPaths.normalizeOrNull(route.documentsPath);
		EndpointPaths.requireHttpForPaths(route.mode, basePath, documentsPath);
		InetSocketAddress endpoint = AddressHelpers.format(effectiveHost, effectivePort);
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(
				origin, endpoint, route.mode, expectedFingerprint);
		connection.expectedSigningFingerprint = expectedSigningFingerprint;
		connection.path = basePath;
		connection.documentsPath = documentsPath;
		if (route.marker != null) connection.marker = Marker.fromHex(route.marker).hex();
		return connection;
	}

	// The fetched route keeps marker (null for AutoModpack's own) so a per-server proxy reaches the server that answered.
	public static CompletableFuture<WireJsons.AdvertiseFields> fetchAsync(
			InetSocketAddress origin,
			String expectedFingerprint,
			String expectedSigningFingerprint,
			String marker) {
		if (origin == null) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("Origin address is missing"));
		}
		ConnectionJsons.ConnectionInfo probeInfo = new ConnectionJsons.ConnectionInfo(
				origin, origin, ModpackConnectionMode.HOLEPUNCH, expectedFingerprint);
		probeInfo.expectedSigningFingerprint = expectedSigningFingerprint;
		probeInfo.marker = marker;
		return fetchAsync(probeInfo);
	}

	/**
	 * Fetches the advertisement from {@code connection}'s endpoint under its origin's trust ladder. A static pack host
	 * serves none, so the Minecraft server is asked on its own port instead, but only under a known Server fingerprint:
	 * without one, the self-signed certificate there would put a Verify step in front of a join that needs none.
	 */
	public static CompletableFuture<WireJsons.AdvertiseFields> fetchAsync(ConnectionJsons.ConnectionInfo connection) {
		if (isEssentialRelayHost(connection.origin)) {
			return CompletableFuture.failedFuture(
					new IOException("Essential world hosting relay does not expose a reachable AutoModpack endpoint"));
		}
		return DownloadClient
				.createAsync(connection, null, ManifestFetcher.manualValidationCallbackAsync(connection, true))
				.thenCompose(transport -> transport.fetchAdvertisement().thenApply(bytes -> {
					WireJsons.AdvertiseFields ad = WireJsons.AdvertiseFields
							.fromJson(new String(bytes, StandardCharsets.UTF_8));
					if (ad != null && ad.route != null) ad.route.marker = connection.marker;
					return ad;
				}).whenComplete((ad, error) -> transport.close()).exceptionallyCompose(error -> {
					String pin = transport.signingPin();
					// Any status counts, because a bucket that hides its listing answers 403 for a file it does not have.
					if (pin == null || connection.connectionMode == ModpackConnectionMode.HOLEPUNCH
							|| HttpStatusException.verdictOf(Throwables.unwrap(error)) == null) {
						return CompletableFuture.failedFuture(error);
					}
					return fetchAsync(connection.origin, connection.expectedFingerprint, pin, connection.marker);
				}));
	}
}
