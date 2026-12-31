package pl.skidam.automodpack_core.protocol;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.regex.Pattern;

import javax.net.ssl.SSLParameters;
import javax.security.auth.x500.X500Principal;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.utils.EcPublicKeys;
import pl.skidam.mcholepunch.Marker;

public class NetUtils {
	private static final Logger LOGGER = LogManager.getLogger(NetUtils.class);
	// Here so client preload reads it without Netty; the Velocity plugin routes on it, so the label never changes.
	public static final Marker HOLEPUNCH_MARKER = Marker.derive("automodpack:holepunch-marker");

	private static final String USER_AGENT_PREFIX = "github/skidamek/automodpack/";
	public static final String TLS_PROTOCOL = "TLSv1.3";
	public static final List<String> TLS_CIPHERS = List
			.of("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256");

	// Post-quantum hybrid first, then P-384 ahead of the 256-bit curve NIST disallows after 2027. A JDK without the
	// hybrid skips its name; x25519 stays last for peers that offer nothing else.
	public static final List<String> TLS_GROUPS = List.of("X25519MLKEM768", "secp384r1", "x25519");
	private static final Method SET_NAMED_GROUPS = setNamedGroupsMethod();

	/** Prefers {@link #TLS_GROUPS}. Java 17 to 19 have no per-connection setting, so they keep the JDK's own order. */
	public static void preferTlsGroups(SSLParameters parameters) {
		if (SET_NAMED_GROUPS == null) return;
		try {
			SET_NAMED_GROUPS.invoke(parameters, (Object) TLS_GROUPS.toArray(String[]::new));
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Failed to set the TLS key exchange groups", e);
		}
	}

	private static Method setNamedGroupsMethod() {
		try {
			return SSLParameters.class.getMethod("setNamedGroups", String[].class);
		} catch (NoSuchMethodException javaBefore20) {
			return null;
		}
	}

	/** Resolved on demand: a detached helper makes requests before any environment exists. */
	public static String userAgent() {
		Environment environment = Environment.installed();
		return USER_AGENT_PREFIX + (environment == null ? "unknown" : environment.modVersion());
	}

	public static final int MAGIC_AMMH = 0x414D4D48;
	public static final int MAGIC_AMOK = 0x414D4F4B;

	// The client's ranged-GET tile: a few hundred bytes of headers and one seek per 4 MiB; the server streams in
	// STREAM_WRITE_BYTES below.
	public static final int WIRE_CHUNK_BYTES = 4 * 1024 * 1024; // 4 MiB

	// The per-connection unsettled-bytes window: four 4 MiB takes per lane, so five lanes hold 80 MiB, 2.1x the
	// 37.5 MB BDP of 1 Gbit at 300 ms, while a 16 KiB-file pack (the 800-file bench, 300 ms delay) drains in ~2
	// round-trip generations. It is the loss guardrail too: every dropped segment stalls the bytes queued behind
	// it; at 1% loss, 64 MiB lanes took ~227 s where 16 MiB lanes with the adaptive bound below returned to the
	// low 130s. The count tripwire beside it keeps bookkeeping bounded.
	public static final long PIPELINE_WINDOW_BYTES = 16L * 1024 * 1024;

	// The count tripwire: 5 KB takes reach 10 MB per lane, so five lanes hold 50 MB, above the 1 Gbit/300 ms BDP,
	// while per-lane bookkeeping stays around 2 MB. Good components never touch it.
	public static final int PIPELINE_MAX_REQUESTS = 2048;

	// The streamed-write granularity: at ~31 KB/s per client a 512 KiB write completes every ~17 s, 3.5x inside the
	// 60 s reap and 5x inside the 90 s stall fuse; a 4 MiB chunk would need ~135 s and reap live transfers.
	public static final int STREAM_WRITE_BYTES = 512 * 1024;

	// The client's read buffer, not the transfer unit: five lanes pin 2.5 MiB of heap instead of 20.
	public static final int READ_BUFFER_BYTES = 512 * 1024;
	/** One reused read buffer per reader thread instead of half a MiB allocated per response. */
	public static final ThreadLocal<byte[]> READ_BUFFERS = ThreadLocal.withInitial(() -> new byte[READ_BUFFER_BYTES]);

	// Streamed bytes pause at the high watermark and resume below the low one, so compression overlaps the wire.
	// Against the reference envelope (5 Mbps, 300 ms RTT, BDP ~187 KB) a 512 KiB queue holds ~2.7 BDP; a 20-client
	// x 5-lane pool queues <= 50 MiB, where a 4 MiB watermark queued ~400 MiB.
	public static final int WRITE_BUFFER_LOW_WATER = 256 * 1024;
	public static final int WRITE_BUFFER_HIGH_WATER = 512 * 1024;

	// A self-signed leaf is trusted by its pin, DNS record, or the player, never by its dates; this only has to outlive the server.
	private static final int SELF_SIGNED_VALIDITY_YEARS = 100;

	public static String getFingerprint(X509Certificate cert) throws CertificateEncodingException {
		return sha256Hex(cert.getEncoded());
	}

	/** Lowercase hex SHA-256. */
	public static String sha256Hex(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
	}

	private static final Pattern FINGERPRINT_SEPARATORS = Pattern.compile("[\\s:-]");
	private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-f]{64}");
	private static final Pattern HEX_WORD = Pattern.compile("[0-9a-f]+");

	public static String normalizeFingerprint(String fingerprint) {
		String normalized = fingerprint == null ? "" : fingerprint.replace(":", "").trim().toLowerCase(Locale.ROOT);
		if (!normalized.matches("[0-9a-f]{64}")) {
			throw new IllegalArgumentException("Certificate fingerprint must be 64 hexadecimal characters");
		}
		return normalized;
	}

	/** Whether the one fingerprint in {@code input} equals {@code expectedFingerprint}, or any line of it when it lists several. */
	public static boolean matchesFingerprint(String input, String expectedFingerprint) {
		String normalizedInput = extractFingerprint(input);
		if (normalizedInput == null || expectedFingerprint == null) return false;
		return expectedFingerprint.lines().anyMatch(line -> normalizedInput.equals(extractFingerprint(line)));
	}

	/**
	 * The one SHA-256 fingerprint in pasted text, as 64 lowercase hex characters, or null when there is none or more
	 * than one. Text that is nothing but hex and separators counts whole; otherwise a candidate is a run of equal-length
	 * hex words joined by one repeated separator (colon, dash or space) and fenced by non-word characters, so a word
	 * touching the run or a 63/65-character run never yields a partial fingerprint.
	 */
	public static String extractFingerprint(String raw) {
		if (raw == null) return null;
		String whole = FINGERPRINT_SEPARATORS.matcher(raw).replaceAll("").toLowerCase(Locale.ROOT);
		if (SHA256_HEX.matcher(whole).matches()) return whole;
		// Words are maximal letter/digit/underscore spans; only all-hex words can join a run, any other word fences it.
		List<String> words = new ArrayList<>();
		List<Integer> ends = new ArrayList<>();
		for (int index = 0; index < raw.length();) {
			if (!isWordChar(raw.charAt(index))) {
				index++;
				continue;
			}
			int start = index;
			while (index < raw.length() && isWordChar(raw.charAt(index))) index++;
			String word = raw.substring(start, index).toLowerCase(Locale.ROOT);
			words.add(HEX_WORD.matcher(word).matches() ? word : null);
			ends.add(index);
		}
		Set<String> found = new HashSet<>();
		for (char separator : new char[]{':', '-', ' '}) {
			for (int first = 0; first < words.size(); first++) {
				if (words.get(first) == null) continue;
				int last = first;
				while (last + 1 < words.size() && words.get(last + 1) != null
						&& joinedBy(raw, ends.get(last), separator)) {
					last++;
				}
				String candidate = uniformRun(words.subList(first, last + 1));
				if (candidate != null) found.add(candidate);
				first = last;
			}
		}
		return found.size() == 1 ? found.iterator().next() : null;
	}

	private static boolean isWordChar(char character) {
		return Character.isLetterOrDigit(character) || character == '_';
	}

	/** Whether exactly one separator character sits between the word ending at {@code end} and the next word. */
	private static boolean joinedBy(String raw, int end, char separator) {
		return end + 1 < raw.length() && raw.charAt(end) == separator && isWordChar(raw.charAt(end + 1));
	}

	/** 64 hex characters split into equal groups, or null; equal groups keep a stray hex word like "a" or "be" from padding a run. */
	private static String uniformRun(List<String> run) {
		int groupLength = run.get(0).length();
		if (groupLength * run.size() != 64) return null;
		for (String word : run) {
			if (word.length() != groupLength) return null;
		}
		return String.join("", run);
	}

	public static String shortenFingerprint(String fingerprint) {
		if (fingerprint == null || fingerprint.length() <= 19) return fingerprint;
		return fingerprint.substring(0, 8) + "…" + fingerprint.substring(fingerprint.length() - 8);
	}

	public static String shortenFingerprint(String fingerprint, int visibleCharactersPerSide) {
		if (fingerprint == null || visibleCharactersPerSide < 1
				|| fingerprint.length() <= visibleCharactersPerSide * 2 + 3) {
			return fingerprint;
		}
		return fingerprint.substring(0, visibleCharactersPerSide) + "..."
				+ fingerprint.substring(fingerprint.length() - visibleCharactersPerSide);
	}

	/** A new self-signed TLS key is ECDSA P-384, the signing suite's classical half; an existing key is never replaced. */
	public static KeyPair generateKeyPair() throws Exception {
		// JDK 25: a P-384 handshake signature takes about 1.1 ms, RSA-3072 about 2.7 ms.
		KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("EC");
		keyPairGenerator.initialize(new ECGenParameterSpec("secp384r1"));
		return keyPairGenerator.generateKeyPair();
	}

	private static final byte[] ALG_SHA256_WITH_RSA = Der.sequence(Der.oid("1.2.840.113549.1.1.11"), Der.NULL);
	private static final byte[] ALG_SHA256_WITH_ECDSA = Der.sequence(Der.oid("1.2.840.10045.4.3.2"));
	private static final byte[] ALG_SHA384_WITH_ECDSA = Der.sequence(Der.oid("1.2.840.10045.4.3.3"));
	private static final byte[] ALG_SHA512_WITH_ECDSA = Der.sequence(Der.oid("1.2.840.10045.4.3.4"));
	private static final byte[] X509_V3 = Der.tlv(Der.TAG_CONTEXT_CONSTRUCTED_0, Der.integer(BigInteger.TWO));

	public static X509Certificate selfSign(KeyPair keyPair) throws Exception {
		Instant start = Instant.now();
		Instant end = start.atZone(ZoneOffset.UTC).plusYears(SELF_SIGNED_VALIDITY_YEARS).toInstant();
		byte[] name = new X500Principal("CN=AutoModpack Self Signed Certificate").getEncoded();
		BigInteger serial = new BigInteger(159, new SecureRandom()).setBit(158);

		String algorithm = signatureAlgorithm(keyPair.getPrivate());
		byte[] algorithmId = switch (algorithm) {
			case "SHA256withRSA" -> ALG_SHA256_WITH_RSA;
			case "SHA256withECDSA" -> ALG_SHA256_WITH_ECDSA;
			case "SHA384withECDSA" -> ALG_SHA384_WITH_ECDSA;
			case "SHA512withECDSA" -> ALG_SHA512_WITH_ECDSA;
			default -> throw new GeneralSecurityException("Cannot self-sign with " + algorithm);
		};

		byte[] validity = Der.sequence(Der.time(start), Der.time(end));
		byte[] tbs = Der.sequence(
				X509_V3, Der.integer(serial), algorithmId, name, validity, name, keyPair.getPublic().getEncoded());

		Signature signature = Signature.getInstance(algorithm);
		signature.initSign(keyPair.getPrivate());
		signature.update(tbs);
		byte[] encodedCertificate = Der.sequence(tbs, algorithmId, Der.bitString(signature.sign()));

		X509Certificate certificate;
		try (InputStream input = new ByteArrayInputStream(encodedCertificate)) {
			certificate = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
		}
		certificate.verify(keyPair.getPublic());
		return certificate;
	}

	public static void saveCertificate(X509Certificate cert, Path path) throws Exception {
		String certPem = "-----BEGIN CERTIFICATE-----\n" + formatBase64(cert.getEncoded())
				+ "-----END CERTIFICATE-----\n";
		DurableFiles.writeAtomic(path, certPem.getBytes(StandardCharsets.UTF_8));
	}

	public static X509Certificate loadCertificate(Path path) throws Exception {
		if (!Files.exists(path)) return null;
		try (InputStream in = Files.newInputStream(path)) {
			CertificateFactory cf = CertificateFactory.getInstance("X.509");
			return (X509Certificate) cf.generateCertificate(in);
		}
	}

	/** Every certificate in a PEM file, leaf first as TLS presents it; empty when the file is missing. */
	public static X509Certificate[] loadCertificateChain(Path path) throws Exception {
		if (!Files.exists(path)) return new X509Certificate[0];
		try (InputStream in = Files.newInputStream(path)) {
			return CertificateFactory.getInstance("X.509")
					.generateCertificates(in)
					.stream()
					.map(X509Certificate.class::cast)
					.toArray(X509Certificate[]::new);
		}
	}

	public static void savePrivateKey(PrivateKey key, Path path) throws Exception {
		PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(key.getEncoded());
		String keyPem = "-----BEGIN PRIVATE KEY-----\n" + formatBase64(keySpec.getEncoded())
				+ "-----END PRIVATE KEY-----\n";
		DurableFiles.writeAtomicPrivate(path, keyPem.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Waits for every write in {@code runs}. An interrupt runs {@code onInterrupt} and still waits for the writers to
	 * close their file handles before it propagates, because Windows cannot delete the staging file under an open one.
	 */
	public static void awaitAll(Collection<? extends CompletableFuture<?>> runs, Runnable onInterrupt)
			throws InterruptedException, ExecutionException {
		CompletableFuture<Void> all = CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new));
		try {
			all.get();
		} catch (InterruptedException interrupted) {
			onInterrupt.run();
			// Unlike get, join ignores interrupts until the runs are done.
			all.handle((ignored, failure) -> null).join();
			Thread.currentThread().interrupt();
			throw interrupted;
		}
	}

	/** Closes and swallows the failure: teardown paths never have a better story than the error they are already telling. */
	public static void closeQuietly(AutoCloseable closeable) {
		if (closeable == null) return;
		try {
			closeable.close();
		} catch (Exception ignored) {
			// Closing quietly is this method's contract.
		}
	}

	/** Reads the PKCS#8 PEM {@link #savePrivateKey} writes; null when the file is missing, a GeneralSecurityException when it is present but unreadable as any supported key type. */
	public static PrivateKey loadPrivateKey(Path path) throws Exception {
		if (!Files.exists(path)) return null;
		String pem = Files.readString(path, StandardCharsets.UTF_8);
		String base64 = pem.replace("-----BEGIN PRIVATE KEY-----", "")
				.replace("-----END PRIVATE KEY-----", "")
				.replaceAll("\s", "");
		byte[] der = Base64.getMimeDecoder().decode(base64);
		for (String algorithm : List.of("RSA", "EC", "Ed25519", "DSA")) {
			try {
				return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
			} catch (InvalidKeySpecException notThisKeyType) {
				// Not this key type; try the next algorithm.
			}
		}
		throw new GeneralSecurityException("Unsupported private key format in " + path);
	}

	/**
	 * A matching pair is left alone; a certificate without a key refuses (clients may pin it), and a key without a
	 * certificate keeps the key and signs a fresh certificate. A fresh pair writes the key first.
	 */
	public static void ensureSelfSignedTlsPair(Path certFile, Path privateKeyFile) throws IOException {
		boolean certExists = Files.exists(certFile);
		boolean keyExists = Files.exists(privateKeyFile);
		if (certExists && !keyExists) {
			throw new IllegalStateException(
					"The TLS certificate exists without a private key (" + certFile + ", " + privateKeyFile
							+ "); make the pair whole or remove both files manually");
		}
		if (certExists) {
			try {
				X509Certificate cert = loadCertificate(certFile);
				PrivateKey key = loadPrivateKey(privateKeyFile);
				if (cert == null || key == null) {
					throw new GeneralSecurityException("the certificate or the private key is unreadable");
				}
				validateKeyMatchesCertificate(key, cert);
			} catch (Exception e) {
				throw new IllegalStateException(
						"The TLS pair is corrupt (" + certFile + ", " + privateKeyFile
								+ "); fix or remove both files manually - regenerating it would invalidate every client's certificate pin",
						e);
			}
			return;
		}
		KeyPair keyPair;
		try {
			keyPair = keyExists ? existingKeyPair(privateKeyFile) : generateKeyPair();
		} catch (Exception e) {
			throw new IllegalStateException(
					"The TLS private key " + privateKeyFile
							+ " has no certificate and cannot be given a self-signed one; put its certificate at "
							+ certFile,
					e);
		}
		try {
			if (!keyExists) savePrivateKey(keyPair.getPrivate(), privateKeyFile);
			X509Certificate certificate = selfSign(keyPair);
			saveCertificate(certificate, certFile);
			if (keyExists) {
				LOGGER.warn(
						"Built a new self-signed TLS certificate {} for the existing key {}; its fingerprint {} is new, so clients that trusted this server will be asked to trust it again",
						certFile, privateKeyFile, getFingerprint(certificate));
			}
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Failed to write the TLS pair", e);
		}
	}

	/** The pair behind an existing PKCS#8 key: RSA's CRT form carries the public exponent and an EC public point is d·G, so neither needs another file. */
	private static KeyPair existingKeyPair(Path privateKeyFile) throws Exception {
		PrivateKey key = loadPrivateKey(privateKeyFile);
		PublicKey publicKey;
		if (key instanceof RSAPrivateCrtKey rsa) {
			publicKey = KeyFactory.getInstance("RSA")
					.generatePublic(new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
		} else if (key instanceof ECPrivateKey ec && ec.getParams().getCurve().getField() instanceof ECFieldFp) {
			publicKey = EcPublicKeys.derive(ec);
		} else {
			throw new GeneralSecurityException(
					"only an RSA or prime-curve EC private key can sign the self-signed certificate");
		}
		return new KeyPair(publicKey, key);
	}

	/** Proves the key pairs with the certificate by signing a fresh random challenge and verifying it with the certificate's public key. */
	public static void validateKeyMatchesCertificate(PrivateKey privateKey, X509Certificate certificate)
			throws GeneralSecurityException {
		String algorithm = signatureAlgorithm(privateKey);
		byte[] challenge = new byte[64];
		new SecureRandom().nextBytes(challenge);
		Signature signature = Signature.getInstance(algorithm);
		signature.initSign(privateKey);
		signature.update(challenge);
		Signature verification = Signature.getInstance(algorithm);
		verification.initVerify(certificate.getPublicKey());
		verification.update(challenge);
		if (!verification.verify(signature.sign())) {
			throw new GeneralSecurityException(
					"The private key does not match the certificate " + certificate.getSubjectX500Principal());
		}
	}

	private static String signatureAlgorithm(PrivateKey privateKey) throws GeneralSecurityException {
		return switch (privateKey.getAlgorithm()) {
			case "RSA" -> "SHA256withRSA";
			case "EC", "ECDSA" -> ecSignatureAlgorithm(privateKey);
			case "Ed25519" -> "Ed25519";
			case "DSA" -> "SHA256withDSA";
			default ->
				throw new GeneralSecurityException("Unsupported private key algorithm: " + privateKey.getAlgorithm());
		};
	}

	private static String ecSignatureAlgorithm(PrivateKey privateKey) {
		if (privateKey instanceof ECPrivateKey ec) {
			int bits = ec.getParams().getCurve().getField().getFieldSize();
			if (bits > 384) return "SHA512withECDSA";
			if (bits > 256) return "SHA384withECDSA";
		}
		return "SHA256withECDSA";
	}

	private static String formatBase64(byte[] derEncodedBytes) {
		Base64.Encoder encoder = Base64.getMimeEncoder(64, new byte[]{'\n'});
		return encoder.encodeToString(derEncodedBytes) + "\n";
	}

	/** An https authority without the port the scheme implies, as RFC 9110 §4.2.3 normalizes it and hosts compare it. */
	static String httpsAuthority(String authority) {
		return authority.endsWith(":443") ? authority.substring(0, authority.length() - ":443".length()) : authority;
	}
}
