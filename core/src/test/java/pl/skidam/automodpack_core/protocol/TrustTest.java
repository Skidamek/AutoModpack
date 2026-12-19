package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509CRL;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.CRLDistPoint;
import org.bouncycastle.asn1.x509.CRLNumber;
import org.bouncycastle.asn1.x509.CRLReason;
import org.bouncycastle.asn1.x509.DistributionPoint;
import org.bouncycastle.asn1.x509.DistributionPointName;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.IssuingDistributionPoint;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.asn1.x509.ReasonFlags;
import org.bouncycastle.cert.X509v2CRLBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CRLConverter;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.protocol.LeafRevocation.Status;

/** OneCRL, the leaf CRL check, revocation over the trust ladder, the wire codecs, and TLS record camouflage. */
class TrustTest {

	@BeforeAll
	static void startTrust() throws Exception {
		Trust.start();
		caKeys = NetUtils.generateKeyPair();
		leafKeys = NetUtils.generateKeyPair();
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				CA_NAME, BigInteger.ONE, Date.from(Instant.now().minusSeconds(3600)),
				Date.from(Instant.now().plusSeconds(86_400)), CA_NAME, caKeys.getPublic());
		builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
		builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
		ca = new JcaX509CertificateConverter().getCertificate(
				builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(caKeys.getPrivate())));
	}

	// Atos TrustedRoot Server-CA 2011, revoked in OneCRL by bug 1312150: https://crt.sh/?id=705899
	private static final String ATOS_SERVER_CA_PEM = """
			-----BEGIN CERTIFICATE-----
			MIIDgTCCAmmgAwIBAgIIa12RvBNhznUwDQYJKoZIhvcNAQELBQAwPDEeMBwGA1UE
			AwwVQXRvcyBUcnVzdGVkUm9vdCAyMDExMQ0wCwYDVQQKDARBdG9zMQswCQYDVQQG
			EwJERTAeFw0xMTA3MDcxNTA1MjlaFw0yMTA3MDQxNTA1MjlaMEYxKDAmBgNVBAMM
			H0F0b3MgVHJ1c3RlZFJvb3QgU2VydmVyLUNBIDIwMTExDTALBgNVBAoMBEF0b3Mx
			CzAJBgNVBAYTAkRFMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwY6T
			vlvG81rQGF16obKVhvVQF9isSeQ9/hwlWWd4vtyMr19AJIVNtq+Sizh/raKiecL4
			xubWrOiH/zUskHbMdFNUH7uvFf+tiuXnArxvSX9Ozw0P+Eolmh3+vRb5e9WZ4ODt
			wvY8GbBNLiC7MIhl9rfsvPQykiTtPh0kUfoxzDxHgt00hIwX35eOdupLKTFdz/Bf
			vIzKRN+lcbx8BerCX34zmE+pp+FSBqxazm/z1fWKmg73Oqug/fJHoNXXodbQrqwB
			mQSDDCCeFhJoqNQEmlFqOD/sxFF/HgMlvXbYAU6kdVWTYw3zaZLS/G8h8a66Hpr4
			x+0bH/ubZQPhggOY6QIDAQABo30wezAdBgNVHQ4EFgQU6vjeQYJbQ3CLSPOih/5W
			8BOY9d0wDwYDVR0TAQH/BAUwAwEB/zAfBgNVHSMEGDAWgBSnpQaxLKYJYO7Rl+lw
			rrw7GWzbITAYBgNVHSAEETAPMA0GCysGAQQBsC0DBAEBMA4GA1UdDwEB/wQEAwIB
			hjANBgkqhkiG9w0BAQsFAAOCAQEALjuTXGBbCYqau1LuwrHlNPoQKYNFJ2FFCVf1
			KyQt7xcd02po0JX7yqRqgNoI3CIGPtbJ1PCofGuzlt1gkHS2fWSdAOlyX3sBQrxA
			ygcRCijB8MDFt9azFvQke4BwiLrT6wD7Sq1bxJK9f8l6H91ociHynxOUJ6CSiKK+
			MYCUGPfKrfLeuFB8bUU+TdDiMR3+OzuPm2uLsLKplZB+3ey/luc9hCKurVkKMrEV
			uo39UmvWiV1i/iW6akrDCvqm9L3C4jPwJkQuOsy/KHbeEciNV+9uUDr4GFX0SxUP
			iZAEEzOFwcWJ3Db5VS1gQ2a0ciO/7UZsfJqwjDwdlCfSqYP8fg==
			-----END CERTIFICATE-----
			""";
	private static final String ATOS_RECORD = "{\"enabled\":true,\"issuerName\":\"MDwxHjAcBgNVBAMMFUF0b3MgVHJ1c3RlZFJvb3QgMjAxMTENMAsGA1UECgwEQXRvczELMAkGA1UEBhMCREU=\",\"serialNumber\":\"a12RvBNhznU=\"}";

	// EM OV TLS CA - G3C, private key 4. https://emudhra.we-have-a-problem.com/impacted-intermediates.json
	private static final String EM_OV_TLS_CA_G3C_PEM = """
			-----BEGIN CERTIFICATE-----
			MIIDaDCCAu6gAwIBAgIPKWkmwiejoVJjkrGUgqUEMAoGCCqGSM49BAMDMFYxCzAJ
			BgNVBAYTAklOMSUwIwYDVQQKDBxlTXVkaHJhIFRlY2hub2xvZ2llcyBMaW1pdGVk
			MSAwHgYDVQQDDBdlbVNpZ24gUm9vdCBUTFMgQ0EgLSBHMzAeFw0yNTA0MzAxNTM3
			NDFaFw00MDA0MjgxODMwMDBaMEAxCzAJBgNVBAYTAlVTMRQwEgYDVQQKDAtlTXVk
			aHJhIEluYzEbMBkGA1UEAwwSRU0gT1YgVExTIENBIC0gRzNDMHYwEAYHKoZIzj0C
			AQYFK4EEACIDYgAEE4JRzVKskpjByKrZdzId65fnCb0LTKCspV3IrVHc/J0ViaFZ
			fjpRIOHv1jHGPhg1ysrimGmmLhYx6KKBgatWYW3EXZGKvAnzqw5jz3kqpNztc4e+
			N7ulaVSfHAKycO1no4IBljCCAZIwHwYDVR0jBBgwFoAU4TqrIXzx401UrtRyt/2L
			WUIgkFQwHQYDVR0OBBYEFDTq6gzryQra+dDF4u2beMmHnhtsMB0GA1UdJQQWMBQG
			CCsGAQUFBwMBBggrBgEFBQcDAjBdBgNVHSAEVjBUMDkGCysGAQQBg44hAQABMCow
			KAYIKwYBBQUHAgEWHGh0dHA6Ly9yZXBvc2l0b3J5LmVtc2lnbi5jb20wDQYLKwYB
			BAGDjiEBAm4wCAYGZ4EMAQICMHUGCCsGAQUFBwEBBGkwZzAkBggrBgEFBQcwAYYY
			aHR0cDovL29jc3AtYy5lbXNpZ24uY29tMD8GCCsGAQUFBzAChjNodHRwOi8vcmVw
			b3NpdG9yeS5lbXNpZ24uY29tL2NlcnRzL0VNT1ZUTFNDQUczQy5wN2MwNwYDVR0f
			BDAwLjAsoCqgKIYmaHR0cDovL2NybC5lbXNpZ24uY29tLz9yb290dGxzY2FnMy5j
			cmwwDgYDVR0PAQH/BAQDAgEGMBIGA1UdEwEB/wQIMAYBAf8CAQAwCgYIKoZIzj0E
			AwMDaAAwZQIxAMSZt2xsPeumRdeSMSQ3CbzIZeQ/q7GDCWfeE1Pq+mhgA6gRM44c
			NVF3xJ+wsxJk+wIwFJbaDMokD8Ei6eNOiA8yUMYvfzQyngmrhZQMdPCK1SewrR79
			4rSb9vGqxZzelQth
			-----END CERTIFICATE-----
			""";

	@Test
	void parseMozillaKeepsEnabledIssuerSerialAndSpkiAndDropsDisabled() {
		byte[] body = """
				{"data":[
				  {"enabled":true,"issuerName":"QQ==","serialNumber":"Qg=="},
				  {"enabled":false,"issuerName":"QQ==","serialNumber":"Qw=="},
				  {"enabled":true,"pubKeyHash":"QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE="}
				]}
				""".getBytes(StandardCharsets.UTF_8);
		OneCrl.Blocklist list = OneCrl.parseMozilla(body);
		assertEquals(1, list.issuerSerial().size());
		assertEquals(1, list.spkiHex().size());
		assertTrue(list.issuerSerial().contains(Trust.key(b64("QQ=="), b64("Qg=="))));
		assertFalse(list.issuerSerial().contains(Trust.key(b64("QQ=="), b64("Qw=="))));
	}

	@Test
	void aMozillaIssuerSerialRecordMatchesTheRealCertificateItNames() throws Exception {
		X509Certificate certificate;
		try (var in = new ByteArrayInputStream(ATOS_SERVER_CA_PEM.getBytes(StandardCharsets.US_ASCII))) {
			certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
		}
		OneCrl.Blocklist list = OneCrl
				.parseMozilla(("{\"data\":[" + ATOS_RECORD + "]}").getBytes(StandardCharsets.UTF_8));
		String certificateKey = Trust
				.key(certificate.getIssuerX500Principal().getEncoded(), certificate.getSerialNumber().toByteArray());
		assertTrue(
				list.issuerSerial().contains(certificateKey),
				"the issuer DER and serial encodings must match Mozilla's bytes");
		assertFalse(Trust.blocks(NetUtils.selfSign(NetUtils.generateKeyPair())));
	}

	@Test
	void anEmptyFeedOrOneAtThePageLimitIsUnusable() {
		String record = "{\"enabled\":true,\"issuerName\":\"QQ==\",\"serialNumber\":\"Qg==\"}";
		assertNull(
				OneCrl.parseMozilla(
						("{\"data\":[" + (record + ",").repeat(9_999) + record + "]}")
								.getBytes(StandardCharsets.UTF_8)));
		assertNull(OneCrl.parseMozilla("{\"data\":[]}".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void theCachedFeedOutlivesTheNetworkAndTheBundledSnapshotLoads(@TempDir Path directory) throws Exception {
		String record = "{\"enabled\":true,\"issuerName\":\"QQ==\",\"serialNumber\":\"Qg==\"}";
		byte[] body = ("{\"data\":[" + record + "]}").getBytes(StandardCharsets.UTF_8);
		String name = HexFormat.of()
				.formatHex(
						MessageDigest.getInstance("SHA-256")
								.digest(OneCrl.SOURCE_URL.getBytes(StandardCharsets.UTF_8)));
		Files.write(directory.resolve(name), body);
		OneCrl.Blocklist cached = OneCrl.cachedFeed(new FetchCache(directory));
		assertNotNull(cached);
		assertTrue(cached.issuerSerial().contains(Trust.key(b64("QQ=="), b64("Qg=="))));
		assertNull(OneCrl.cachedFeed(new FetchCache(directory.resolve("empty"))));
		assertFalse(
				OneCrl.loadBundledSnapshot().issuerSerial().isEmpty(),
				"refresh core/src/main/onecrl/onecrl.json with core/src/main/onecrl/update.py");
	}

	@Test
	void wireCodecsRoundTripAndNegotiateTheirRegistry() throws Exception {
		byte[] payload = new byte[1 << 20];
		new Random(42).nextBytes(payload);
		for (WireCodec codec : WireCodec.values()) {
			ByteArrayOutputStream sink = new ByteArrayOutputStream();
			try (var out = codec.wrap(sink)) {
				for (int offset = 0; offset < payload.length; offset += 65536) {
					out.write(payload, offset, Math.min(65536, payload.length - offset));
				}
			}
			try (var in = codec.unwrap(new ByteArrayInputStream(sink.toByteArray()))) {
				assertArrayEquals(payload, in.readAllBytes(), codec.wireName() + " round trip");
			}
		}
		assertEquals(WireCodec.ZSTD, WireCodec.negotiate("zstd, gzip"));
		assertEquals(WireCodec.GZIP, WireCodec.negotiate("br, gzip, identity"));
		assertNull(WireCodec.negotiate("snappy, identity"));
		assertNull(WireCodec.negotiate("identity"));
		assertNull(WireCodec.negotiate(null));
		assertEquals("zstd, gzip", WireCodec.offeredEncodings());
		assertNull(WireCodec.responseCoding(null));
		assertNull(WireCodec.responseCoding(""));
		assertNull(WireCodec.responseCoding("identity"));
		assertEquals(WireCodec.GZIP, WireCodec.responseCoding("GZip"));
		assertEquals(WireCodec.ZSTD, WireCodec.responseCoding(" zstd "));
		assertThrows(IOException.class, () -> WireCodec.responseCoding("br"));
		assertThrows(IOException.class, () -> WireCodec.responseCoding("gzip, zstd"));
		// Token-exact: a name that merely contains a wire name is unknown, not a match; q=0 and unparseable q exclude.
		assertNull(WireCodec.negotiate("zstandard"));
		assertNull(WireCodec.negotiate("x-gzip"));
		assertNull(WireCodec.negotiate("zstd;q=0"));
		assertNull(WireCodec.negotiate("gzip;Q=0, zstd;q=0"));
		assertEquals(WireCodec.GZIP, WireCodec.negotiate("zstd;q=0, gzip"));
		assertEquals(WireCodec.ZSTD, WireCodec.negotiate("zstd;q=0.001"));
		assertEquals(WireCodec.ZSTD, WireCodec.negotiate("ZSTD"));
		assertNull(WireCodec.negotiate("zstd;q=maybe"));
	}

	@Test
	void tlsRecordCamouflageMasksHeadersWithZeroFramingAndRejectsCorruption() throws Exception {
		byte[] transportSecret = new byte[16];
		for (int index = 0; index < transportSecret.length; index++) transportSecret[index] = (byte) index;
		byte[] records = new byte[20];
		records[0] = 0x17;
		records[1] = 0x03;
		records[2] = 0x03;
		records[3] = 0x00;
		records[4] = 0x05;
		records[5] = 1;
		records[6] = 2;
		records[7] = 3;
		records[8] = 4;
		records[9] = 5;
		System.arraycopy(records, 0, records, 10, 10);
		TlsRecordCamouflage.Pair client = TlsRecordCamouflage.create(transportSecret, true);
		TlsRecordCamouflage.Pair server = TlsRecordCamouflage.create(transportSecret, false);
		ByteBuffer wire = ByteBuffer.allocate(records.length);
		client.outbound().transform(ByteBuffer.wrap(records, 0, 3), wire, true);
		client.outbound().transform(ByteBuffer.wrap(records, 3, records.length - 3), wire, true);
		wire.flip();
		assertEquals(records.length, wire.remaining(), "camouflage must add zero framing bytes");
		assertFalse(
				Arrays.equals(Arrays.copyOfRange(wire.array(), 0, 5), Arrays.copyOfRange(records, 0, 5)),
				"the first record header must be masked");
		assertFalse(
				Arrays.equals(Arrays.copyOfRange(wire.array(), 10, 15), Arrays.copyOfRange(records, 10, 15)),
				"the second record header must be masked");
		assertFalse(
				Arrays.equals(Arrays.copyOfRange(wire.array(), 0, 5), Arrays.copyOfRange(wire.array(), 10, 15)),
				"counter masking must differ across consecutive records");
		assertArrayEquals(
				Arrays.copyOfRange(records, 5, 10), Arrays.copyOfRange(wire.array(), 5, 10),
				"the first record payload must stay untouched");
		assertArrayEquals(
				Arrays.copyOfRange(records, 15, 20), Arrays.copyOfRange(wire.array(), 15, 20),
				"the second record payload must stay untouched");
		byte[] wireBytes = Arrays.copyOfRange(wire.array(), 0, wire.limit());
		ByteBuffer plain = ByteBuffer.allocate(records.length);
		server.inbound().transform(ByteBuffer.wrap(wireBytes, 0, 4), plain, false);
		server.inbound().transform(ByteBuffer.wrap(wireBytes, 4, wireBytes.length - 4), plain, false);
		plain.flip();
		byte[] roundTrip = new byte[plain.remaining()];
		plain.get(roundTrip);
		assertArrayEquals(records, roundTrip);
		byte[] record = {0x17, 0x03, 0x03, 0x00, 0x05, 1, 2, 3, 4, 5};
		ByteBuffer corruptedWire = ByteBuffer.allocate(record.length);
		client.outbound().transform(ByteBuffer.wrap(record), corruptedWire, true);
		corruptedWire.flip();
		byte[] corrupted = Arrays.copyOfRange(corruptedWire.array(), 0, corruptedWire.limit());
		corrupted[0] ^= 0x40;
		assertThrows(
				IOException.class, () -> server.inbound()
						.transform(ByteBuffer.wrap(corrupted), ByteBuffer.allocate(corrupted.length), false));
		int tooLarge = TlsRecordCamouflage.MAX_RECORD_LENGTH + 1;
		byte[] oversized = {0x17, 0x03, 0x03, (byte) (tooLarge >>> 8), (byte) tooLarge};
		assertThrows(
				IOException.class, () -> client.outbound()
						.transform(ByteBuffer.wrap(oversized), ByteBuffer.allocate(oversized.length), true));
	}

	@Test
	void theEmudhraIntermediatePublicKeyIsDistrusted() throws Exception {
		X509Certificate certificate = pem(EM_OV_TLS_CA_G3C_PEM);
		var manager = Trust.trustManager(trusting(certificate));
		CertificateException thrown = assertThrows(
				CertificateException.class,
				() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "ECDHE_ECDSA"));
		assertTrue(thrown.getMessage().contains("OneCRL"));
	}

	@Test
	void aGeneratedLeafIsNotDistrusted() throws Exception {
		X509Certificate certificate = NetUtils.selfSign(NetUtils.generateKeyPair());
		assertDoesNotThrow(
				() -> Trust.trustManager(trusting(certificate))
						.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"));
	}

	@Test
	void oneCrlGenerationAdvancesAndTheTrustManagerKeepsRejectingABlockedCertificate() throws Exception {
		X509Certificate certificate = NetUtils.selfSign(NetUtils.generateKeyPair());
		var manager = Trust.trustManager(trusting(certificate));
		assertDoesNotThrow(() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"));

		String spki = HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getPublicKey().getEncoded()));
		long before = OneCrl.generation();
		try {
			OneCrl.applyFeed(Set.of(), Set.of(spki));
			assertTrue(OneCrl.generation() > before, "applying a blocked set advances the generation");
			CertificateException rejected = assertThrows(
					CertificateException.class,
					() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"));
			assertTrue(rejected.getMessage().contains("OneCRL"), rejected::toString);
			assertThrows(
					CertificateException.class,
					() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"),
					"the same manager must reject on the cached handshake path too");
		} finally {
			OneCrl.applyFeed(Set.of(), Set.of());
		}
		assertDoesNotThrow(
				() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"),
				"the memoized anchors refresh when the blocked set changes");
	}

	@Test
	void aCompromisedIntermediateNeverCountsAsACaVouch() throws Exception {
		X509Certificate certificate = pem(EM_OV_TLS_CA_G3C_PEM);
		var trust = new CustomizableTrustManager.SessionTrust("origin.example:25565", null);
		var manager = new CustomizableTrustManager(trust, null, trusting(certificate));
		manager.checkServerTrusted(new X509Certificate[]{certificate}, "ECDHE_ECDSA");
		CertificateException failure = manager.getDeferredFailure(null);
		assertNotNull(failure, "the CA-covering-origin step must see a failure, not a clean vouch");
		assertTrue(
				failure.getMessage().contains("OneCRL"),
				"the failure must be the OneCRL rejection, not an unrelated PKIX failure");
	}

	@Test
	void aOneCrlBlockedCertificateEndsTheTrustLadderWithoutPromptingThePlayer() throws Exception {
		X509Certificate certificate = pem(EM_OV_TLS_CA_G3C_PEM);
		var trust = new CustomizableTrustManager.SessionTrust("origin.example:25565", null);
		var manager = new CustomizableTrustManager(trust, null, trusting(certificate));
		try (SSLSocket socket = (SSLSocket) CandidateTrustValidation.newSslContext(manager)
				.getSocketFactory()
				.createSocket()) {
			manager.checkServerTrusted(new X509Certificate[]{certificate}, "ECDHE_ECDSA", socket);
			var candidate = new CandidateTrustValidation.Candidate(
					socket, manager, trust, "origin.example", "origin.example", true);
			ExecutionException thrown = assertThrows(
					ExecutionException.class,
					() -> CandidateTrustValidation.validate(candidate).get(10, TimeUnit.SECONDS));
			assertTrue(
					thrown.getCause() instanceof CertificateRejectedException rejected
							&& rejected.reason() == CertificateRejectedException.Reason.CA_REVOCATION,
					() -> "Expected CA_REVOCATION, got: " + thrown.getCause());
		}
	}

	@Test
	void aBlockedIntermediateFromTheTrustStoreIsCheckedThoughTheServerNeverSentIt() throws Exception {
		Blocked blocked = blockedEntry();
		for (boolean listed : new boolean[]{false, true}) {
			KeyPair rootKeys = NetUtils.generateKeyPair();
			KeyPair intermediateKeys = NetUtils.generateKeyPair();
			X500Name rootName = listed ? blocked.issuer() : new X500Name("CN=Clean Root");
			X509Certificate root = certificate(rootName, BigInteger.ONE, rootName, rootKeys, rootKeys, true);
			X500Name intermediateName = new X500Name("CN=Trust Store Intermediate");
			X509Certificate intermediate = certificate(
					rootName, listed ? blocked.serial() : BigInteger.TWO, intermediateName, intermediateKeys, rootKeys,
					true);
			X509Certificate leaf = certificate(
					intermediateName, BigInteger.TEN, new X500Name("CN=leaf.example"), NetUtils.generateKeyPair(),
					intermediateKeys, false);
			assertEquals(listed, Trust.blocks(intermediate));
			KeyStore store = trusting(root);
			store.setCertificateEntry("intermediate", intermediate);
			var manager = Trust.trustManager(store);
			if (listed) {
				CertificateException thrown = assertThrows(
						CertificateException.class,
						() -> manager.checkServerTrusted(new X509Certificate[]{leaf}, "RSA"));
				assertTrue(thrown.getMessage().contains("OneCRL"), thrown::toString);
			} else {
				assertDoesNotThrow(() -> manager.checkServerTrusted(new X509Certificate[]{leaf}, "RSA"));
			}
		}
	}

	@Test
	void aBlockedCrossCertificateRejectsOnlyWhenEveryPathRunsThroughIt() throws Exception {
		Blocked blocked = blockedEntry();
		KeyPair cleanRootKeys = NetUtils.generateKeyPair();
		KeyPair blockedRootKeys = NetUtils.generateKeyPair();
		KeyPair intermediateKeys = NetUtils.generateKeyPair();
		X500Name cleanRootName = new X500Name("CN=Clean Root");
		X500Name intermediateName = new X500Name("CN=Cross-Signed Intermediate");
		X509Certificate cleanRoot = certificate(
				cleanRootName, BigInteger.ONE, cleanRootName, cleanRootKeys, cleanRootKeys, true);
		X509Certificate blockedRoot = certificate(
				blocked.issuer(), BigInteger.ONE, blocked.issuer(), blockedRootKeys, blockedRootKeys, true);
		X509Certificate cleanIntermediate = certificate(
				cleanRootName, BigInteger.TWO, intermediateName, intermediateKeys, cleanRootKeys, true);
		X509Certificate crossCertificate = certificate(
				blocked.issuer(), blocked.serial(), intermediateName, intermediateKeys, blockedRootKeys, true);
		X509Certificate leaf = certificate(
				intermediateName, BigInteger.TEN, new X500Name("CN=leaf.example"), NetUtils.generateKeyPair(),
				intermediateKeys, false);
		assertTrue(Trust.blocks(crossCertificate));
		for (X509Certificate clean : List.of(cleanRoot, blockedRoot, cleanIntermediate, leaf)) {
			assertFalse(Trust.blocks(clean));
		}
		KeyStore both = trusting(cleanRoot);
		both.setCertificateEntry("blocked-root", blockedRoot);
		assertDoesNotThrow(
				() -> Trust.trustManager(both)
						.checkServerTrusted(new X509Certificate[]{leaf, crossCertificate, cleanIntermediate}, "RSA"),
				"a clean path exists");
		assertDoesNotThrow(
				() -> Trust.trustManager(trusting(cleanRoot))
						.checkServerTrusted(new X509Certificate[]{leaf, cleanIntermediate, crossCertificate}, "RSA"),
				"a presented certificate no path uses is not judged");
		CertificateException thrown = assertThrows(
				CertificateException.class, () -> Trust.trustManager(trusting(blockedRoot))
						.checkServerTrusted(new X509Certificate[]{leaf, crossCertificate}, "RSA"));
		assertTrue(thrown.getMessage().contains("OneCRL"), thrown::toString);
	}

	@Test
	void anUnbuildablePathIsJudgedByTheLeafsIssuerChainOnly() throws Exception {
		Blocked blocked = blockedEntry();
		KeyPair rootKeys = NetUtils.generateKeyPair();
		X500Name rootName = new X500Name("CN=Clean Root");
		X509Certificate root = certificate(rootName, BigInteger.ONE, rootName, rootKeys, rootKeys, true);
		X509Certificate blockedRoot = certificate(
				blocked.issuer(), BigInteger.ONE, blocked.issuer(), rootKeys, rootKeys, true);
		DeepChain deep = deepChain(rootName, rootKeys);
		List<X509Certificate> chain = deep.certificates();
		X509Certificate unusedCrossRoot = certificate(
				blocked.issuer(), blocked.serial(), rootName, rootKeys, rootKeys, true);
		X509Certificate blockedTop = certificate(
				blocked.issuer(), blocked.serial(), new X500Name("CN=Intermediate 1"), deep.topKeys(), rootKeys, true);
		assertTrue(Trust.blocks(unusedCrossRoot));
		for (X509Certificate clean : chain) assertFalse(Trust.blocks(clean));
		List<X509Certificate> withUnused = new ArrayList<>(chain);
		withUnused.add(unusedCrossRoot);
		assertDoesNotThrow(
				() -> Trust.trustManager(trusting(root))
						.checkServerTrusted(withUnused.toArray(X509Certificate[]::new), "RSA"),
				"the cross-root is never used");
		List<X509Certificate> throughBlocked = new ArrayList<>(chain);
		throughBlocked.set(chain.size() - 1, blockedTop);
		CertificateException thrown = assertThrows(
				CertificateException.class, () -> Trust.trustManager(trusting(blockedRoot))
						.checkServerTrusted(throughBlocked.toArray(X509Certificate[]::new), "RSA"));
		assertTrue(thrown.getMessage().contains("OneCRL"), thrown::toString);
	}

	@Test
	void aChainPaddedWithMutuallyCrossSignedCertificatesIsWalkedOnce() throws Exception {
		Blocked blocked = blockedEntry();
		KeyPair padKeys = NetUtils.generateKeyPair();
		X500Name padName = new X500Name("CN=Padding");
		X509Certificate blockedAnchor = certificate(
				blocked.issuer(), blocked.serial(), padName, padKeys, NetUtils.generateKeyPair(), true);
		List<X509Certificate> padded = new ArrayList<>(deepChain(padName, padKeys).certificates());
		for (int pad = 0; pad < 12; pad++) {
			padded.add(certificate(padName, BigInteger.valueOf(100 + pad), padName, padKeys, padKeys, true));
		}
		assertTrue(Trust.blocks(blockedAnchor));
		CertificateException thrown = assertTimeoutPreemptively(
				Duration.ofSeconds(20),
				() -> assertThrows(
						CertificateException.class, () -> Trust.trustManager(trusting(blockedAnchor))
								.checkServerTrusted(padded.toArray(X509Certificate[]::new), "RSA")));
		assertTrue(thrown.getMessage().contains("OneCRL"), thrown::toString);
	}

	private record DeepChain(List<X509Certificate> certificates, KeyPair topKeys) {}

	private static DeepChain deepChain(X500Name issuerName, KeyPair issuerKeys) throws Exception {
		List<X509Certificate> chain = new ArrayList<>();
		KeyPair topKeys = null;
		for (int depth = 1; depth <= 7; depth++) {
			KeyPair keys = NetUtils.generateKeyPair();
			X500Name name = new X500Name(depth == 7 ? "CN=leaf.example" : "CN=Intermediate " + depth);
			chain.add(0, certificate(issuerName, BigInteger.valueOf(depth + 1), name, keys, issuerKeys, depth < 7));
			if (depth == 1) topKeys = keys;
			issuerKeys = keys;
			issuerName = name;
		}
		return new DeepChain(chain, topKeys);
	}

	private record Blocked(X500Name issuer, BigInteger serial) {}

	private static Blocked blockedEntry() {
		HexFormat hex = HexFormat.of();
		Set<String> entries = OneCrl.loadBundledSnapshot().issuerSerial();
		return entries.stream().filter(key -> {
			String issuerHex = key.substring(0, key.indexOf('|'));
			BigInteger serial = new BigInteger(hex.parseHex(key.substring(key.indexOf('|') + 1)));
			// The tests build clean certificates with serial 1 under this issuer, so it must not be blocked too.
			return serial.compareTo(BigInteger.ONE) > 0 && !serial.equals(BigInteger.TWO)
					&& !serial.equals(BigInteger.TEN) && !entries.contains(issuerHex + "|01");
		})
				.map(
						key -> new Blocked(
								X500Name.getInstance(hex.parseHex(key.substring(0, key.indexOf('|')))),
								new BigInteger(hex.parseHex(key.substring(key.indexOf('|') + 1)))))
				.findFirst()
				.orElseThrow();
	}

	private static X509Certificate certificate(
			X500Name issuer,
			BigInteger serial,
			X500Name subject,
			KeyPair subjectKeys,
			KeyPair issuerKeys,
			boolean ca) throws Exception {
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				issuer, serial, Date.from(Instant.now().minusSeconds(3600)),
				Date.from(Instant.now().plusSeconds(86_400)), subject, subjectKeys.getPublic());
		if (ca) builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
		return new JcaX509CertificateConverter().getCertificate(
				builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(issuerKeys.getPrivate())));
	}

	private static KeyStore trusting(X509Certificate certificate) throws Exception {
		KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
		store.load(null, null);
		store.setCertificateEntry("test-anchor", certificate);
		return store;
	}

	private static X509Certificate pem(String pem) throws Exception {
		try (var in = new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII))) {
			return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
		}
	}

	private static byte[] b64(String value) {
		int pad = (4 - value.length() % 4) % 4;
		return Base64.getDecoder().decode(pad == 0 ? value : value + "=".repeat(pad));
	}

	private static final Duration DEADLINE = Duration.ofSeconds(4);
	private static final String HTTP = "/ca.crl";
	private static final String TLS = "/tls/ca.crl";
	private static final X500Name CA_NAME = new X500Name("CN=Revocation Test CA");

	private record Served(byte[] body, long delayMillis, WireCodec encoding) {}

	private final Map<String, Served> served = new ConcurrentHashMap<>();
	private final AtomicLong revocationRequests = new AtomicLong();
	private volatile CountDownLatch holdRevocation;
	private HttpServer revocationServer;
	private static KeyPair caKeys;
	private static X509Certificate ca;
	private static KeyPair leafKeys;
	private final AtomicLong serials = new AtomicLong(100);

	@BeforeEach
	void setUpRevocationServer() throws Exception {
		revocationServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		revocationServer.setExecutor(Executors.newCachedThreadPool());
		revocationServer.createContext("/", exchange -> {
			revocationRequests.incrementAndGet();
			CountDownLatch hold = holdRevocation;
			if (hold != null) {
				try {
					hold.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
				}
			}
			Served answer = served.get(exchange.getRequestURI().getPath());
			try {
				if (answer != null && answer.delayMillis() > 0) Thread.sleep(answer.delayMillis());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (answer == null || answer.body() == null) {
				exchange.sendResponseHeaders(404, -1);
			} else {
				if (answer.encoding() != null) {
					exchange.getResponseHeaders().set("Content-Encoding", answer.encoding().wireName());
				}
				exchange.sendResponseHeaders(200, answer.body().length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(answer.body());
				}
			}
			exchange.close();
		});
		revocationServer.start();
	}

	@AfterEach
	void tearDownRevocationServer() {
		if (revocationServer != null) revocationServer.stop(0);
	}

	@Test
	void aRevokedLeafIsRevokedAndAnUnlistedOneIsGood() throws Exception {
		X509Certificate revoked = leaf(HTTP);
		X509Certificate good = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(3600), null, revoked.getSerialNumber()));
		assertEquals(Status.REVOKED, check(revoked, new FetchCache(null)));
		assertEquals(Status.GOOD, check(good, new FetchCache(null)));
	}

	@Test
	void concurrentLeavesSharingOneCrlUrlEachKeepTheirOwnVerdict() throws Exception {
		X509Certificate revoked = leaf(HTTP);
		X509Certificate good = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(3600), null, revoked.getSerialNumber()));
		FetchCache cache = new FetchCache(null);
		CountDownLatch hold = new CountDownLatch(1);
		holdRevocation = hold;
		try {
			CompletableFuture<Status> revokedCheck = LeafRevocation.check(
					revoked, new X509Certificate[]{revoked, ca}, List.of(url(HTTP), url(TLS)), cache, DEADLINE,
					() -> {});
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
			while (revocationRequests.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10);
			assertTrue(revocationRequests.get() > 0, "the first CRL request never reached the server");
			CompletableFuture<Status> goodCheck = LeafRevocation.check(
					good, new X509Certificate[]{good, ca}, List.of(url(HTTP), url(TLS)), cache, DEADLINE, () -> {});
			hold.countDown();
			assertEquals(Status.REVOKED, revokedCheck.get(10, TimeUnit.SECONDS));
			assertEquals(
					Status.GOOD, goodCheck.get(10, TimeUnit.SECONDS),
					"a waiter sharing the CRL fetch must evaluate its own leaf, not the winner's verdict");
		} finally {
			hold.countDown();
			holdRevocation = null;
		}
	}

	@Test
	void aLeafWithoutAnHttpDistributionPointHasNothingToCheck() throws Exception {
		X509Certificate leaf = leaf(null);
		assertEquals(
				Status.GOOD, LeafRevocation.check(leaf, new X509Certificate[]{leaf, ca}, new FetchCache(null), DEADLINE)
						.get(10, TimeUnit.SECONDS));
	}

	@Test
	void theHttpUriIsFoundPastOtherDistributionPointFieldsAndGeneralNames() throws Exception {
		DistributionPoint noName = new DistributionPoint(
				null, null, new GeneralNames(new GeneralName(GeneralName.dNSName, "ca.example")));
		GeneralNames names = new GeneralNames(
				new GeneralName[]{new GeneralName(GeneralName.dNSName, "crl.example"),
						new GeneralName(GeneralName.uniformResourceIdentifier, "HTTP://crl.example/ca.crl")});
		DistributionPoint withFields = new DistributionPoint(
				new DistributionPointName(names), new ReasonFlags(ReasonFlags.keyCompromise),
				new GeneralNames(new GeneralName(GeneralName.dNSName, "ca.example")));
		assertEquals(
				"http://crl.example/ca.crl", LeafRevocation.httpCrlUrl(
						leafWithDistributionPoints(new CRLDistPoint(new DistributionPoint[]{noName, withFields}))));
	}

	@Test
	void aDistributionPointThatPublishesNoHttpCrlIsTrustedWithoutAFetch() throws Exception {
		GeneralNames names = new GeneralNames(
				new GeneralName(GeneralName.uniformResourceIdentifier, "https://crl.example/ca.crl"));
		X509Certificate leaf = leafWithDistributionPoints(
				new CRLDistPoint(
						new DistributionPoint[]{new DistributionPoint(new DistributionPointName(names), null, null)}));
		assertNull(LeafRevocation.httpCrlUrl(leaf));
		assertEquals(
				Status.GOOD, LeafRevocation.check(leaf, new X509Certificate[]{leaf, ca}, new FetchCache(null), DEADLINE)
						.get(10, TimeUnit.SECONDS));
	}

	@Test
	void anUnreadableDistributionPointIsNeverAGoodVerdict() throws Exception {
		X509Certificate leaf = leafWithDistributionPoints(new DEROctetString(new byte[]{1, 2, 3}));
		assertThrows(
				IOException.class, () -> LeafRevocation.httpCrlUrl(leaf),
				"the extension is not the SEQUENCE a CRLDistPoint is");
		assertEquals(
				Status.UNKNOWN,
				LeafRevocation.check(leaf, new X509Certificate[]{leaf, ca}, new FetchCache(null), DEADLINE)
						.get(10, TimeUnit.SECONDS));
	}

	@Test
	void aCrlTheIssuerDidNotSignOrForAnotherShardDecidesNothing() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		byte[] foreign = crl(NetUtils.generateKeyPair(), Instant.now().plusSeconds(3600), null, leaf.getSerialNumber());
		byte[] shard = crl(caKeys, Instant.now().plusSeconds(3600), url("/other-shard.crl"), leaf.getSerialNumber());
		serve(HTTP, foreign);
		serve(TLS, shard);
		assertEquals(Status.UNKNOWN, check(leaf, new FetchCache(null)));
	}

	@Test
	void aBlackHoledSourceLosesToTheOtherWellUnderTheDeadline() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		byte[] revoking = crl(caKeys, Instant.now().plusSeconds(3600), null, leaf.getSerialNumber());
		served.put(HTTP, new Served(null, 10_000, null));
		serve(TLS, revoking);
		assertFast(Status.REVOKED, () -> check(leaf, new FetchCache(null)));
		served.put(TLS, new Served(null, 10_000, null));
		serve(HTTP, revoking);
		assertFast(Status.REVOKED, () -> check(leaf, new FetchCache(null)));
	}

	@Test
	void theRealHttpsVariantFailingLeavesHttpToDecide() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(3600), null));
		assertFast(
				Status.GOOD,
				() -> LeafRevocation.check(leaf, new X509Certificate[]{leaf, ca}, new FetchCache(null), DEADLINE)
						.get(10, TimeUnit.SECONDS));
	}

	@Test
	void aFastBadAnswerNeverBeatsASlowerValidOne() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		byte[] revoking = crl(caKeys, Instant.now().plusSeconds(3600), null, leaf.getSerialNumber());
		List<Served> bad = List.of(
				new Served(crl(NetUtils.generateKeyPair(), Instant.now().plusSeconds(3600), null), 0, null),
				new Served("not a CRL".getBytes(StandardCharsets.UTF_8), 0, null),
				new Served(bomb(), 0, WireCodec.GZIP));
		for (Served fast : bad) {
			for (String[] sides : new String[][]{{HTTP, TLS}, {TLS, HTTP}}) {
				served.put(sides[0], fast);
				served.put(sides[1], new Served(revoking, 100, null));
				assertEquals(
						Status.REVOKED, check(leaf, new FetchCache(null)),
						"a bad answer on " + sides[0] + " lost to the valid one");
			}
		}
	}

	@Test
	void whenBothSourcesFailAStaleCopyStandsUntilItsNextUpdate(@TempDir Path directory) throws Exception {
		X509Certificate leaf = leaf(HTTP);
		FetchCache cache = new FetchCache(directory);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(86_400), null, leaf.getSerialNumber()));
		assertEquals(Status.REVOKED, check(leaf, cache));
		age(directory);
		served.clear();
		assertEquals(Status.REVOKED, check(leaf, cache), "both sources answer 404");
		age(directory);
		served.put(HTTP, new Served(null, 3_000, null));
		served.put(TLS, new Served(null, 3_000, null));
		assertEquals(Status.REVOKED, check(leaf, cache, Duration.ofMillis(500)), "both sources hang past the deadline");
		assertEquals(
				Status.UNKNOWN, check(leaf, new FetchCache(null), Duration.ofMillis(500)), "no copy and no answer");
		byte[] expired = crl(caKeys, Instant.now().minusSeconds(3600), null, leaf.getSerialNumber());
		serve(HTTP, expired);
		serve(TLS, expired);
		assertEquals(Status.REVOKED, check(leaf, new FetchCache(null)), "a revocation outlives the CRL that lists it");
		X509Certificate unlisted = leaf(HTTP);
		assertEquals(
				Status.UNKNOWN, check(unlisted, new FetchCache(null)),
				"an expired CRL still decides nothing about a leaf it does not list");
	}

	@Test
	void aStaleCopyThatStillSettlesAnswersWithoutHoldingTheConnection(@TempDir Path directory) throws Exception {
		X509Certificate leaf = leaf(HTTP);
		FetchCache cache = new FetchCache(directory);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(86_400), null));
		assertEquals(Status.GOOD, check(leaf, cache));
		age(directory);
		served.put(HTTP, new Served(null, 5_000, null));
		served.put(TLS, new Served(null, 5_000, null));
		assertFast(Status.GOOD, () -> check(leaf, cache, Duration.ofMillis(200)));
	}

	@Test
	void aRevocationFoundByTheRefreshEndsTheSessionThatAlreadyAccepted(@TempDir Path directory) throws Exception {
		X509Certificate leaf = leaf(HTTP);
		FetchCache cache = new FetchCache(directory);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(86_400), null));
		assertEquals(Status.GOOD, check(leaf, cache));
		age(directory);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(86_400), null, leaf.getSerialNumber()));
		AtomicBoolean revoked = new AtomicBoolean();
		assertEquals(Status.GOOD, check(leaf, cache, DEADLINE, () -> revoked.set(true)));
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!revoked.get() && System.nanoTime() < deadline) Thread.sleep(25);
		assertTrue(revoked.get(), "a revocation learned after the verdict ends the session");
	}

	@Test
	void aCrlOlderThanTheCachedOneIsARollbackThatNeverWins(@TempDir Path directory) throws Exception {
		X509Certificate leaf = leaf(HTTP);
		FetchCache cache = new FetchCache(directory);
		Instant issued = Instant.now().minusSeconds(600);
		Instant next = Instant.now().plusSeconds(86_400);
		serve(HTTP, crl(caKeys, issued, BigInteger.valueOf(5), next, null, leaf.getSerialNumber()));
		assertEquals(Status.REVOKED, check(leaf, cache));
		age(directory);
		serve(HTTP, crl(caKeys, issued.minusSeconds(3600), BigInteger.valueOf(6), next, null));
		serve(TLS, crl(caKeys, issued, BigInteger.valueOf(4), next, null));
		assertEquals(
				Status.REVOKED, check(leaf, cache),
				"an earlier thisUpdate and a lower CRL number both lose to the cached copy");
		serve(TLS, crl(caKeys, issued.plusSeconds(300), BigInteger.valueOf(6), next, null));
		assertEquals(Status.REVOKED, check(leaf, cache), "a newer CRL that omits the entry cannot un-revoke the leaf");
		Path rollbackDirectory = directory.resolve("rollback");
		Files.createDirectories(rollbackDirectory);
		FetchCache rollback = new FetchCache(rollbackDirectory);
		X509Certificate unlisted = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now(), BigInteger.valueOf(9), next, null));
		assertEquals(Status.GOOD, check(unlisted, rollback));
		age(rollbackDirectory);
		serve(
				HTTP,
				crl(caKeys, issued.minusSeconds(3600), BigInteger.valueOf(8), next, null, unlisted.getSerialNumber()));
		serve(TLS, crl(caKeys, issued, BigInteger.valueOf(7), next, null));
		assertEquals(
				Status.GOOD, check(unlisted, rollback), "an older revoking CRL never wins over the cached newer one");
	}

	@Test
	void anOversizedOrSlowCrlIsUnknown() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		served.put(HTTP, new Served(bomb(), 0, WireCodec.GZIP));
		served.put(TLS, new Served(bomb(), 0, WireCodec.GZIP));
		assertEquals(Status.UNKNOWN, check(leaf, new FetchCache(null)));
		served.put(HTTP, new Served(crl(caKeys, Instant.now().plusSeconds(3600), null), 3_000, null));
		served.put(TLS, new Served(crl(caKeys, Instant.now().plusSeconds(3600), null), 3_000, null));
		assertFast(Status.UNKNOWN, () -> check(leaf, new FetchCache(null), Duration.ofMillis(300)));
	}

	@Test
	void anIssuerMissingFromThePresentedChainIsUnknown() throws Exception {
		X509Certificate leaf = leafWithCrlUrl(closedPortCrlUrl());
		assertEquals(
				Status.UNKNOWN, LeafRevocation.check(leaf, new X509Certificate[]{leaf}, new FetchCache(null), DEADLINE)
						.get(10, TimeUnit.SECONDS));
	}

	@Test
	void theSilentCaStepRejectsARevokedLeafWithoutAskingThePlayer() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(3600), null, leaf.getSerialNumber()));
		AtomicBoolean asked = new AtomicBoolean();
		ExecutionException failure = assertThrows(ExecutionException.class, () -> ladder(leaf, asked));
		assertTrue(failure.getCause().getMessage().contains("revoked by its CA"), failure.getCause()::toString);
		assertFalse(asked.get());
	}

	@Test
	void theSilentCaStepTrustsAGoodLeafAndAnUnknownOneFallsThroughToThePlayer() throws Exception {
		X509Certificate leaf = leaf(HTTP);
		serve(HTTP, crl(caKeys, Instant.now().plusSeconds(3600), null));
		AtomicBoolean asked = new AtomicBoolean();
		ladder(leaf, asked);
		assertFalse(asked.get(), "a good leaf trusts silently");
		ladder(leafWithCrlUrl(closedPortCrlUrl()), asked);
		assertTrue(
				asked.get(),
				"an unreachable CRL never trusts silently; the record step finds no policy for an IP origin and the player decides");
	}

	@Test
	void aBootstrapPinsOnlyACertificateNothingElseVouchesFor() throws Exception {
		X509Certificate leaf = leaf(null);
		X509Certificate[] chain = {leaf, ca};
		String fingerprint = NetUtils.getFingerprint(leaf);
		KeyStore anchors = trusting(ca);
		assertNull(
				BootstrapPin.forServedChain(chain, "127.0.0.1", "127.0.0.1", anchors)
						.get(10, TimeUnit.SECONDS)
						.fingerprint(),
				"a CA chain covering origin and endpoint renews freely, so a pin would only lock players out");
		// IP origins have no record step, so each of these falls through to the player and must be pinned.
		assertEquals(
				fingerprint,
				BootstrapPin.forServedChain(chain, "127.0.0.2", "127.0.0.1", anchors)
						.get(10, TimeUnit.SECONDS)
						.fingerprint(),
				"the chain does not cover the typed origin");
		assertEquals(
				fingerprint,
				BootstrapPin.forServedChain(chain, "127.0.0.1", "127.0.0.3", anchors)
						.get(10, TimeUnit.SECONDS)
						.fingerprint(),
				"the chain does not name the endpoint the client connects to");
		assertEquals(
				fingerprint,
				BootstrapPin.forServedChain(chain, "127.0.0.1", "127.0.0.1", trusting(otherCa()))
						.get(10, TimeUnit.SECONDS)
						.fingerprint(),
				"no trusted CA signed the chain");
	}

	@Test
	void hexLetterDomainsNeverMatchAnIpSan() throws Exception {
		X509Certificate ipv4 = withSans(new GeneralName(GeneralName.iPAddress, "1.2.3.4"));
		X509Certificate ipv6 = withSans(new GeneralName(GeneralName.iPAddress, "2001:db8::1"));
		for (String host : List.of("cafe.de", "dead.ee", "beef.ca", "facade.ac")) {
			assertFalse(
					CandidateTrustValidation.leafCoversOrigin(ipv4, host), host + " must not parse as an IPv4 literal");
			assertFalse(
					CandidateTrustValidation.leafCoversOrigin(ipv6, host), host + " must not parse as an IPv6 literal");
		}
	}

	@Test
	void equivalentIpLiteralFormsCoverTheOrigin() throws Exception {
		X509Certificate ipv4 = withSans(new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
		assertTrue(CandidateTrustValidation.leafCoversOrigin(ipv4, "127.0.0.1"));

		X509Certificate compressed = withSans(new GeneralName(GeneralName.iPAddress, "::1"));
		assertTrue(CandidateTrustValidation.leafCoversOrigin(compressed, "0:0:0:0:0:0:0:1"));
		assertTrue(CandidateTrustValidation.leafCoversOrigin(compressed, "[::1]"));

		X509Certificate expanded = withSans(
				new GeneralName(GeneralName.iPAddress, "2001:0db8:0000:0000:0000:0000:0000:0001"));
		assertTrue(CandidateTrustValidation.leafCoversOrigin(expanded, "2001:db8::1"));
		assertTrue(
				CandidateTrustValidation.leafCoversOrigin(
						withSans(new GeneralName(GeneralName.iPAddress, "2001:db8::1")),
						"2001:0db8:0000:0000:0000:0000:0000:0001"));
	}

	@Test
	void malformedIpLiteralsNeverMatchAnIpSan() throws Exception {
		X509Certificate ipv4 = withSans(new GeneralName(GeneralName.iPAddress, "1.2.3.4"));
		X509Certificate ipv6 = withSans(new GeneralName(GeneralName.iPAddress, "::1"));
		for (String host : List.of("999.1.1.1", "1.2.3", "1.2.3.4.5", "::1::2", "cafe.de")) {
			assertFalse(CandidateTrustValidation.leafCoversOrigin(ipv4, host), host + " must not parse");
			assertFalse(CandidateTrustValidation.leafCoversOrigin(ipv6, host), host + " must not parse");
		}
	}

	private Status check(X509Certificate leaf, FetchCache cache) throws Exception {
		return check(leaf, cache, DEADLINE);
	}

	private Status check(X509Certificate leaf, FetchCache cache, Duration deadline) throws Exception {
		return check(leaf, cache, deadline, () -> {});
	}

	private Status check(X509Certificate leaf, FetchCache cache, Duration deadline, Runnable onRevoked)
			throws Exception {
		return LeafRevocation
				.check(leaf, new X509Certificate[]{leaf, ca}, List.of(url(HTTP), url(TLS)), cache, deadline, onRevoked)
				.get(10, TimeUnit.SECONDS);
	}

	private interface Check {
		Status run() throws Exception;
	}

	private static void assertFast(Status expected, Check check) throws Exception {
		long start = System.nanoTime();
		assertEquals(expected, check.run());
		long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		assertTrue(millis < 1_500, "took " + millis + " ms");
	}

	private static byte[] bomb() throws IOException {
		ByteArrayOutputStream bomb = new ByteArrayOutputStream();
		try (OutputStream out = WireCodec.GZIP.wrap(bomb)) {
			out.write(new byte[8 * 1024 * 1024 + 1]);
		}
		return bomb.toByteArray();
	}

	private static void age(Path directory) throws IOException {
		try (var files = Files.list(directory)) {
			for (Path file : files.toList()) {
				Files.setLastModifiedTime(
						file, FileTime.from(Instant.now().minus(NetworkTimings.FETCH_CACHE_MAX_AGE).minusSeconds(60)));
			}
		}
	}

	private void ladder(X509Certificate leaf, AtomicBoolean asked) throws Exception {
		char[] password = "test".toCharArray();
		KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
		keys.load(null, null);
		keys.setKeyEntry("leaf", leafKeys.getPrivate(), password, new Certificate[]{leaf, ca});
		KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
		keyManagers.init(keys, password);
		SSLContext serverContext = SSLContext.getInstance("TLSv1.3");
		serverContext.init(keyManagers.getKeyManagers(), null, null);
		KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
		anchors.load(null, null);
		anchors.setCertificateEntry("ca", ca);
		try (SSLServerSocket listener = (SSLServerSocket) serverContext.getServerSocketFactory()
				.createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			CompletableFuture.runAsync(() -> {
				try (SSLSocket accepted = (SSLSocket) listener.accept()) {
					accepted.startHandshake();
					accepted.getInputStream().read();
				} catch (IOException ignored) {
					// The handshake or read fails on purpose; the test asserts on the client side.
				}
			});
			var trust = new CustomizableTrustManager.SessionTrust("127.0.0.1:25565", null);
			var manager = new CustomizableTrustManager(trust, null, anchors);
			SSLSocket socket = CandidateTrustValidation.wrapWithTls(
					new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort()),
					CandidateTrustValidation.newSslContext(manager), "127.0.0.1", listener.getLocalPort());
			try (socket) {
				CandidateTrustValidation.Verdict verdict = CandidateTrustValidation.validate(
						new CandidateTrustValidation.Candidate(socket, manager, trust, "127.0.0.1", "127.0.0.1", true))
						.get(10, TimeUnit.SECONDS);
				if (verdict == CandidateTrustValidation.Verdict.PLAYER) asked.set(true);
			}
		}
	}

	private X509Certificate leaf(String crlPath) throws Exception {
		JcaX509v3CertificateBuilder builder = leafBuilder();
		builder.addExtension(
				Extension.subjectAlternativeName, false,
				new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
		if (crlPath != null) {
			GeneralNames location = new GeneralNames(
					new GeneralName(GeneralName.uniformResourceIdentifier, url(crlPath)));
			builder.addExtension(
					Extension.cRLDistributionPoints, false,
					new CRLDistPoint(
							new DistributionPoint[]{
									new DistributionPoint(new DistributionPointName(location), null, null)}));
		}
		return signedByCa(builder);
	}

	/** A leaf whose CRL lives at this exact URL, so a test can point it at a closed port. */
	private X509Certificate leafWithCrlUrl(String crlUrl) throws Exception {
		JcaX509v3CertificateBuilder builder = leafBuilder();
		builder.addExtension(
				Extension.subjectAlternativeName, false,
				new GeneralNames(new GeneralName(GeneralName.iPAddress, "127.0.0.1")));
		GeneralNames location = new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, crlUrl));
		builder.addExtension(
				Extension.cRLDistributionPoints, false,
				new CRLDistPoint(
						new DistributionPoint[]{
								new DistributionPoint(new DistributionPointName(location), null, null)}));
		return signedByCa(builder);
	}

	/** An http URL on a port that refuses at once, so both the http and https sources fail rather than hang in TLS. */
	private static String closedPortCrlUrl() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return "http://127.0.0.1:" + socket.getLocalPort() + HTTP;
		}
	}

	private X509Certificate withSans(GeneralName... names) throws Exception {
		JcaX509v3CertificateBuilder builder = leafBuilder();
		builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));
		return signedByCa(builder);
	}

	private X509Certificate leafWithDistributionPoints(ASN1Encodable value) throws Exception {
		JcaX509v3CertificateBuilder builder = leafBuilder();
		builder.addExtension(Extension.cRLDistributionPoints, false, value);
		return signedByCa(builder);
	}

	private JcaX509v3CertificateBuilder leafBuilder() {
		return new JcaX509v3CertificateBuilder(
				CA_NAME, BigInteger.valueOf(serials.incrementAndGet()), Date.from(Instant.now().minusSeconds(60)),
				Date.from(Instant.now().plusSeconds(3600)), new X500Name("CN=127.0.0.1"), leafKeys.getPublic());
	}

	/** A CA that signed nothing here, so a store trusting only it vouches for none of these leaves. */
	private X509Certificate otherCa() throws Exception {
		X500Name name = new X500Name("CN=Other Test CA");
		JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
				name, BigInteger.TWO, Date.from(Instant.now().minusSeconds(60)),
				Date.from(Instant.now().plusSeconds(3600)), name, leafKeys.getPublic());
		builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
		return new JcaX509CertificateConverter().getCertificate(
				builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(leafKeys.getPrivate())));
	}

	private X509Certificate signedByCa(JcaX509v3CertificateBuilder builder) throws Exception {
		return new JcaX509CertificateConverter().getCertificate(
				builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(caKeys.getPrivate())));
	}

	private byte[] crl(KeyPair signer, Instant nextUpdate, String shard, BigInteger... revoked) throws Exception {
		return crl(signer, Instant.now().minusSeconds(7200), null, nextUpdate, shard, revoked);
	}

	private byte[] crl(
			KeyPair signer,
			Instant thisUpdate,
			BigInteger number,
			Instant nextUpdate,
			String shard,
			BigInteger... revoked) throws Exception {
		X509v2CRLBuilder builder = new X509v2CRLBuilder(CA_NAME, Date.from(thisUpdate));
		builder.setNextUpdate(Date.from(nextUpdate));
		if (number != null) builder.addExtension(Extension.cRLNumber, false, new CRLNumber(number));
		for (BigInteger serial : revoked) {
			builder.addCRLEntry(serial, Date.from(Instant.now().minusSeconds(600)), CRLReason.keyCompromise);
		}
		if (shard != null) {
			DistributionPointName scope = new DistributionPointName(
					new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, shard)));
			builder.addExtension(
					Extension.issuingDistributionPoint, true, new IssuingDistributionPoint(scope, false, false));
		}
		X509CRL crl = new JcaX509CRLConverter()
				.getCRL(builder.build(new JcaContentSignerBuilder("SHA256withECDSA").build(signer.getPrivate())));
		return crl.getEncoded();
	}

	private void serve(String path, byte[] body) {
		served.put(path, new Served(body, 0, null));
	}

	private String url(String path) {
		return "http://127.0.0.1:" + revocationServer.getAddress().getPort() + path;
	}
}
