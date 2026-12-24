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
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.signing.HybridPublicKey;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.HolepunchClient;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.HolepunchOptions;
import pl.skidam.mcholepunch.HolepunchRoute;
import pl.skidam.mcholepunch.Marker;

/** One lane's way onto an endpoint: resolve the route, open the transport, magic handshake, TLS, trust ladder. */
final class LaneConnector {

	private record TlsCandidate(SSLSocket socket, Socket transport) {}

	@FunctionalInterface
	interface PromptGate {
		/** Returns the timeout that already ended the open, or null when the prompt owns time and may run. */
		NetworkTimeoutException enterPrompt();
	}

	private final ConnectionJsons.ConnectionInfo connectionInfo;
	private final HolepunchRoute route;
	private final Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt;
	private final CustomizableTrustManager.SessionTrust sessionTrust;
	private final CustomizableTrustManager trustManager;
	private final SSLContext sslContext;
	private final AtomicReference<Deadline> initialOpenDeadline;
	private final PromptGate promptGate;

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
			Function<ManualVerify, CompletableFuture<Boolean>> trustPrompt, HolepunchRoute route, KeyStore trustStore,
			Deadline initialOpenDeadline, PromptGate promptGate) {
		this.connectionInfo = connectionInfo;
		this.route = route;
		this.trustPrompt = trustPrompt;
		this.initialOpenDeadline = new AtomicReference<>(initialOpenDeadline);
		this.promptGate = promptGate;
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

	/** Resolves the route once per session with the direct DNS envelope. */
	static CompletableFuture<HolepunchRoute> resolveRouteAsync(ConnectionJsons.ConnectionInfo connectionInfo) {
		return resolveRouteAsync(connectionInfo, Deadline.after(NetworkTimings.DIRECT_DNS_TIMEOUT));
	}

	/**
	 * Resolves the route once per session. DNS and holepunch resolution have their own deadline phase; direct
	 * hostnames use {@link DirectDnsResolver}.
	 */
	static CompletableFuture<HolepunchRoute> resolveRouteAsync(
			ConnectionJsons.ConnectionInfo connectionInfo,
			Deadline deadline) {
		InetSocketAddress endpoint = connectionInfo.endpoint;
		String host = endpoint.getHostString();
		int port = endpoint.getPort();
		Deadline dnsDeadline = deadline.phase(NetworkTimings.DIRECT_DNS_TIMEOUT);
		if (PeerHosts.isPeerHost(host)) {
			if (connectionInfo.connectionMode != ModpackConnectionMode.HOLEPUNCH) {
				return CompletableFuture.failedFuture(
						new IOException("A peer link carries only HOLEPUNCH, not " + connectionInfo.connectionMode));
			}
			return CompletableFuture.supplyAsync(() -> {
				try {
					return HolepunchRoute.at(host, port, PeerLinks.transportAddress(host));
				} catch (IOException e) {
					throw new CompletionException(e);
				}
			}, DownloadClient.NET_EXECUTOR);
		}
		if (connectionInfo.connectionMode == ModpackConnectionMode.HOLEPUNCH) {
			CompletableFuture<HolepunchRoute> resolved = HolepunchClient.resolve(host, port).toCompletableFuture();
			return NetworkDeadlines.within(
					resolved, dnsDeadline, NetworkTimeoutException.Phase.DNS, host, () -> resolved.cancel(true));
		}
		return DirectDnsResolver.resolve(host, dnsDeadline)
				.thenApply(address -> HolepunchRoute.at(host, port, new InetSocketAddress(address, port)));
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
		Deadline supplied = initialOpenDeadline.getAndSet(null);
		Duration defaultBudget = NetworkTimings
				.laneOpenTimeout(connectionInfo.connectionMode == ModpackConnectionMode.HOLEPUNCH);
		final Deadline laneDeadline = supplied != null ? supplied : Deadline.after(defaultBudget);
		return CompletableFuture.supplyAsync(() -> {
			try {
				return openTlsCandidate(laneDeadline);
			} catch (IOException e) {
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
						candidate.socket().setSoTimeout(NetworkTimings.TRANSFER_IDLE_TIMEOUT_MILLIS);
						connection = new Connection(
								candidate.socket(), candidate.transport(), () -> sessionTrust.trustOf(leafFingerprint),
								secret, hostHeader, DownloadClient.NET_EXECUTOR, slotFreed, codings);
						if (validated.verdict() != CandidateTrustValidation.Verdict.PLAYER) {
							return CompletableFuture.completedFuture(connection);
						}
						return askPlayer(connection, candidate.socket(), leaf, leafFingerprint, laneDeadline)
								.thenCompose(
										ignored -> handoff(
												connection, candidate.socket(), secret, hostHeader, slotFreed,
												retryHandoff));
					} catch (IOException | CertificateException e) {
						closeQuietly(candidate.socket());
						throw new CompletionException(e);
					}
				}, DownloadClient.NET_EXECUTOR);
	}

	/** Connects, runs the MAGIC and TLS handshakes under one absolute deadline, and returns the validated candidate. */
	private TlsCandidate openTlsCandidate(Deadline laneDeadline) throws IOException {
		Socket plainSocket = connectTransport(laneDeadline);
		Deadline handshakeDeadline = laneDeadline.phase(NetworkTimings.HANDSHAKE_TIMEOUT);
		if (handshakeDeadline.expired()) {
			closeQuietly(plainSocket);
			throw NetworkTimeoutException
					.expired(NetworkTimeoutException.Phase.HANDSHAKE, peerLabel(), handshakeDeadline);
		}
		AtomicBoolean timedOut = new AtomicBoolean();
		ScheduledFuture<?> watchdog = DownloadClient.RETRY_SCHEDULER.schedule(() -> {
			timedOut.set(true);
			closeQuietly(plainSocket);
		}, handshakeDeadline.remainingNanos(), TimeUnit.NANOSECONDS);
		SSLSocket tlsSocket = null;
		try {
			plainSocket.setSoTimeout(handshakeDeadline.remainingMillisClamped());
			exchangeMagic(plainSocket);
			// TLS identity follows the endpoint, so tunnels present their own certificate; the origin stays the trust root.
			tlsSocket = CandidateTrustValidation
					.wrapWithTls(plainSocket, sslContext, route.handshakeHost(), route.handshakePort());
			upgradeHolepunch(plainSocket, handshakeDeadline);
			watchdog.cancel(false);
			watchdog = null;
			if (timedOut.get() || handshakeDeadline.expired()) {
				throw NetworkTimeoutException
						.expired(NetworkTimeoutException.Phase.HANDSHAKE, peerLabel(), handshakeDeadline);
			}
			tlsSocket.setSoTimeout(0);
			return new TlsCandidate(tlsSocket, plainSocket);
		} catch (IOException e) {
			// The candidate never reached validation, so this spends its deferred entry.
			if (tlsSocket != null) trustManager.forget(tlsSocket);
			closeQuietly(plainSocket);
			if (e instanceof NetworkTimeoutException) throw e;
			if (timedOut.get() || handshakeDeadline.expired()) {
				throw NetworkTimeoutException
						.expired(NetworkTimeoutException.Phase.HANDSHAKE, peerLabel(), handshakeDeadline, e);
			}
			throw e;
		} finally {
			if (watchdog != null) watchdog.cancel(false);
		}
	}

	private void exchangeMagic(Socket plainSocket) throws IOException {
		if (connectionInfo.connectionMode != ModpackConnectionMode.MAGIC) return;
		DataOutputStream out = new DataOutputStream(new BufferedOutputStream(plainSocket.getOutputStream()));
		DataInputStream in = new DataInputStream(new BufferedInputStream(plainSocket.getInputStream()));
		byte[] hostBytes = route.handshakeHost().getBytes(StandardCharsets.UTF_8);
		out.writeInt(MAGIC_AMMH);
		out.writeShort(hostBytes.length);
		out.write(hostBytes);
		out.flush();
		int response = in.readInt();
		if (response != MAGIC_AMOK) throw new IOException("Invalid response from server: " + response);
	}

	private void upgradeHolepunch(Socket plainSocket, Deadline handshakeDeadline) throws IOException {
		if (!(plainSocket instanceof HolepunchSocket holepunchSocket)) return;
		try {
			holepunchSocket.enableTlsTrafficCamouflage(true);
			long remainingNanos = handshakeDeadline.remainingNanos();
			if (remainingNanos <= 0L) throw new TimeoutException("handshake budget exhausted");
			holepunchSocket.commitTransportUpgrade().toCompletableFuture().get(remainingNanos, TimeUnit.NANOSECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Holepunch transport upgrade interrupted", e);
		} catch (TimeoutException e) {
			throw NetworkTimeoutException
					.expired(NetworkTimeoutException.Phase.HANDSHAKE, peerLabel(), handshakeDeadline, e);
		} catch (ExecutionException e) {
			throw new IOException("Holepunch transport handoff failed", e);
		}
	}

	private record Validated(TlsCandidate candidate, CandidateTrustValidation.Verdict verdict) {}

	/**
	 * The player's Verify step for a leaf nothing vouched for. The parked lane is UNBOUND, so it fetches
	 * {@code /head.sig} without the secret: when it verifies and names this exact leaf, the player is also offered the
	 * Server fingerprint.
	 */
	private CompletableFuture<Void> askPlayer(
			Connection connection,
			SSLSocket socket,
			X509Certificate leaf,
			String leafFingerprint,
			Deadline openDeadline) {
		return fetchPromptSigner(connection, socket, leafFingerprint, openDeadline).thenCompose(signer -> {
			NetworkTimeoutException blocked = promptGate.enterPrompt();
			if (blocked != null) return rejectPlayerLane(connection, socket, blocked);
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

	private CompletableFuture<HybridPublicKey> fetchPromptSigner(
			Connection connection,
			SSLSocket socket,
			String leafFingerprint,
			Deadline openDeadline) {
		Deadline headDeadline = openDeadline.phase(NetworkTimings.HEAD_SIGNATURE_TIMEOUT);
		if (headDeadline.expired()) {
			return rejectPlayerLane(
					connection, socket, NetworkTimeoutException
							.expired(NetworkTimeoutException.Phase.HEAD_SIGNATURE, peerLabel(), headDeadline));
		}
		try {
			socket.setSoTimeout(headDeadline.remainingMillisClamped());
		} catch (IOException e) {
			return rejectPlayerLane(connection, socket, e);
		}
		return NetworkDeadlines.within(
				DownloadClient.headSignature(connection), headDeadline, NetworkTimeoutException.Phase.HEAD_SIGNATURE,
				peerLabel(), () -> {
					socket.getSession().invalidate();
					connection.close();
				}).handle((fetch, error) -> {
					if (error != null) {
						Throwable cause = Throwables.unwrap(error);
						if (cause instanceof NetworkTimeoutException timeout) {
							throw new CompletionException(timeout);
						}
						return null;
					}
					HeadSignature signature = fetch == null ? null : DownloadClient.verifiedOrNull(fetch.body());
					return signature != null && leafFingerprint.equals(signature.tlsLeafSha256()) ? signature.key()
							: null;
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
			socket.setSoTimeout(NetworkTimings.TRANSFER_IDLE_TIMEOUT_MILLIS);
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
			socket.setSoTimeout(NetworkTimings.PEER_LIVENESS_TIMEOUT_MILLIS);
			socket.getInputStream().read();
			return true;
		} catch (SocketTimeoutException alive) {
			return false;
		} catch (IOException dead) {
			return true;
		}
	}

	private String peerLabel() {
		return AddressHelpers.formatAddress(connectionInfo.endpoint);
	}

	private static HolepunchOptions holepunchOptions(String marker) {
		HolepunchOptions.Builder builder = HolepunchOptions.builder()
				.connectTimeout(NetworkTimings.NETWORK_TIMEOUT)
				.negotiationTimeout(NetworkTimings.NETWORK_TIMEOUT)
				.marker(marker == null ? NetUtils.HOLEPUNCH_MARKER : Marker.fromHex(marker));
		if (Environment.current().platform() == ModPlatform.FORGE) {
			builder.handshakeHostSuffix(HolepunchOptions.FORGE_FML3_HANDSHAKE_HOST_SUFFIX);
		}
		return builder.build();
	}

	private Socket connectTransport(Deadline openDeadline) throws IOException {
		if (connectionInfo.connectionMode != ModpackConnectionMode.HOLEPUNCH) {
			Deadline connectDeadline = openDeadline.phase(NetworkTimings.CONNECT_TIMEOUT);
			if (connectDeadline.expired()) {
				throw NetworkTimeoutException
						.expired(NetworkTimeoutException.Phase.CONNECT, peerLabel(), connectDeadline);
			}
			Socket socket = new Socket();
			try {
				socket.connect(route.transportAddress(), connectDeadline.remainingMillisClamped());
			} catch (SocketTimeoutException timeout) {
				closeQuietly(socket);
				throw NetworkTimeoutException
						.expired(NetworkTimeoutException.Phase.CONNECT, peerLabel(), connectDeadline, timeout);
			} catch (IOException e) {
				closeQuietly(socket);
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

		Deadline connectDeadline = openDeadline.phase(NetworkTimings.HOLEPUNCH_CONNECT_TIMEOUT);
		if (connectDeadline.expired()) {
			throw NetworkTimeoutException.expired(NetworkTimeoutException.Phase.CONNECT, peerLabel(), connectDeadline);
		}
		int protocolVersion = MinecraftProtocols.forVersion(Environment.current().mcVersion());
		String target = AddressHelpers.formatAddressLiteral(route.transportAddress());

		HolepunchSocket socket = new HolepunchSocket();
		try {
			HolepunchConnection connection = HolepunchClient
					.connect(route, protocolVersion, socket.handler(), holepunchOptions(connectionInfo.marker))
					.toCompletableFuture()
					.get(connectDeadline.remainingNanos(), TimeUnit.NANOSECONDS);
			socket.setConnection(connection);
			return socket;
		} catch (InterruptedException e) {
			closeQuietly(socket);
			Thread.currentThread().interrupt();
			throw new IOException("Holepunch connect interrupted for " + target, e);
		} catch (TimeoutException timeout) {
			closeQuietly(socket);
			throw NetworkTimeoutException
					.expired(NetworkTimeoutException.Phase.CONNECT, peerLabel(), connectDeadline, timeout);
		} catch (Exception e) {
			closeQuietly(socket);
			throw new IOException("Holepunch connect failed for " + target, e.getCause() == null ? e : e.getCause());
		}
	}

}
