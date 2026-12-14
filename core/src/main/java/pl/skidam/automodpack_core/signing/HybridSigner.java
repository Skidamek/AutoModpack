package pl.skidam.automodpack_core.signing;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;

import org.bouncycastle.crypto.CryptoException;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.crypto.signers.MLDSASigner;

import pl.skidam.automodpack_core.protocol.EcPublicKeys;

/**
 * A pack-signing identity: an ECDSA P-384 key and an ML-DSA-65 key that sign the same bytes, so a forgery has to break
 * both. Stored as the classical PKCS#8 key and the 32-byte FIPS 204 seed; both public keys are derived on load, and a
 * signer that cannot verify its own signature never leaves {@link #load}.
 */
public final class HybridSigner {
	public static final int PQ_SEED_BYTES = 32;
	private static final byte[] SELF_TEST_MESSAGE = "amp-signing-self-test-v1\n".getBytes(StandardCharsets.UTF_8);
	private static final SecureRandom RANDOM = new SecureRandom();

	private final ECPrivateKey classical;
	private final byte[] pqSeed;
	private final MLDSAPrivateKeyParameters pq;
	private final HybridPublicKey publicKey;

	private HybridSigner(ECPrivateKey classical, byte[] pqSeed, MLDSAPrivateKeyParameters pq,
			HybridPublicKey publicKey) {
		this.classical = classical;
		this.pqSeed = pqSeed;
		this.pq = pq;
		this.publicKey = publicKey;
	}

	/** A fresh identity: a random P-384 key and a CSPRNG ML-DSA-65 seed. */
	public static HybridSigner generate() throws GeneralSecurityException {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp384r1"), RANDOM);
		byte[] seed = new byte[PQ_SEED_BYTES];
		RANDOM.nextBytes(seed);
		return load(HybridPublicKey.SUITE, generator.generateKeyPair().getPrivate().getEncoded(), seed);
	}

	/** Rebuilds a stored identity, deriving both public keys and running a sign-and-verify self-test; throws on anything else. */
	public static HybridSigner load(String suite, byte[] classicalPkcs8, byte[] pqSeed)
			throws GeneralSecurityException {
		HybridPublicKey.requireSuite(suite);
		if (pqSeed.length != PQ_SEED_BYTES) {
			throw new GeneralSecurityException(
					"the ML-DSA-65 seed is " + pqSeed.length + " bytes, not " + PQ_SEED_BYTES);
		}
		PrivateKey key;
		try {
			key = KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(classicalPkcs8));
		} catch (InvalidKeySpecException e) {
			throw new GeneralSecurityException("the classical key is not an EC PKCS#8 private key", e);
		}
		if (!(key instanceof ECPrivateKey ec) || !HybridPublicKey.isP384(ec.getParams())) {
			throw new GeneralSecurityException("the classical key is not on curve P-384 (secp384r1)");
		}
		byte[] seed = pqSeed.clone();
		MLDSAPrivateKeyParameters pq = new MLDSAPrivateKeyParameters(HybridPublicKey.PQ_PARAMETERS, seed);
		HybridPublicKey publicKey = HybridPublicKey.parse(
				HybridPublicKey.SUITE, EcPublicKeys.derive(ec).getEncoded(), pq.getPublicKeyParameters().getEncoded());
		HybridSigner signer = new HybridSigner(ec, seed, pq, publicKey);
		signer.selfTest();
		return signer;
	}

	/** Signs {@code message} with both keys. ECDSA and ML-DSA both draw fresh randomness (FIPS 204 hedged signing). */
	public HybridSignature sign(byte[] message) throws GeneralSecurityException {
		Signature ecdsa = Signature.getInstance(HybridPublicKey.CLASSICAL_ALGORITHM);
		ecdsa.initSign(classical, RANDOM);
		ecdsa.update(message);
		return new HybridSignature(ecdsa.sign(), signPq(pq, RANDOM, message));
	}

	/** FIPS 204 ML-DSA.Sign with an empty context string (pure, external interface), hedged with {@code random}. */
	static byte[] signPq(MLDSAPrivateKeyParameters key, SecureRandom random, byte[] message)
			throws GeneralSecurityException {
		MLDSASigner signer = new MLDSASigner();
		signer.init(true, new ParametersWithRandom(key, random));
		signer.update(message, 0, message.length);
		try {
			return signer.generateSignature();
		} catch (CryptoException e) {
			throw new GeneralSecurityException("ML-DSA-65 signing failed", e);
		}
	}

	private void selfTest() throws GeneralSecurityException {
		if (!publicKey.verify(SELF_TEST_MESSAGE, sign(SELF_TEST_MESSAGE))) {
			throw new GeneralSecurityException("the signing key failed its sign-and-verify self-test");
		}
	}

	public HybridPublicKey publicKey() {
		return publicKey;
	}

	public String fingerprint() {
		return publicKey.fingerprint();
	}

	/** The classical private key as PKCS#8 DER, for the key file. */
	public byte[] classicalPkcs8() {
		return classical.getEncoded();
	}

	/** The 32-byte FIPS 204 ML-DSA-65 seed, for the key file. */
	public byte[] pqSeed() {
		return pqSeed.clone();
	}
}
