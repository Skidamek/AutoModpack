package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.HolepunchFailure;
import pl.skidam.mcholepunch.HolepunchRoute;

/** The holepunch socket and bridge, certificate files, fingerprints, DER, the status ping, and route identity. */
class TransportTest {

	@Test
	void timesOutReadsUsingSocketTimeout() throws Exception {
		try (HolepunchSocket socket = socket(new StubConnection())) {
			socket.setSoTimeout(10);
			assertThrows(SocketTimeoutException.class, socket.getInputStream()::read);
		}
	}

	@Test
	void drainsQueuedBytesBeforeRemoteEof() throws Exception {
		HolepunchSocket socket = socket(new StubConnection());
		socket.handler().onRead(ByteBuffer.wrap(new byte[]{1, 2, 3}));
		socket.handler().onClosed(new HolepunchFailure(HolepunchFailure.Kind.CLOSED, "done", null));
		assertArrayEquals(new byte[]{1, 2, 3}, socket.getInputStream().readNBytes(3));
		assertEquals(-1, socket.getInputStream().read());
		assertTrue(socket.isClosed());
	}

	@Test
	void closeWakesBlockedRead() throws Exception {
		HolepunchSocket socket = socket(new StubConnection());
		InputStream input = socket.getInputStream();
		CompletableFuture<Integer> read = CompletableFuture.supplyAsync(() -> {
			try {
				return input.read();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		});
		assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
			socket.close();
			assertEquals(-1, read.join());
		});
		assertTrue(socket.isConnected());
	}

	@Test
	void pausesReadsWhenInboundQueueHitsTripwire() throws Exception {
		StubConnection connection = new StubConnection();
		try (HolepunchSocket socket = socket(connection)) {
			socket.handler().onRead(ByteBuffer.wrap(new byte[HolepunchSocket.MAX_QUEUED_READ_BYTES]));
			assertEquals(1, connection.pauses.get());
			assertEquals(0, connection.resumes.get());
			assertEquals(
					HolepunchSocket.MAX_QUEUED_READ_BYTES,
					socket.getInputStream().readNBytes(HolepunchSocket.MAX_QUEUED_READ_BYTES).length);
			assertEquals(1, connection.resumes.get());
		}
	}

	@Test
	void camouflagedReadsSurviveArbitraryChunkingAndHeaderSplits() throws Exception {
		byte[] secret = new byte[16];
		TlsRecordCamouflage.Pair serverSide = TlsRecordCamouflage.create(secret, false);
		byte[] first = tlsRecord(16000);
		byte[] second = tlsRecord(16000);
		byte[] third = tlsRecord(16000);
		byte[] fourth = tlsRecord(500);
		byte[] wire = concat(
				camouflage(serverSide.outbound(), first), camouflage(serverSide.outbound(), second),
				camouflage(serverSide.outbound(), third), camouflage(serverSide.outbound(), fourth));
		byte[] expected = concat(first, second, third, fourth);
		assertEquals(expected.length, wire.length, "header-masked stream must add zero framing bytes");
		assertFalse(
				Arrays.equals(Arrays.copyOfRange(wire, 0, 5), Arrays.copyOfRange(wire, first.length, first.length + 5)),
				"identical TLS headers must mask differently across consecutive records");
		try (HolepunchSocket socket = socket(new StubConnection())) {
			socket.enableTlsTrafficCamouflage(true);
			int headerCut = 2;
			int tailCut = wire.length - 3;
			socket.handler().onRawRead(ByteBuffer.wrap(wire, 0, headerCut));
			socket.handler().onRawRead(ByteBuffer.wrap(wire, headerCut, tailCut - headerCut));
			socket.handler().onRawRead(ByteBuffer.wrap(wire, tailCut, wire.length - tailCut));
			assertArrayEquals(expected, socket.getInputStream().readNBytes(expected.length));
		}
	}

	@Test
	void camouflagedMalformedHeaderClosesTheSocket() throws Exception {
		byte[] wrongSecret = new byte[16];
		wrongSecret[0] = 1;
		TlsRecordCamouflage.Pair wrongSender = TlsRecordCamouflage.create(wrongSecret, false);
		byte[] malformed = camouflage(wrongSender.outbound(), tlsRecord(64));
		try (HolepunchSocket socket = socket(new StubConnection())) {
			socket.enableTlsTrafficCamouflage(true);
			assertThrows(IllegalStateException.class, () -> socket.handler().onRawRead(ByteBuffer.wrap(malformed)));
			assertTrue(socket.isClosed());
		}
	}

	@Test
	void copiesCallbackScopedReadBuffersBeforeReturning() throws Exception {
		try (HolepunchSocket socket = socket(new StubConnection())) {
			byte[] backing = {1, 2, 3, 4};
			socket.handler().onRead(ByteBuffer.wrap(backing).asReadOnlyBuffer());
			backing[0] = 99;
			backing[1] = 98;
			byte[] rawBacking = {5, 6, 7, 8};
			socket.handler().onRawRead(ByteBuffer.wrap(rawBacking).asReadOnlyBuffer());
			rawBacking[0] = 88;
			rawBacking[1] = 87;
			assertArrayEquals(new byte[]{1, 2, 3, 4, 5, 6, 7, 8}, socket.getInputStream().readNBytes(8));
		}
	}

	@Test
	void onOpenBindsConnectionAndClosesLateConnectionIfSocketAlreadyClosed() {
		StubConnection live = new StubConnection();
		try (HolepunchSocket socket = new HolepunchSocket()) {
			socket.handler().onOpen(live);
			assertTrue(socket.isConnected());
			assertEquals(0, live.closes.get());
		}
		assertEquals(1, live.closes.get());
		StubConnection late = new StubConnection();
		HolepunchSocket closedSocket = new HolepunchSocket();
		closedSocket.close();
		closedSocket.handler().onOpen(late);
		assertEquals(1, late.closes.get());
	}

	@Test
	void camouflageHandlersPassThroughBeforeTheHandoffAndRoundTripAfterIt() throws Exception {
		FakeConnection connection = new FakeConnection();
		TlsRecordCamouflage.Pair serverCamouflage = TlsRecordCamouflage.create(connection.transportSecret(), false);
		EmbeddedChannel channel = new EmbeddedChannel();
		channel.pipeline()
				.addLast(
						"holepunch-camouflage",
						new ServerHolepunchBridge.CamouflageHandler(connection, serverCamouflage));
		byte[] record = tlsRecord(64);
		TlsRecordCamouflage.Pair client = TlsRecordCamouflage.create(connection.transportSecret(), true);
		channel.writeOutbound(Unpooled.wrappedBuffer(record));
		assertArrayEquals(record, readBytes(channel.readOutbound()));
		connection.activateRaw();
		channel.writeOutbound(Unpooled.wrappedBuffer(record));
		ByteBuffer framed = ByteBuffer.wrap(readBytes(channel.readOutbound()));
		assertEquals(record.length, framed.remaining());
		ByteBuffer decoded = ByteBuffer.allocate(record.length);
		client.inbound().transform(framed, decoded, false);
		decoded.flip();
		byte[] roundTripped = new byte[decoded.remaining()];
		decoded.get(roundTripped);
		assertArrayEquals(record, roundTripped);
		ByteBuffer encodedByClient = ByteBuffer.allocate(record.length);
		client.outbound().transform(ByteBuffer.wrap(record), encodedByClient, true);
		encodedByClient.flip();
		byte[] camouflaged = new byte[encodedByClient.remaining()];
		encodedByClient.get(camouflaged);
		channel.writeInbound(Unpooled.wrappedBuffer(camouflaged, 0, 3));
		channel.writeInbound(Unpooled.wrappedBuffer(camouflaged, 3, camouflaged.length - 3));
		assertArrayEquals(record, readBytes(channel.readInbound()));
		channel.finishAndReleaseAll();
	}

	@Test
	void holepunchMarkerIsPinnedForProxies() {
		assertEquals(
				"3bffee6de5610acd1036", ServerHolepunchBridge.marker().hex(),
				"the Velocity plugin routes logins sealed under this exact marker");
	}

	@Test
	void fingerprintsShortenAndNormalizeSeparatorsAndCase() {
		String fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
		String shortened = NetUtils.shortenFingerprint(fingerprint, 16);
		assertEquals("0123456789abcdef...0123456789abcdef", shortened);
		assertFalse(shortened.contains(fingerprint));
		assertEquals("short fingerprint", NetUtils.shortenFingerprint("short fingerprint", 16));
		String upper = fingerprint.toUpperCase(Locale.ROOT);
		String colonSeparated = "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef";
		String spacedAndHyphenated = " 0123-4567 89ab-cdef 0123-4567 89ab-cdef\n0123-4567 89ab-cdef 0123-4567 89ab-cdef ";
		assertTrue(NetUtils.matchesFingerprint(fingerprint, fingerprint));
		assertTrue(NetUtils.matchesFingerprint(upper, fingerprint));
		assertTrue(NetUtils.matchesFingerprint(colonSeparated, fingerprint));
		assertTrue(NetUtils.matchesFingerprint(spacedAndHyphenated, upper));
		assertFalse(NetUtils.matchesFingerprint(fingerprint.substring(0, 63), fingerprint));
		assertFalse(NetUtils.matchesFingerprint(fingerprint + "0", fingerprint));
		assertFalse(NetUtils.matchesFingerprint(null, fingerprint));
		assertFalse(NetUtils.matchesFingerprint(fingerprint, null));
		assertFalse(NetUtils.matchesFingerprint("z".repeat(64), "z".repeat(64)));
	}

	@Test
	void privateKeyIsOwnerOnlyOnPosix(@TempDir Path directory) throws Exception {
		Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		Path keyPath = directory.resolve("private-key.pem");
		NetUtils.savePrivateKey(NetUtils.generateKeyPair().getPrivate(), keyPath);
		assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyPath));
	}

	@Test
	void privateKeyIsOwnerOnlyOnAcl(@TempDir Path directory) throws Exception {
		Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("acl"));
		Path keyPath = directory.resolve("private-key.pem");
		NetUtils.savePrivateKey(NetUtils.generateKeyPair().getPrivate(), keyPath);
		AclFileAttributeView view = Files.getFileAttributeView(keyPath, AclFileAttributeView.class);
		Assumptions.assumeTrue(view != null);
		UserPrincipal owner = Files.getOwner(keyPath);
		for (AclEntry entry : view.getAcl()) {
			if (entry.type() == AclEntryType.ALLOW) assertEquals(owner, entry.principal(), entry::toString);
		}
		assertTrue(
				view.getAcl()
						.stream()
						.anyMatch(entry -> entry.type() == AclEntryType.ALLOW && owner.equals(entry.principal())));
	}

	@Test
	void createsJdkCompatibleSelfSignedCertificateWithoutInstallingProvider(@TempDir Path directory) throws Exception {
		Provider providerBefore = Security.getProvider("BC");
		var keyPair = NetUtils.generateKeyPair();
		X509Certificate certificate = NetUtils.selfSign(keyPair);
		assertEquals(certificate.getSubjectX500Principal(), certificate.getIssuerX500Principal());
		assertEquals(keyPair.getPublic(), certificate.getPublicKey());
		assertEquals("SHA384withECDSA", certificate.getSigAlgName());
		assertEquals(384, ((ECPublicKey) certificate.getPublicKey()).getParams().getCurve().getField().getFieldSize());
		assertDoesNotThrow(() -> certificate.checkValidity());
		assertDoesNotThrow(() -> certificate.verify(keyPair.getPublic()));
		assertSame(providerBefore, Security.getProvider("BC"));
		Path certificatePath = directory.resolve("certificate.pem");
		NetUtils.saveCertificate(certificate, certificatePath);
		assertEquals(
				NetUtils.getFingerprint(certificate),
				NetUtils.getFingerprint(NetUtils.loadCertificate(certificatePath)));
	}

	@Test
	void ensureSelfSignedTlsPairWritesAMatchingPairAndLeavesItAlone(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertTrue(Files.isRegularFile(certFile));
		assertTrue(Files.isRegularFile(keyFile));
		NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), NetUtils.loadCertificate(certFile));
		String fingerprint = NetUtils.getFingerprint(NetUtils.loadCertificate(certFile));
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertEquals(fingerprint, NetUtils.getFingerprint(NetUtils.loadCertificate(certFile)));
	}

	@Test
	void ensureSelfSignedTlsPairKeepsAnExistingKey(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		// Every server up to rc.8 generated an RSA-2048 key.
		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		NetUtils.savePrivateKey(generator.generateKeyPair().getPrivate(), keyFile);
		byte[] existingKey = Files.readAllBytes(keyFile);
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertArrayEquals(existingKey, Files.readAllBytes(keyFile));
		NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), NetUtils.loadCertificate(certFile));
	}

	@Test
	void ensureSelfSignedTlsPairSignsACertificateWithAnExistingEcKey(@TempDir Path directory) throws Exception {
		String[][] curves = {{"secp256r1", "SHA256withECDSA"}, {"secp384r1", "SHA384withECDSA"},
				{"secp521r1", "SHA512withECDSA"},};
		for (String[] entry : curves) {
			String curve = entry[0];
			String expectedAlg = entry[1];
			Path subdir = Files.createDirectory(directory.resolve(curve));
			Path certFile = subdir.resolve("certificate.crt");
			Path keyFile = subdir.resolve("private-key.pem");
			KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
			generator.initialize(new ECGenParameterSpec(curve));
			KeyPair ecPair = generator.generateKeyPair();
			NetUtils.savePrivateKey(ecPair.getPrivate(), keyFile);
			NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
			X509Certificate certificate = NetUtils.loadCertificate(certFile);
			assertEquals(ecPair.getPublic(), certificate.getPublicKey(), curve);
			assertEquals(expectedAlg, certificate.getSigAlgName(), curve);
			NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), certificate);
		}
	}

	@Test
	void ensureSelfSignedTlsPairRefusesUnreadableKeysAndCertificatesWithoutKeys(@TempDir Path directory)
			throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		Files.writeString(keyFile, "not a key");
		assertThrows(IllegalStateException.class, () -> NetUtils.ensureSelfSignedTlsPair(certFile, keyFile));
		assertEquals("not a key", Files.readString(keyFile));
		assertFalse(Files.exists(certFile));
		Files.delete(keyFile);
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		String fingerprint = NetUtils.getFingerprint(NetUtils.loadCertificate(certFile));
		Files.delete(keyFile);
		IllegalStateException failure = assertThrows(
				IllegalStateException.class, () -> NetUtils.ensureSelfSignedTlsPair(certFile, keyFile));
		assertTrue(failure.getMessage().contains("without a private key"));
		assertFalse(Files.exists(keyFile));
		assertEquals(fingerprint, NetUtils.getFingerprint(NetUtils.loadCertificate(certFile)));
	}

	@Test
	void oidWritesTheDottedFormTheStandardsName() {
		assertArrayEquals(
				new byte[]{0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B},
				Der.oid("1.2.840.113549.1.1.11"), "id-sha256WithRSAEncryption");
		assertArrayEquals(
				new byte[]{0x06, 0x08, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x04, 0x03, 0x02},
				Der.oid("1.2.840.10045.4.3.2"), "ecdsa-with-SHA256");
		assertArrayEquals(new byte[]{0x06, 0x03, (byte) 0x82, 0x18, 0x03}, Der.oid("2.200.3"));
		assertThrows(IllegalArgumentException.class, () -> Der.oid("1.40.1"));
	}

	@ParameterizedTest(name = "protocol {0} unresolved={1}")
	@CsvSource({"763,true", "763,false", "-1,true"})
	void statusPingReadsOnlyPositiveProtocolVersions(int protocol, boolean unresolved) throws Exception {
		String json = "{\"version\":{\"name\":\"1.20.1\",\"protocol\":" + protocol + "}}";
		try (ServerSocket server = new ServerSocket(0)) {
			Thread responder = new Thread(() -> {
				try (Socket client = server.accept()) {
					DataInputStream in = new DataInputStream(client.getInputStream());
					int handshakeLen = StatusPinger.readVarInt(in);
					in.readNBytes(handshakeLen);
					int reqLen = StatusPinger.readVarInt(in);
					in.readNBytes(reqLen);
					byte[] jsonBytes = json.getBytes(StandardCharsets.UTF_8);
					ByteArrayOutputStream payload = new ByteArrayOutputStream();
					StatusPinger.writeVarInt(payload, 0);
					StatusPinger.writeVarInt(payload, jsonBytes.length);
					payload.write(jsonBytes);
					byte[] body = payload.toByteArray();
					ByteArrayOutputStream framed = new ByteArrayOutputStream();
					StatusPinger.writeVarInt(framed, body.length);
					framed.write(body);
					DataOutputStream out = new DataOutputStream(client.getOutputStream());
					out.write(framed.toByteArray());
					out.flush();
				} catch (Exception ignored) {
					// The client may hang up before the reply lands; the test asserts on the client side.
				}
			});
			responder.start();
			InetSocketAddress target = unresolved ? AddressHelpers.format("127.0.0.1", server.getLocalPort())
					: new InetSocketAddress("127.0.0.1", server.getLocalPort());
			OptionalInt result = StatusPinger.fetchProtocolVersion(target, 767);
			responder.join(3000);
			if (protocol > 0) assertEquals(OptionalInt.of(protocol), result);
			else assertTrue(result.isEmpty());
		}
	}

	@Test
	void directRouteKeepsIdentityAndResolvesTheTransportAddress() throws Exception {
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(
				AddressHelpers.parseOrigin("play.example.com:25565"), AddressHelpers.parseEndpoint("127.0.0.1:25567"),
				ModpackConnectionMode.MAGIC, null);
		HolepunchRoute route = LaneConnector
				.resolveRouteAsync(connection, Deadline.after(NetworkTimings.DIRECT_DNS_TIMEOUT))
				.get(5, TimeUnit.SECONDS);
		assertEquals("127.0.0.1", route.handshakeHost());
		assertEquals(25567, route.handshakePort());
		assertEquals(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 25567), route.transportAddress());
	}

	@Test
	void directDnsFailsAtItsDeadlineWithoutResolving() throws Exception {
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("127.0.0.1", 25565),
				InetSocketAddress.createUnresolved("example.invalid", 25565), ModpackConnectionMode.MAGIC, null);
		ExecutionException failure = assertThrows(
				ExecutionException.class,
				() -> LaneConnector.resolveRouteAsync(info, Deadline.after(Duration.ZERO)).get(1, TimeUnit.SECONDS));
		NetworkTimeoutException timeout = assertInstanceOf(NetworkTimeoutException.class, Throwables.unwrap(failure));
		assertEquals(NetworkTimeoutException.Phase.DNS, timeout.phase());
	}

	@Test
	void holepunchRouteKeepsIdentityAndTransportSeparate() throws Exception {
		HolepunchRoute route = HolepunchRoute
				.at("play.example.com", 25565, new InetSocketAddress(InetAddress.getByName("203.0.113.8"), 25565));
		assertEquals("play.example.com", route.handshakeHost());
		assertEquals(25565, route.handshakePort());
		assertEquals("203.0.113.8", route.transportAddress().getAddress().getHostAddress());
	}

	private static HolepunchSocket socket(StubConnection connection) {
		HolepunchSocket socket = new HolepunchSocket();
		socket.setConnection(connection);
		return socket;
	}

	private static byte[] tlsRecord(int payloadLength) {
		byte[] record = new byte[5 + payloadLength];
		record[0] = 23;
		record[1] = 0x03;
		record[2] = 0x03;
		record[3] = (byte) (payloadLength >>> 8);
		record[4] = (byte) payloadLength;
		for (int index = 5; index < record.length; index++) record[index] = (byte) index;
		return record;
	}

	private static byte[] camouflage(TlsRecordCamouflage camouflage, byte[] record) throws Exception {
		ByteBuffer output = ByteBuffer.allocate(record.length);
		camouflage.transform(ByteBuffer.wrap(record), output, true);
		output.flip();
		byte[] frame = new byte[output.remaining()];
		output.get(frame);
		return frame;
	}

	private static byte[] concat(byte[]... arrays) {
		int total = 0;
		for (byte[] array : arrays) total += array.length;
		byte[] result = new byte[total];
		int offset = 0;
		for (byte[] array : arrays) {
			System.arraycopy(array, 0, result, offset, array.length);
			offset += array.length;
		}
		return result;
	}

	private static byte[] readBytes(ByteBuf buffer) {
		try {
			byte[] bytes = new byte[buffer.readableBytes()];
			buffer.readBytes(bytes);
			return bytes;
		} finally {
			buffer.release();
		}
	}

	private static final class StubConnection implements HolepunchConnection {
		private final AtomicInteger pauses = new AtomicInteger();
		private final AtomicInteger resumes = new AtomicInteger();
		private final AtomicInteger closes = new AtomicInteger();

		@Override
		public CompletionStage<Void> write(ByteBuffer data) {
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public boolean isRaw() {
			return false;
		}

		@Override
		public byte[] transportSecret() {
			return new byte[16];
		}

		@Override
		public CompletionStage<Void> commitTransportUpgrade() {
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public void pauseReads() {
			pauses.incrementAndGet();
		}

		@Override
		public void resumeReads() {
			resumes.incrementAndGet();
		}

		@Override
		public void close() {
			closes.incrementAndGet();
		}
	}

	private static final class FakeConnection implements HolepunchConnection {
		private final byte[] secret = new byte[16];
		private boolean raw;

		FakeConnection() {
			ThreadLocalRandom.current().nextBytes(secret);
		}

		void activateRaw() {
			raw = true;
		}

		@Override
		public CompletionStage<Void> write(ByteBuffer data) {
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public boolean isRaw() {
			return raw;
		}

		@Override
		public byte[] transportSecret() {
			return secret.clone();
		}

		@Override
		public CompletionStage<Void> commitTransportUpgrade() {
			return CompletableFuture.completedFuture(null);
		}

		@Override
		public void pauseReads() {}

		@Override
		public void resumeReads() {}

		@Override
		public void close() {}
	}
}
