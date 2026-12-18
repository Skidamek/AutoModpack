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
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.utils.Throwables;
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
	private final Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt;
	private final CustomizableTrustManager.SessionTrust sessionTrust;
	private final CustomizableTrustManager trustManager;
	private final SSLContext sslContext;

	private final CodingLedger codings = new CodingLedger();

	CustomizableTrustManager.SessionTrust sessionTrust() {
		return sessionTrust;
	}

	/** The compression every lane of this host has observed. */
	CodingLedger codings() {
		return codings;
	}

	/** {@code trustStore} is the CA set; null is the JDK's, and only tests pass their own. */
	LaneConnector(ConnectionJsons.ConnectionInfo connectionInfo,
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt, HolepunchRoute route, KeyStore trustStore) {
		this.connectionInfo = connectionInfo;
		this.route = route;
		this.trustPrompt = trustPrompt;
		this.sessionTrust = new CustomizableTrustManager.SessionTrust(
				AddressHelpers.formatAddress(connectionInfo.origin), connectionInfo.expectedFingerprint,
				connectionInfo.expectedSigningFingerprint);
		CustomizableTrustManager manager;
		try {
			manager = new CustomizableTrustManager(sessionTrust, null, trustStore);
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
	 * Opens one validated lane. A lane parked on a manual trust decision never sends the secret; the handoff probes it
	 * once and replaces it with a fresh handshake, so the player is never asked twice.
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
												trustPrompt != null))
								.thenApply(verdict -> new Validated(candidate, verdict)))
				.thenComposeAsync(validated -> {
					TlsCandidate candidate = validated.candidate();
					Connection connection;
					try {
						X509Certificate leaf = peerLeaf(candidate.socket());
						String leafFingerprint = getFingerprint(leaf);
						candidate.socket().setSoTimeout(TRANSFER_IDLE_TIMEOUT_MILLIS);
						connection = new Connection(
								candidate.socket(), candidate.transport(), () -> sessionTrust.trustOf(leafFingerprint),
								secret, hostHeader, DownloadClient.NET_EXECUTOR, slotFreed, codings);
						if (validated.verdict() != CandidateTrustValidation.Verdict.PLAYER) {
							return CompletableFuture.completedFuture(connection);
						}
						return askPlayer(connection, candidate.socket(), leaf, leafFingerprint).thenCompose(
								ignored -> handoff(
										connection, candidate.socket(), secret, hostHeader, slotFreed, retryHandoff));
					} catch (IOException | CertificateException e) {
						closeQuietly(candidate.socket());
						throw new CompletionException(e);
					}
				}, DownloadClient.NET_EXECUTOR);
	}

	private record Validated(TlsCandidate candidate, CandidateTrustValidation.Verdict verdict) {}

	/**
	 * The player's Verify step for a leaf nothing vouched for. The parked lane is UNBOUND, so it fetches
	 * {@code /head.sig} without the secret: when it verifies and names this exact leaf, the player is also offered the
	 * Server fingerprint. Accepting trusts the leaf (and the offered signer for this session); the prompt owns saving.
	 */
	private CompletableFuture<Void> askPlayer(
			Connection connection,
			SSLSocket socket,
			X509Certificate leaf,
			String leafFingerprint) {
		return DownloadClient.headSignature(connection).handle((fetch, error) -> {
			HeadSignature signature = fetch == null ? null : DownloadClient.verifiedOrNull(fetch.body());
			return signature != null && leafFingerprint.equals(signature.tlsLeafSha256()) ? signature.key() : null;
		}).thenCompose(signer -> {
			CompletableFuture<Boolean> decision;
			try {
				decision = Objects.requireNonNull(
						trustPrompt.apply(new ManualVerify(leaf, leafFingerprint, signer)), "trust prompt result");
			} catch (Exception e) {
				return rejectPlayerLane(connection, socket, new IOException("Certificate trust callback failed", e));
			}
			return decision.handle((trusted, error) -> {
				if (error != null) {
					connection.close();
					Throwable cause = Throwables.unwrap(error);
					if (cause instanceof CertificateTrustCancelledException cancelled) {
						throw new CompletionException(cancelled);
					}
					throw new CompletionException(new IOException("Certificate trust decision failed", cause));
				}
				if (!trusted) {
					socket.getSession().invalidate();
					connection.close();
					throw new CompletionException(
							new CertificateRejectedException(CertificateRejectedException.Reason.PLAYER));
				}
				try {
					sessionTrust.accept(leaf);
				} catch (CertificateException e) {
					connection.close();
					throw new CompletionException(e);
				}
				if (signer != null) sessionTrust.adoptSigningPin(signer.fingerprint());
				return null;
			});
		});
	}

	private static <T> CompletableFuture<T> rejectPlayerLane(Connection connection, SSLSocket socket, Throwable error) {
		socket.getSession().invalidate();
		connection.close();
		return CompletableFuture.failedFuture(error);
	}

	/** A lane parked across the player's decision may have been closed by the peer meanwhile; it is replaced once by a fresh handshake that resumes as the accepted leaf. */
	private CompletableFuture<Connection> handoff(
			Connection connection,
			SSLSocket socket,
			String secret,
			String hostHeader,
			Runnable slotFreed,
			boolean retryHandoff) {
		if (retryHandoff && peerClosed(socket)) {
			connection.close();
			return open(secret, hostHeader, slotFreed, false);
		}
		try {
			socket.setSoTimeout(TRANSFER_IDLE_TIMEOUT_MILLIS);
		} catch (IOException e) {
			connection.close();
			return CompletableFuture.failedFuture(e);
		}
		return CompletableFuture.completedFuture(connection);
	}

	private static X509Certificate peerLeaf(SSLSocket socket) throws IOException {
		Certificate[] peers = socket.getSession().getPeerCertificates();
		if (peers.length == 0 || !(peers[0] instanceof X509Certificate leaf)) {
			throw new IOException("The server presented no X.509 certificate");
		}
		return leaf;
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
