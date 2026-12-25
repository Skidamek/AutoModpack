package pl.skidam.automodpack_core.signing;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.SignatureException;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.HexFormat;

import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.signers.MLDSASigner;

import pl.skidam.automodpack_core.utils.EcPublicKeys;

/**
 * The public half of a {@link HybridSigner}: a P-384 X.509 SubjectPublicKeyInfo and a raw ML-DSA-65 public key, named by
 * a fingerprint over the suite and both keys. Parsing accepts only the exact bytes the fingerprint commits to, so one
 * key never has two fingerprints.
 */
public final class HybridPublicKey {
	public static final String SUITE = "ecdsa-p384+ml-dsa-65";
	/** FIPS 204 pkEncode length for ML-DSA-65: 32-byte rho plus 6 packed t1 polynomials of 320 bytes. */
	public static final int PQ_PUBLIC_KEY_BYTES = 1952;
	static final String CLASSICAL_ALGORITHM = "SHA384withECDSA";
	static final MLDSAParameters PQ_PARAMETERS = MLDSAParameters.ml_dsa_65;
	private static final byte[] FINGERPRINT_DOMAIN = "amp-key-v1\n".getBytes(StandardCharsets.UTF_8);
	private static final ECParameterSpec P384 = p384();

	private final ECPublicKey classical;
	private final byte[] classicalSpki;
	private final MLDSAPublicKeyParameters pq;
	private final byte[] pqPublicKey;
	private final String fingerprint;

	private HybridPublicKey(ECPublicKey classical, byte[] classicalSpki, MLDSAPublicKeyParameters pq,
			byte[] pqPublicKey) {
		this.classical = classical;
		this.classicalSpki = classicalSpki;
		this.pq = pq;
		this.pqPublicKey = pqPublicKey;
		this.fingerprint = fingerprint(SUITE, classicalSpki, pqPublicKey);
	}

	/** Validates both keys for {@code suite}; throws on an unknown suite, a non-canonical or non-P-384 SPKI, or a malformed ML-DSA-65 key. */
	public static HybridPublicKey parse(String suite, byte[] classicalSpki, byte[] pqPublicKey)
			throws GeneralSecurityException {
		requireSuite(suite);
		byte[] spki = classicalSpki.clone();
		PublicKey key;
		try {
			key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
		} catch (InvalidKeySpecException e) {
			throw new GeneralSecurityException("the classical key is not an EC SubjectPublicKeyInfo", e);
		}
		if (!(key instanceof ECPublicKey ec) || !isP384(ec.getParams())) {
			throw new GeneralSecurityException("the classical key is not on curve P-384 (secp384r1)");
		}
		if (!Arrays.equals(ec.getEncoded(), spki)) {
			throw new GeneralSecurityException(
					"the classical key is not canonical DER (named curve, uncompressed point, no trailing bytes)");
		}
		if (!EcPublicKeys.isOnCurve(ec.getW(), ec.getParams())) {
			throw new GeneralSecurityException("the classical key's point is not on curve P-384");
		}
		if (pqPublicKey.length != PQ_PUBLIC_KEY_BYTES) {
			throw new GeneralSecurityException(
					"the ML-DSA-65 public key is " + pqPublicKey.length + " bytes, not " + PQ_PUBLIC_KEY_BYTES);
		}
		byte[] pqBytes = pqPublicKey.clone();
		return new HybridPublicKey(ec, spki, new MLDSAPublicKeyParameters(PQ_PARAMETERS, pqBytes), pqBytes);
	}

	/** {@link #parse}, then refuses keys whose fingerprint differs from the {@code pinnedFingerprint} the caller trusts. */
	public static HybridPublicKey parsePinned(
			String pinnedFingerprint,
			String suite,
			byte[] classicalSpki,
			byte[] pqPublicKey) throws GeneralSecurityException {
		HybridPublicKey key = parse(suite, classicalSpki, pqPublicKey);
		if (!key.fingerprint.equals(pinnedFingerprint)) {
			throw new GeneralSecurityException(
					"signing key " + key.fingerprint + " does not match the pinned " + pinnedFingerprint);
		}
		return key;
	}

	/**
	 * {@code hex_lower(SHA-256("amp-key-v1\n" || u32be(len(suite)) || suite || u32be(len(spki)) || spki || u32be(len(pq)) || pq))}.
	 */
	static String fingerprint(String suite, byte[] classicalSpki, byte[] pqPublicKey) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(FINGERPRINT_DOMAIN);
		for (byte[] field : new byte[][]{suite.getBytes(StandardCharsets.UTF_8), classicalSpki, pqPublicKey}) {
			out.writeBytes(ByteBuffer.allocate(Integer.BYTES).putInt(field.length).array());
			out.writeBytes(field);
		}
		return sha256Hex(out.toByteArray());
	}

	static String sha256Hex(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("every JDK ships SHA-256", e);
		}
	}

	static void requireSuite(String suite) throws GeneralSecurityException {
		if (!SUITE.equals(suite)) {
			String shown = suite == null ? "null" : suite;
			if (shown.length() > 64) shown = shown.substring(0, 64) + "...";
			throw new GeneralSecurityException("unknown signing suite '" + shown + "'; only " + SUITE + " exists");
		}
	}

	static boolean isP384(ECParameterSpec params) {
		return params.getCurve().equals(P384.getCurve()) && params.getGenerator().equals(P384.getGenerator())
				&& params.getOrder().equals(P384.getOrder()) && params.getCofactor() == P384.getCofactor();
	}

	/** True only when both halves verify over {@code message}; a malformed signature is a false, never an exception. */
	public boolean verify(byte[] message, HybridSignature signature) {
		return verifyClassical(classical, message, signature.classical()) && verifyPq(pq, message, signature.pq());
	}

	public String suite() {
		return SUITE;
	}

	/** 64 lowercase hex characters. */
	public String fingerprint() {
		return fingerprint;
	}

	public byte[] classicalSpki() {
		return classicalSpki.clone();
	}

	public byte[] pqPublicKey() {
		return pqPublicKey.clone();
	}

	private static boolean verifyClassical(ECPublicKey key, byte[] message, byte[] signature) {
		Signature verifier;
		try {
			verifier = Signature.getInstance(CLASSICAL_ALGORITHM);
			verifier.initVerify(key);
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(
					"this JDK cannot verify " + CLASSICAL_ALGORITHM + " with a validated P-384 key", e);
		}
		try {
			verifier.update(message);
			return verifier.verify(signature);
		} catch (SignatureException malformed) {
			return false;
		}
	}

	/** FIPS 204 ML-DSA.Verify with an empty context string (pure, external interface). */
	static boolean verifyPq(MLDSAPublicKeyParameters key, byte[] message, byte[] signature) {
		MLDSASigner verifier = new MLDSASigner();
		verifier.init(false, key);
		verifier.update(message, 0, message.length);
		return verifier.verifySignature(signature);
	}

	private static ECParameterSpec p384() {
		try {
			AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
			parameters.init(new ECGenParameterSpec("secp384r1"));
			return parameters.getParameterSpec(ECParameterSpec.class);
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException("every JDK ships secp384r1", e);
		}
	}
}
