package pl.skidam.automodpack_core.client;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.ContractRoutes;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.mcholepunch.Marker;

/** Fetches GET /advertise over a TLS lane under the standard trust ladder. */
public final class AdvertiseFetcher {
	private static final int MAX_ADVERTISE_BYTES = 64 * 1024;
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
			WireJsons.RouteFields route) {
		if (route == null || route.mode == null) return null;
		InetSocketAddress base = connectedAddress == null ? origin : connectedAddress;
		String effectiveHost = route.host == null || route.host.isBlank() ? AddressHelpers.endpointHost(base, origin)
				: route.host;
		int effectivePort = route.port == null ? base.getPort() : route.port;
		if (effectivePort < 1 || effectivePort > 65535) {
			throw new IllegalArgumentException("Invalid modpack endpoint port: " + effectivePort);
		}
		InetSocketAddress endpoint = AddressHelpers.format(effectiveHost, effectivePort);
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(
				origin, endpoint, route.mode, expectedFingerprint);
		if (route.marker != null) connection.marker = Marker.fromHex(route.marker).hex();
		return connection;
	}

	// The fetched route keeps marker (null for AutoModpack's own) so a per-server proxy reaches the server that answered.
	public static CompletableFuture<WireJsons.AdvertiseFields> fetchAsync(
			InetSocketAddress origin,
			String expectedFingerprint,
			String marker) {
		if (origin == null) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("Origin address is missing"));
		}
		ConnectionJsons.ConnectionInfo probeInfo = new ConnectionJsons.ConnectionInfo(
				origin, origin, ModpackConnectionMode.HOLEPUNCH, expectedFingerprint);
		probeInfo.marker = marker;
		return fetchAsync(probeInfo);
	}

	/** Fetches the advertisement from {@code connection}'s endpoint under its origin's trust ladder. */
	public static CompletableFuture<WireJsons.AdvertiseFields> fetchAsync(ConnectionJsons.ConnectionInfo connection) {
		if (isEssentialRelayHost(connection.origin)) {
			return CompletableFuture.failedFuture(
					new IOException("Essential world hosting relay does not expose a reachable AutoModpack endpoint"));
		}
		return DownloadClient
				.createAsync(connection, null, ManifestFetcher.manualValidationCallbackAsync(connection, true))
				.thenCompose(transport -> {
					BoundedByteArrayOutputStream buffer = new BoundedByteArrayOutputStream(MAX_ADVERTISE_BYTES);
					return transport
							.downloadDocument(
									ContractRoutes.ADVERTISE_KEY.getBytes(StandardCharsets.UTF_8), null, null, buffer)
							.thenApply(fetch -> {
								WireJsons.AdvertiseFields ad = WireJsons.AdvertiseFields
										.fromJson(buffer.toString(StandardCharsets.UTF_8));
								if (ad != null && ad.route != null) ad.route.marker = connection.marker;
								return ad;
							})
							.whenComplete((ad, error) -> transport.close());
				});
	}

	private static final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {
		private final int limit;

		BoundedByteArrayOutputStream(int limit) {
			this.limit = limit;
		}

		@Override
		public synchronized void write(int b) {
			if (count + 1 > limit) throw new IllegalStateException("Advertise payload exceeded " + limit + " bytes");
			super.write(b);
		}

		@Override
		public synchronized void write(byte[] b, int off, int len) {
			if (count + len > limit) throw new IllegalStateException("Advertise payload exceeded " + limit + " bytes");
			super.write(b, off, len);
		}
	}
}
