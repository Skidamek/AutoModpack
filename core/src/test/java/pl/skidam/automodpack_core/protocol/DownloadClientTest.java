package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import java.util.stream.Stream;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.security.auth.x500.X500Principal;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Throwables;

/** The TLS download client, its trust ladder, the deferred-decision handoff, and the lane pool bounds. */
class DownloadClientTest {

	// RSA key generation dominates every trust test that only needs a certificate, so the class mints its keys once.
	static final KeyPair SHARED_KEY_PAIR = generateKeyPair();
	static final KeyPair SHARED_CA_KEY_PAIR = generateKeyPair();

	private static KeyPair generateKeyPair() {
		try {
			return NetUtils.generateKeyPair();
		} catch (Exception e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	@BeforeAll
	static void startTrust() {
		Trust.start();
	}

	@Test
	void takeBudgetSizesBySliceWithAStallFloor() {
		assertEquals(90_000_000_000L, ObjectTransfer.takeBudgetNanos(1));
		assertEquals(1_024_000_000_000L, ObjectTransfer.takeBudgetNanos(4L * 1024 * 1024));
	}

	@Test
	void throttledRetryDelayHonorsRetryAfterAndJittersTheFallback() {
		assertEquals(1000, ObjectTransfer.retryDelayMillis(HttpStatusException.of(503, false, 1000)));
		long fallback = ObjectTransfer.retryDelayMillis(HttpStatusException.of(429, false, -1));
		assertTrue(
				fallback >= 1000 && fallback < 2000, "the jittered default must stay in its bounded band: " + fallback);
		assertEquals(0, ObjectTransfer.retryDelayMillis(new IOException("a lane death retries at once")));
	}

	@Test
	void outstandingCapHalvesOnWireFailureDownToOneTakePerLane() {
		assertEquals(40, ObjectTransfer.reduceOutstandingCap(80));
		assertEquals(DownloadClient.LANES, ObjectTransfer.reduceOutstandingCap(DownloadClient.LANES));
		assertEquals(DownloadClient.LANES, ObjectTransfer.reduceOutstandingCap(DownloadClient.LANES + 1));
	}

	@Test
	void localDestinationOpenFailureHasTypedStorageBoundary(@TempDir Path directory) throws Exception {
		Path destination = Files.createDirectory(directory.resolve("destination"));
		assertThrows(LocalStorageException.class, () -> LocalFileWriter.open(destination));
	}

	@Test
	void pinsPassDeferAndNothingRecovers() throws Exception {
		X509Certificate accepted = NetUtils.selfSign(SHARED_KEY_PAIR);
		X509Certificate changed = NetUtils.selfSign(SHARED_KEY_PAIR);
		String fingerprint = NetUtils.getFingerprint(accepted);
		var configuredTrust = new CustomizableTrustManager.SessionTrust("origin.example:25565", fingerprint);
		var configuredManager = new CustomizableTrustManager(configuredTrust, null);
		assertDoesNotThrow(() -> configuredManager.checkServerTrusted(new X509Certificate[]{accepted}, "RSA"));
		assertNull(configuredManager.getDeferredFailure(null));
		assertTrue(
				configuredManager.isPinMatched(null),
				"the pin match is marked, so the ladder accepts it without judging");
		assertDoesNotThrow(() -> configuredManager.checkServerTrusted(new X509Certificate[]{changed}, "RSA"));
		assertSame(changed, configuredManager.getDeferredCertificate(null));
		CertificatePinMismatchException mismatch = configuredTrust.mismatch(changed);
		assertEquals(fingerprint, mismatch.getExpectedFingerprint());
		assertEquals(NetUtils.getFingerprint(changed), mismatch.getPresentedFingerprint());

		var sessionTrust = new CustomizableTrustManager.SessionTrust("origin.example:25565", null);
		sessionTrust.accept(accepted);
		var sessionManager = new CustomizableTrustManager(sessionTrust, null);
		assertDoesNotThrow(() -> sessionManager.checkServerTrusted(new X509Certificate[]{accepted}, "RSA"));
		assertDoesNotThrow(() -> sessionManager.checkServerTrusted(new X509Certificate[]{changed}, "RSA"));
		assertSame(changed, sessionManager.getDeferredCertificate(null));
		assertThrows(CertificatePinMismatchException.class, () -> sessionTrust.accept(changed));
		assertSame(changed, configuredManager.getDeferredCertificate(null));
	}

	@Test
	void theOriginCaStepAsksTheTypedNameOfTheLeaf() throws Exception {
		KeyPair caKeys = SHARED_CA_KEY_PAIR;
		X500Principal caName = new X500Principal("CN=Origin CA");
		X509Certificate ca = mint(caName, caKeys.getPublic(), caName, caKeys.getPrivate(), true, List.of());
		KeyPair leafKeys = SHARED_KEY_PAIR;
		X500Principal leafName = new X500Principal("CN=pack.example.com");
		X509Certificate covering = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.dNSName, "pack.example.com"}));
		X509Certificate wildcard = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.dNSName, "*.example.com"}));
		X509Certificate elsewhere = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.dNSName, "other.example.com"}));
		X509Certificate addressed = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.iPAddress, "127.0.0.1"}));
		X509Certificate loopback6 = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.iPAddress, "0:0:0:0:0:0:0:1"}));
		X509Certificate site6 = mint(
				leafName, leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.iPAddress, "2001:db8:0:0:0:0:0:1"}));

		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(covering, "pack.example.com"),
				"the exact origin name covers");
		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(wildcard, "a.example.com"),
				"a leftmost wildcard covers one label");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(wildcard, "a.b.example.com"),
				"a wildcard never covers two labels");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(wildcard, "example.com"),
				"a wildcard never covers the bare domain");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(elsewhere, "pack.example.com"),
				"another name does not cover");
		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(addressed, "127.0.0.1"),
				"an IP origin matches its iPAddress entry");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(addressed, "127.0.0.2"), "another address does not cover");
		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(loopback6, "::1"),
				"a typed IPv6 short form matches the SAN's uncompressed form");
		assertFalse(CandidateTrustValidation.leafCoversOrigin(loopback6, "::2"), "another IPv6 address does not cover");
		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(site6, "2001:db8::1"),
				"a compressed IPv6 origin matches the SAN's uncompressed form");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(site6, "2001:db8::2"), "another IPv6 prefix does not cover");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(addressed, "localhost"),
				"a hostname origin never matches an iPAddress entry");
		assertFalse(
				CandidateTrustValidation.leafCoversOrigin(addressed, "cafe"),
				"a hex-only hostname never parses as an address");
	}

	@Test
	void aCaChainDefersCleanlyAndASelfSignedOneCarriesItsFailure() throws Exception {
		KeyPair caKeys = SHARED_CA_KEY_PAIR;
		X500Principal caName = new X500Principal("CN=Origin CA");
		X509Certificate ca = mint(caName, caKeys.getPublic(), caName, caKeys.getPrivate(), true, List.of());
		KeyPair leafKeys = SHARED_KEY_PAIR;
		X509Certificate leaf = mint(
				new X500Principal("CN=pack.example.com"), leafKeys.getPublic(), caName, caKeys.getPrivate(), false,
				List.<Object[]>of(new Object[]{GeneralName.dNSName, "pack.example.com"}));
		KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
		store.load(null, null);
		store.setCertificateEntry("origin-ca", ca);
		var trust = new CustomizableTrustManager.SessionTrust("origin.example:25565", null);
		var manager = new CustomizableTrustManager(trust, null, store);
		manager.checkServerTrusted(new X509Certificate[]{leaf, ca}, "RSA");
		assertNull(manager.getDeferredFailure(null));
		assertSame(leaf, manager.getDeferredCertificate(null));
		X509Certificate selfSigned = NetUtils.selfSign(SHARED_KEY_PAIR);
		manager.checkServerTrusted(new X509Certificate[]{selfSigned}, "RSA");
		assertNotNull(manager.getDeferredFailure(null));
	}

	/** A minimal WebPKI stand-in: a self-styled CA, or a leaf it signs, with dNSName and iPAddress SAN entries. */
	static X509Certificate mint(
			X500Principal subject,
			PublicKey publicKey,
			X500Principal issuer,
			PrivateKey issuerKey,
			boolean certificateAuthority,
			List<Object[]> sans) throws Exception {
		Date from = new Date();
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				issuer, new BigInteger(159, new SecureRandom()), from, new Date(from.getTime() + 3600_000), subject,
				publicKey);
		if (certificateAuthority) builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
		if (!sans.isEmpty()) {
			GeneralName[] names = sans.stream()
					.map(entry -> new GeneralName((Integer) entry[0], (String) entry[1]))
					.toArray(GeneralName[]::new);
			builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
		}
		ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKey);
		try (InputStream input = new ByteArrayInputStream(builder.build(signer).getEncoded())) {
			return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
		}
	}

	@Test
	void deferredTrustSendsOnlyTheUnboundSignatureProbeAndReusesSocket(@TempDir Path directory) throws Exception {
		CompletableFuture<Boolean> decision = new CompletableFuture<>();
		CountDownLatch parked = new CountDownLatch(1);
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]))) {
			CompletableFuture<DownloadClient> clientFuture = parkOnTrustDecision(peer, decision, parked);
			assertTrue(parked.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			// The Verify step's one request: /head.sig on the unbound lane, never with the secret.
			assertEquals(List.of("/head.sig"), peer.requests);
			assertNull(peer.requestLog.get(0).authorization(), "the unbound lane must withhold the secret");
			assertFalse(clientFuture.isDone());
			decision.complete(true);
			try (DownloadClient client = clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("first"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(List.of("/head.sig", "/objects/hash"), peer.requests);
				assertEquals(
						"Bearer test-secret", peer.requestLog.get(1).authorization(),
						"the accepted leaf binds the same lane, so its next request carries the secret");
				assertEquals(1, peer.connections.get());
			}
		}
	}

	@Test
	void expiredSelfSignedCertificateCanStillBeAcceptedByThePlayer(@TempDir Path directory) throws Exception {
		KeyPair keyPair = SHARED_KEY_PAIR;
		X500Name name = new X500Name("CN=Expired AutoModpack Certificate");
		X509Certificate expired = issueCertificate(
				name, name, null, keyPair, keyPair, Instant.now().minusSeconds(7200), Instant.now().minusSeconds(3600));
		CompletableFuture<Boolean> decision = new CompletableFuture<>();
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]), keyPair, expired)) {
			CompletableFuture<DownloadClient> clientFuture = DownloadClient
					.createAsync(peer.connectionInfo(), null, ignored -> decision);
			decision.complete(true);
			try (DownloadClient client = clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("first"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
		}
	}

	@Test
	void aBootstrapProbePinsOnlyThisServersOwnCertificate() throws Exception {
		ConnectionJsons.ConnectionInfo info;
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]))) {
			info = peer.connectionInfo();
			assertEquals(
					peer.fingerprint(),
					BootstrapPin.probe(info.origin, info.endpoint, info.connectionMode, peer.fingerprint())
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)
							.fingerprint(),
					"the handshake proved the endpoint holds this server's key");
			// Any other unvouched certificate may be an on-path attacker's.
			ExecutionException refused = assertThrows(
					ExecutionException.class,
					() -> BootstrapPin.probe(info.origin, info.endpoint, info.connectionMode, "ab".repeat(32))
							.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertTrue(refused.getCause().getMessage().contains("Nothing vouches"), refused.getCause()::toString);
			assertTrue(
					peer.requests.isEmpty(),
					"a probe only needs the TLS leaf fingerprint and must not fetch /head.sig; saw " + peer.requests);
		}
		ExecutionException closed = assertThrows(
				ExecutionException.class,
				() -> BootstrapPin.probe(info.origin, info.endpoint, info.connectionMode, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
		assertFalse(closed.getCause().getMessage().contains("Nothing vouches"), closed.getCause()::toString);
	}

	@Test
	void aClosedTlsPeerRefusesAConnectionImmediately() throws Exception {
		int port;
		try (TlsPeer peer = new TlsPeer()) {
			port = peer.port();
		}
		try (Socket socket = new Socket()) {
			assertThrows(
					ConnectException.class, () -> socket.connect(new InetSocketAddress("127.0.0.1", port), 1000),
					"close() must release the listener before returning");
		}
	}

	@Test
	void aBootstrapProbeStopsAtItsDeadlineAndClosesTheHandshakeSocket() throws Exception {
		try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			CountDownLatch accepted = new CountDownLatch(1);
			CountDownLatch closed = new CountDownLatch(1);
			Thread server = new Thread(() -> {
				try (Socket socket = silent.accept()) {
					accepted.countDown();
					socket.setSoTimeout(5000);
					while (socket.getInputStream().read() != -1) {
						// Never answer the AMMH magic; the probe deadline must close the client side.
					}
				} catch (IOException ignored) {
					// The client's deadline closes the connection.
				} finally {
					closed.countDown();
				}
			});
			server.setDaemon(true);
			server.start();
			ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
					InetSocketAddress.createUnresolved("127.0.0.1", 25565),
					new InetSocketAddress(InetAddress.getLoopbackAddress(), silent.getLocalPort()),
					ModpackConnectionMode.MAGIC, null);
			long started = System.nanoTime();
			ExecutionException failure = assertThrows(
					ExecutionException.class,
					() -> BootstrapPin
							.probe(
									info.origin, info.endpoint, info.connectionMode, null,
									Deadline.after(Duration.ofMillis(500)))
							.get(2, TimeUnit.SECONDS));
			NetworkTimeoutException timeout = assertInstanceOf(
					NetworkTimeoutException.class, Throwables.unwrap(failure));
			assertTrue(
					timeout.phase() == NetworkTimeoutException.Phase.HANDSHAKE
							|| timeout.phase() == NetworkTimeoutException.Phase.PROBE_BACKSTOP
							|| timeout.phase() == NetworkTimeoutException.Phase.CONNECT,
					"the stalled magic handshake must end at its absolute deadline: " + timeout);
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000);
			assertTrue(accepted.await(2, TimeUnit.SECONDS), "the silent server accepted the transport");
			assertTrue(closed.await(2, TimeUnit.SECONDS), "the probe deadline must close the handshake socket");
		}
	}

	@Test
	void anInteractivePromptOwnsItsTimeBeyondThePreTrustDeadline(@TempDir Path directory) throws Exception {
		CountDownLatch prompted = new CountDownLatch(1);
		CompletableFuture<Boolean> decision = new CompletableFuture<>();
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]))) {
			CompletableFuture<DownloadClient> clientFuture = DownloadClient
					.createAsync(peer.connectionInfo(), "test-secret", ignored -> {
						prompted.countDown();
						return decision;
					}, null, Deadline.after(Duration.ofSeconds(2)));
			assertTrue(prompted.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertThrows(TimeoutException.class, () -> clientFuture.get(2300, TimeUnit.MILLISECONDS));
			assertFalse(clientFuture.isDone(), "the player prompt owns time beyond the pre-trust deadline");
			decision.complete(true);
			try (DownloadClient client = clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("first"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
			}
		}
	}

	@Test
	void aStalledHeadSignatureFailsAtTheControlDeadline() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch headRequested = new CountDownLatch(1);
		try (TlsPeer peer = new TlsPeer(request -> {
			if (request.path().equals("/head.sig")) {
				headRequested.countDown();
				try {
					release.await(5, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException(e);
				}
			}
			return TlsPeer.Response.ok(new byte[0]);
		})) {
			try {
				CompletableFuture<DownloadClient> clientFuture = DownloadClient.createAsync(
						peer.connectionInfo(), "test-secret", ignored -> CompletableFuture.completedFuture(true), null,
						Deadline.after(Duration.ofSeconds(1)));
				long started = System.nanoTime();
				ExecutionException failure = assertThrows(
						ExecutionException.class, () -> clientFuture.get(3, TimeUnit.SECONDS));
				NetworkTimeoutException timeout = assertInstanceOf(
						NetworkTimeoutException.class, Throwables.unwrap(failure));
				assertTrue(
						timeout.phase() == NetworkTimeoutException.Phase.HEAD_SIGNATURE
								|| timeout.phase() == NetworkTimeoutException.Phase.PRETRUST_OPEN,
						"a stalled /head.sig must fail on the control deadline: " + timeout);
				assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 3000);
				assertTrue(headRequested.await(2, TimeUnit.SECONDS), "the control request reached the peer");
			} finally {
				release.countDown();
			}
		}
	}

	@Test
	void rejectedDeferredTrustClosesWithoutReconnect() throws Exception {
		CompletableFuture<Boolean> decision = new CompletableFuture<>();
		CountDownLatch parked = new CountDownLatch(1);
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]))) {
			CompletableFuture<DownloadClient> clientFuture = parkOnTrustDecision(peer, decision, parked);
			assertTrue(parked.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertEquals(List.of("/head.sig"), peer.requests);
			assertNull(peer.requestLog.get(0).authorization());
			decision.complete(false);
			assertThrows(Exception.class, () -> clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
			assertEquals(1, peer.connections.get());
		}
	}

	@Test
	void trustWaitStaysSilentAndTheParkedLaneSurvivesConfiguration(@TempDir Path directory) throws Exception {
		CompletableFuture<Boolean> decision = new CompletableFuture<>();
		CountDownLatch parked = new CountDownLatch(1);
		try (TlsPeer peer = new TlsPeer(request -> TlsPeer.Response.ok(new byte[0]))) {
			CompletableFuture<DownloadClient> clientFuture = parkOnTrustDecision(peer, decision, parked);
			assertTrue(
					parked.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
					"the candidate must park on the player's decision");
			// The parked candidate asks only for the signed head, unbound: its certificate is the one still being judged.
			assertEquals(
					List.of("/head.sig"), peer.requests,
					"the parked candidate sends nothing but the unbound signature probe while the player decides");
			assertNull(peer.requestLog.get(0).authorization());
			assertFalse(clientFuture.isDone());
			decision.complete(true);
			try (DownloadClient client = clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("first"), -1L, null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(List.of("/head.sig", "/objects/hash"), peer.requests);
			}
			assertEquals(1, peer.connections.get(), "the live parked lane is handed over, not replaced");
		}
	}

	private static CompletableFuture<DownloadClient> parkOnTrustDecision(
			TlsPeer peer,
			CompletableFuture<Boolean> decision,
			CountDownLatch parked) {
		return DownloadClient.createAsync(peer.connectionInfo(), "test-secret", ignored -> {
			parked.countDown();
			return decision;
		});
	}

	@Test
	void abortTransfersFailsTheInFlightDownloadAndALaterDownloadReopensALane(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answerEmpty = true;
			peer.holdResponses();
			try (DownloadClient client = DownloadClient
					.createAsync(peer.pinnedConnectionInfo(), null, ignored -> CompletableFuture.completedFuture(false))
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				CompletableFuture<Path> first = client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("first"), -1L, null);
				peer.awaitRequests(1);
				int connectionsAtAbort = peer.connections.get();
				client.abortTransfers();
				assertThrows(Exception.class, () -> first.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertEquals(
						connectionsAtAbort, peer.connections.get(),
						"aborting a run must not open a replacement lane for it");
				CompletableFuture<Path> second = client.downloadSmallObject(
						"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("second"), -1L, null);
				peer.awaitRequests(2);
				peer.allowResponses(2);
				assertEquals(directory.resolve("second"), second.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS));
				assertTrue(
						peer.connections.get() > connectionsAtAbort,
						"a later download on the same client must open a fresh lane");
			}
		}
	}

	private record PoolCase(String name, int requests, int admitted, int lanes) {}

	static Stream<PoolCase> poolCases() {
		int takesPerLane = (int) (NetUtils.PIPELINE_WINDOW_BYTES / NetUtils.WIRE_CHUNK_BYTES);
		return Stream.of(
				new PoolCase("one lane window", takesPerLane - 1, takesPerLane - 1, 1),
				new PoolCase("the request past one window", takesPerLane + 1, takesPerLane + 1, 2),
				new PoolCase(
						"the pool cap", DownloadClient.LANES * takesPerLane + 1, DownloadClient.LANES * takesPerLane,
						DownloadClient.LANES));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("poolCases")
	void theLanePoolAdmitsAWindowPerLaneAndCapsAtFive(PoolCase pool, @TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			peer.answerEmpty = true;
			peer.holdResponses();
			try (DownloadClient client = DownloadClient
					.createAsync(peer.pinnedConnectionInfo(), null, ignored -> CompletableFuture.completedFuture(false))
					.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				List<CompletableFuture<Path>> downloads = new ArrayList<>();
				for (int i = 0; i < pool.requests(); i++) {
					downloads.add(
							client.downloadSmallObject(
									"hash".getBytes(StandardCharsets.UTF_8), directory.resolve("download-" + i), -1L,
									null));
				}
				peer.awaitRequests(pool.admitted());
				assertEquals(
						pool.lanes(), peer.connections.get(),
						pool.name() + ": the in-flight requests open exactly this many lanes");
				peer.allowResponses(pool.requests());
				CompletableFuture.allOf(downloads.toArray(CompletableFuture[]::new))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(pool.lanes(), peer.connections.get());
			}
		}
	}

	@Test
	void aWedgedPeerParksOnlyItsOwnLaneAndItsTakesRecoverOntoFreshLanes(@TempDir Path directory) throws Exception {
		int requestsPerLane = (int) (NetUtils.PIPELINE_WINDOW_BYTES / NetUtils.WIRE_CHUNK_BYTES);
		int documents = DownloadClient.LANES * requestsPerLane;
		int keyBytes = 256 * 1024;
		assertTimeoutPreemptively(Duration.ofSeconds(240), () -> {
			try (TlsPeer peer = new TlsPeer()) {
				peer.wedgeAfterFirstConnection();
				peer.holdResponses();
				StringBuilder key = new StringBuilder(keyBytes);
				for (int i = 0; i < keyBytes - 8; i++) key.append((char) ('a' + (i % 26)));
				String keyBase = key.toString();
				List<String> keys = new ArrayList<>();
				List<byte[]> bodies = new ArrayList<>();
				for (int i = 0; i < documents; i++) {
					byte[] body = ("document-" + i).getBytes(StandardCharsets.UTF_8);
					String documentKey = keyBase + String.format(Locale.ROOT, "%08x", i);
					peer.store().put(documentKey, body);
					keys.add(documentKey);
					bodies.add(body);
				}
				List<CompletableFuture<DocumentFetch>> downloads = new ArrayList<>();
				try (DownloadClient client = DownloadClient
						.createAsync(
								peer.pinnedConnectionInfo(), null, ignored -> CompletableFuture.completedFuture(false))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
					for (int i = 0; i < documents; i++) {
						downloads.add(
								client.downloadDocument(
										keys.get(i).getBytes(StandardCharsets.UTF_8),
										directory.resolve("document-" + i), null, (IntConsumer) null));
					}
					peer.awaitAccepted(DownloadClient.LANES);
					peer.awaitRequests(requestsPerLane);
					assertEquals(
							DownloadClient.LANES, peer.connections.get(),
							"one lane opens per sixteen unsettled documents, up to the pool cap");
					peer.openResponses();
					long deadline = System.currentTimeMillis() + 60_000;
					while (settled(downloads) < requestsPerLane && System.currentTimeMillis() < deadline) {
						Thread.sleep(20);
					}
					assertEquals(
							requestsPerLane, settled(downloads),
							"exactly the served lane's window completes while the wedges hold");
					peer.killWedges();
					long drained = System.currentTimeMillis() + 30_000;
					while (downloads.stream().anyMatch(future -> !future.isDone())
							&& System.currentTimeMillis() < drained) {
						Thread.sleep(20);
					}
					for (int i = 0; i < documents; i++) {
						if (downloads.get(i).isCompletedExceptionally()) {
							final int index = i;
							downloads.set(
									i,
									client.downloadDocument(
											keys.get(index).getBytes(StandardCharsets.UTF_8),
											directory.resolve("document-" + index), null, (IntConsumer) null));
						}
					}
					CompletableFuture.allOf(downloads.toArray(CompletableFuture[]::new)).get(120, TimeUnit.SECONDS);
				}
				for (int i = 0; i < documents; i++) {
					assertArrayEquals(bodies.get(i), Files.readAllBytes(directory.resolve("document-" + i)));
				}
			}
		});
	}

	private static long settled(List<? extends CompletableFuture<?>> futures) {
		return futures.stream().filter(future -> future.isDone() && !future.isCompletedExceptionally()).count();
	}

	@Test
	void deferredStateIsKeyedPerSocketNotPerManager() throws Exception {
		try (TlsPeer serverA = new TlsPeer(); TlsPeer serverB = new TlsPeer()) {
			var sessionTrustA = new CustomizableTrustManager.SessionTrust("127.0.0.1", null);
			var sessionTrustB = new CustomizableTrustManager.SessionTrust("127.0.0.1", null);
			var manager = new CustomizableTrustManager(sessionTrustA, null);
			SSLContext context = CandidateTrustValidation.newSslContext(manager);
			try (SSLSocket socketA = handshake(serverA, context); SSLSocket socketB = handshake(serverB, context)) {
				assertEquals(
						serverA.fingerprint(), NetUtils.getFingerprint(manager.getDeferredCertificate(socketA)),
						"the first candidate deferred its own certificate");
				assertEquals(
						serverB.fingerprint(), NetUtils.getFingerprint(manager.getDeferredCertificate(socketB)),
						"the second candidate deferred its own certificate");
				assertNotEquals(
						serverA.fingerprint(), serverB.fingerprint(),
						"the two servers present independent certificates");
				assertEquals(
						CandidateTrustValidation.Verdict.PLAYER,
						validate(
								new CandidateTrustValidation.Candidate(
										socketA, manager, sessionTrustA, "127.0.0.1", "127.0.0.1", true)),
						"the ladder judged the first socket's certificate");
				assertNull(manager.getDeferredCertificate(socketA), "a judged candidate's deferral is spent");
				assertEquals(
						serverB.fingerprint(), NetUtils.getFingerprint(manager.getDeferredCertificate(socketB)),
						"the first validation left the second deferral untouched");
				assertEquals(
						CandidateTrustValidation.Verdict.PLAYER,
						validate(
								new CandidateTrustValidation.Candidate(
										socketB, manager, sessionTrustB, "127.0.0.1", "127.0.0.1", true)),
						"the ladder judged the second socket's certificate");
				assertNull(manager.getDeferredCertificate(socketB));
			}
		}
	}

	@Test
	void theSecondLaneNeverRetriggersTheTrustCallback(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] object = "a-resumption-object".getBytes(StandardCharsets.UTF_8);
			String sha1 = HashUtils.sha1(object);
			peer.store().put(sha1, object);
			List<X509Certificate> deferred = new CopyOnWriteArrayList<>();
			try (DownloadClient client = DownloadClient.createAsync(peer.connectionInfo(), "test-secret", verify -> {
				deferred.add(verify.certificate());
				return CompletableFuture.completedFuture(true);
			}).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				int takesPerLane = (int) (NetUtils.PIPELINE_WINDOW_BYTES / NetUtils.WIRE_CHUNK_BYTES);
				peer.expectPipeline(takesPerLane + 1);
				List<CompletableFuture<Path>> downloads = new ArrayList<>();
				for (int i = 0; i < takesPerLane + 1; i++) {
					downloads.add(
							client.downloadSmallObject(
									sha1.getBytes(StandardCharsets.UTF_8), directory.resolve("download-" + i), -1L,
									null));
				}
				CompletableFuture.allOf(downloads.toArray(CompletableFuture[]::new))
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				for (CompletableFuture<Path> download : downloads) {
					assertArrayEquals(object, Files.readAllBytes(download.getNow(null)));
				}
				assertEquals(2, peer.connections.get(), "the request past one lane's window opened the second lane");
			}
			assertEquals(
					1, deferred.size(),
					() -> "the trust ladder defers exactly once per client, saw " + deferred.size());
		}
	}

	@Test
	void aLaneWithoutADeferralFailsClosedWhileTheFirstContactIsStillBeingJudged() throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			var sessionTrust = new CustomizableTrustManager.SessionTrust("127.0.0.1", null);
			var manager = new CustomizableTrustManager(sessionTrust, null);
			SSLContext context = CandidateTrustValidation.newSslContext(manager);
			try (SSLSocket socketA = handshake(peer, context)) {
				assertNotNull(manager.getDeferredCertificate(socketA), "lane one deferred");
				CompletableFuture<CandidateTrustValidation.Verdict> judgedA = CandidateTrustValidation.validate(
						new CandidateTrustValidation.Candidate(
								socketA, manager, sessionTrust, "127.0.0.1", "127.0.0.1", true));
				assertEquals(
						CandidateTrustValidation.Verdict.PLAYER, judgedA.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
						"the first contact reaches the player");
				var shadowManager = new CustomizableTrustManager(sessionTrust, null);
				SSLContext shadowContext = CandidateTrustValidation.newSslContext(shadowManager);
				try (SSLSocket socketB = handshake(peer, shadowContext)) {
					assertNotNull(
							shadowManager.getDeferredCertificate(socketB),
							"the shadow manager caught lane two's deferral");
					assertNull(
							manager.getDeferredCertificate(socketB),
							"to the client's manager, lane two arrives with no deferral: the resumed session's shape");
					CompletableFuture<CandidateTrustValidation.Verdict> judgedB = CandidateTrustValidation.validate(
							new CandidateTrustValidation.Candidate(
									socketB, manager, sessionTrust, "127.0.0.1", "127.0.0.1", true));
					assertThrows(
							ExecutionException.class, judgedB::get,
							"the deferral-less lane fails closed while the first contact is unjudged, never reaching the player");
				}
			}
		}
	}

	@Test
	void aPinnedOriginFailsItsChangedLeafWithoutAnyRecovery() throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			String decoy = "5f1b1c268e8e4a1ea2a6d0e0cb4d2c9f0f0c0b3d5a7e9c1f3b5d7e9c1f3b5d7e";
			var sessionTrust = new CustomizableTrustManager.SessionTrust("127.0.0.1", decoy);
			var manager = new CustomizableTrustManager(sessionTrust, null);
			SSLContext context = CandidateTrustValidation.newSslContext(manager);
			try (SSLSocket socket = handshake(peer, context)) {
				CompletableFuture<CandidateTrustValidation.Verdict> judged = CandidateTrustValidation.validate(
						new CandidateTrustValidation.Candidate(
								socket, manager, sessionTrust, "127.0.0.1", "127.0.0.1", true));
				var failure = assertThrows(
						ExecutionException.class, judged::get, "the changed leaf fails the pinned origin");
				assertTrue(
						failure.getCause() instanceof CertificatePinMismatchException,
						"the failure is the pin mismatch, not a prompt: " + failure.getCause());
				assertNull(manager.getDeferredCertificate(socket), "the deferral is spent by the verdict");
			}
		}
	}

	@Test
	void aLaneReapedWhileThePlayerDecidedIsReplacedAfterAcceptance(@TempDir Path directory) throws Exception {
		try (TlsPeer peer = new TlsPeer()) {
			byte[] head = "reaped-lane-head-document".getBytes(StandardCharsets.UTF_8);
			peer.store().put("head", head);
			CountDownLatch parked = new CountDownLatch(1);
			CompletableFuture<Boolean> trust = new CompletableFuture<>();
			CompletableFuture<DownloadClient> clientFuture = DownloadClient
					.createAsync(peer.connectionInfo(), "test-secret", ignored -> {
						parked.countDown();
						return trust;
					});
			assertTrue(
					parked.await(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS),
					"the candidate must park on the player's decision");
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TlsPeer.AWAIT_SECONDS);
			while (peer.connections.get() < 1 && System.nanoTime() < deadline) Thread.sleep(10);
			assertEquals(1, peer.connections.get(), "exactly the parked lane exists so far");
			peer.closeOpenConnections();
			trust.complete(true);
			try (DownloadClient client = clientFuture.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS)) {
				var fetch = client.downloadDocument(
						"head".getBytes(StandardCharsets.UTF_8), directory.resolve("head"), null, (IntConsumer) null)
						.get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
				assertEquals(directory.resolve("head"), fetch.path());
				assertArrayEquals(head, Files.readAllBytes(fetch.path()));
			}
			assertEquals(
					2, peer.connections.get(), "the acceptance reopened exactly one lane in place of the reaped one");
		}
	}

	private static CandidateTrustValidation.Verdict validate(CandidateTrustValidation.Candidate candidate)
			throws Exception {
		return CandidateTrustValidation.validate(candidate).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
	}

	/** One MAGIC-mode TLS candidate handshaked through the given shared context; the self-signed answer defers into the manager under this socket. */
	private static SSLSocket handshake(TlsPeer peer, SSLContext context) throws Exception {
		String hostHeader = "127.0.0.1:" + peer.port();
		Socket plain = new Socket(InetAddress.getLoopbackAddress(), peer.port());
		plain.setSoTimeout(NetworkTimings.NETWORK_TIMEOUT_MILLIS);
		var out = new DataOutputStream(new BufferedOutputStream(plain.getOutputStream()));
		var in = new DataInputStream(new BufferedInputStream(plain.getInputStream()));
		byte[] hostBytes = hostHeader.getBytes(StandardCharsets.UTF_8);
		out.writeInt(NetUtils.MAGIC_AMMH);
		out.writeShort(hostBytes.length);
		out.write(hostBytes);
		out.flush();
		if (in.readInt() != NetUtils.MAGIC_AMOK) throw new IOException("Invalid response from server");
		SSLSocket tls = CandidateTrustValidation.wrapWithTls(plain, context, "127.0.0.1", peer.port());
		tls.setSoTimeout(0);
		return tls;
	}

	private static X509Certificate issueCertificate(
			X500Name issuer,
			X500Name subject,
			String dnsName,
			KeyPair subjectKeyPair,
			KeyPair signingKeyPair,
			Instant notBefore,
			Instant notAfter) throws Exception {
		var builder = new JcaX509v3CertificateBuilder(
				issuer, BigInteger.ONE, Date.from(notBefore), Date.from(notAfter), subject, subjectKeyPair.getPublic());
		if (dnsName != null) {
			builder.addExtension(
					Extension.subjectAlternativeName, false,
					new GeneralNames(new GeneralName(GeneralName.dNSName, dnsName)));
		}
		var signer = new JcaContentSignerBuilder("SHA256withECDSA").build(signingKeyPair.getPrivate());
		return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
	}
}
