package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStoreException;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.mcholepunch.HolepunchClient;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.HolepunchOptions;
import pl.skidam.mcholepunch.HolepunchRoute;
import pl.skidam.mcholepunch.Marker;

/** One lane's way onto an endpoint: resolve the route, open the transport, magic handshake, TLS, trust ladder. */
final class LaneConnector {

	private record TlsCandidate(SSLSocket socket, Socket transport) {}

	private final ConnectionJsons.ConnectionInfo connectionInfo;
	private final HolepunchRoute route;
	private final Function<X509Certificate, CompletableFuture<Boolean>> trustCallback;
	private final CustomizableTrustManager.SessionTrust sessionTrust;
	private final CustomizableTrustManager trustManager;
	private final SSLContext sslContext;

	CustomizableTrustManager.SessionTrust sessionTrust() {
		return sessionTrust;
	}

	LaneConnector(ConnectionJsons.ConnectionInfo connectionInfo,
			Function<X509Certificate, CompletableFuture<Boolean>> trustCallback, HolepunchRoute route) {
		this.connectionInfo = connectionInfo;
		this.route = route;
		this.trustCallback = trustCallback;
		this.sessionTrust = new CustomizableTrustManager.SessionTrust(
				AddressHelpers.formatAddress(connectionInfo.origin), connectionInfo.expectedFingerprint);
		CustomizableTrustManager manager;
		try {
			manager = new CustomizableTrustManager(sessionTrust, null);
		} catch (KeyStoreException e) {
			throw new IllegalStateException("Failed to initialize certificate trust", e);
		}
		// One trust manager and SSLContext per client: the TLS 1.3 session cache lives in the context, and the
		// per-socket deferred state keeps concurrent handshakes from sharing a slot.
		this.trustManager = manager;
		this.sslContext = CandidateTrustValidation.newSslContext(manager);
	}

	/** Resolves the route once per session: holepunch's resolved route, or a direct address after a brief DNS retry for freshly cut records. */
	static CompletableFuture<HolepunchRoute> resolveRouteAsync(ConnectionJsons.ConnectionInfo connectionInfo) {
		InetSocketAddress endpoint = connectionInfo.endpoint;
		if (connectionInfo.connectionMode == ModpackConnectionMode.HOLEPUNCH) {
			return HolepunchClient.resolve(endpoint.getHostString(), endpoint.getPort()).toCompletableFuture();
		}

		return CompletableFuture.supplyAsync(() -> {
			String host = endpoint.getHostString();
			// Freshly-cut DNS records can lag the advertisement; retry briefly before giving up.
			for (int attempt = 0; attempt < 3; attempt++) {
				if (attempt > 0) {
					try {
						Thread.sleep(1500);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new CompletionException(
								new IOException("Interrupted while resolving endpoint host: " + host));
					}
				}
				InetSocketAddress address = new InetSocketAddress(host, endpoint.getPort());
				if (!address.isUnresolved()) return HolepunchRoute.at(host, endpoint.getPort(), address);
			}
			throw new CompletionException(new IOException("Failed to resolve endpoint host: " + host));
		}, DownloadClient.NET_EXECUTOR);
	}

	/**
	 * Opens one validated lane. A lane parked on a manual trust decision never sends; the handoff probes it once and
	 * replaces it with a fresh handshake, so the player is never asked twice.
	 */
	CompletableFuture<Connection> open(String secret, String hostHeader, Runnable slotFreed) {
		return open(secret, hostHeader, slotFreed, true);
	}

	/** The handoff replacement happens once per open, never as a loop: a peer that keeps closing parked lanes gets the fresh handshake and then its ordinary failure. */
	private CompletableFuture<Connection> open(
			String secret,
			String hostHeader,
			Runnable slotFreed,
			boolean retryHandoff) {
		// Per attempt, never shared: a concurrent open that never asked the player must not be probed as if it had.
		AtomicBoolean parkedWhileDeciding = new AtomicBoolean();
		Function<X509Certificate, CompletableFuture<Boolean>> attemptTrust = trustCallback == null ? null
				: certificate -> {
					parkedWhileDeciding.set(true);
					return trustCallback.apply(certificate);
				};
		return CompletableFuture.supplyAsync(() -> {
			Socket plainSocket;
			try {
				plainSocket = connectTransport();
			} catch (IOException e) {
				throw new CompletionException(e);
			}
			SSLSocket tlsSocket = null;
			try {
				plainSocket.setSoTimeout(NETWORK_TIMEOUT_MILLIS);
				if (connectionInfo.connectionMode == ModpackConnectionMode.MAGIC) {
					DataOutputStream plainOut = new DataOutputStream(
							new BufferedOutputStream(plainSocket.getOutputStream()));
					DataInputStream plainIn = new DataInputStream(
							new BufferedInputStream(plainSocket.getInputStream()));
					byte[] hostBytes = route.handshakeHost().getBytes(StandardCharsets.UTF_8);
					plainOut.writeInt(MAGIC_AMMH);
					plainOut.writeShort(hostBytes.length);
					plainOut.write(hostBytes);
					plainOut.flush();
					int handshakeResponse = plainIn.readInt();
					if (handshakeResponse != MAGIC_AMOK) {
						throw new IOException("Invalid response from server: " + handshakeResponse);
					}
				}
				// TLS identity follows the endpoint, so tunnels present their own certificate; the origin stays the trust root.
				tlsSocket = CandidateTrustValidation
						.wrapWithTls(plainSocket, sslContext, route.handshakeHost(), route.handshakePort());
				if (plainSocket instanceof HolepunchSocket holepunchSocket) {
					try {
						holepunchSocket.enableTlsTrafficCamouflage(true);
						holepunchSocket.commitTransportUpgrade()
								.toCompletableFuture()
								.get(NETWORK_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException("Holepunch transport upgrade interrupted", e);
					} catch (ExecutionException | TimeoutException e) {
						throw new IOException("Holepunch transport handoff failed", e);
					}
				}
				tlsSocket.setSoTimeout(0);
				return new TlsCandidate(tlsSocket, plainSocket);
			} catch (IOException e) {
				// The candidate never reached validation, so this spends its deferred entry.
				if (tlsSocket != null) trustManager.forget(tlsSocket);
				closeQuietly(plainSocket);
				throw new CompletionException(e);
			}
		}, DownloadClient.NET_EXECUTOR)
				.thenCompose(
						candidate -> CandidateTrustValidation
								.validate(
										new CandidateTrustValidation.Candidate(
												candidate.socket(), trustManager, sessionTrust,
												connectionInfo.origin.getHostString(), route.handshakeHost(),
												attemptTrust))
								.thenApply(ignored -> candidate))
				.thenComposeAsync(candidate -> {
					if (retryHandoff && parkedWhileDeciding.get() && peerClosed(candidate.socket())) {
						closeQuietly(candidate.socket());
						return open(secret, hostHeader, slotFreed, false);
					}
					try {
						candidate.socket().setSoTimeout(TRANSFER_IDLE_TIMEOUT_MILLIS);
						return CompletableFuture.completedFuture(
								new Connection(
										candidate.socket(), candidate.transport(), secret, hostHeader,
										DownloadClient.NET_EXECUTOR, slotFreed));
					} catch (IOException e) {
						closeQuietly(candidate.socket());
						throw new CompletionException(e);
					}
				}, DownloadClient.NET_EXECUTOR);
	}

	/** A bounded read of a socket nobody wrote to: EOF, a byte or an error means dead, a timeout means alive. */
	private static boolean peerClosed(SSLSocket socket) {
		try {
			socket.setSoTimeout(500);
			socket.getInputStream().read();
			return true;
		} catch (SocketTimeoutException alive) {
			return false;
		} catch (IOException dead) {
			return true;
		}
	}

	private static HolepunchOptions holepunchOptions(String marker) {
		HolepunchOptions.Builder builder = HolepunchOptions.builder()
				.connectTimeout(NETWORK_TIMEOUT)
				.negotiationTimeout(NETWORK_TIMEOUT)
				.marker(marker == null ? NetUtils.HOLEPUNCH_MARKER : Marker.fromHex(marker));
		if (Environment.current().platform() == ModPlatform.FORGE) {
			builder.handshakeHostSuffix(HolepunchOptions.FORGE_FML3_HANDSHAKE_HOST_SUFFIX);
		}
		return builder.build();
	}

	private Socket connectTransport() throws IOException {
		if (connectionInfo.connectionMode != ModpackConnectionMode.HOLEPUNCH) {
			Socket socket = new Socket();
			try {
				socket.connect(route.transportAddress(), NETWORK_TIMEOUT_MILLIS);
			} catch (IOException e) {
				throw new IOException(
						"Failed to connect to modpack endpoint "
								+ AddressHelpers.formatAddressLiteral(route.transportAddress()),
						e);
			}
			// Small request heads must not sit behind Nagle while the server waits for them.
			socket.setTcpNoDelay(true);
			// Helps plain TCP NAT mappings survive the parked trust decision; zero protocol impact.
			socket.setKeepAlive(true);
			return socket;
		}

		int protocolVersion = MinecraftProtocols.forVersion(Environment.current().mcVersion());
		String target = AddressHelpers.formatAddressLiteral(route.transportAddress());

		HolepunchSocket socket = new HolepunchSocket();
		try {
			HolepunchConnection connection = HolepunchClient
					.connect(route, protocolVersion, socket.handler(), holepunchOptions(connectionInfo.marker))
					.toCompletableFuture()
					.get(NETWORK_TIMEOUT.plus(NETWORK_TIMEOUT).toSeconds(), TimeUnit.SECONDS);
			socket.setConnection(connection);
			return socket;
		} catch (InterruptedException e) {
			closeQuietly(socket);
			Thread.currentThread().interrupt();
			throw new IOException("Holepunch connect interrupted for " + target, e);
		} catch (Exception e) {
			closeQuietly(socket);
			throw new IOException("Holepunch connect failed for " + target, e.getCause() == null ? e : e.getCause());
		}
	}

}
