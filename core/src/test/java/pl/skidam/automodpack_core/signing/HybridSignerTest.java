package pl.skidam.automodpack_core.signing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

class HybridSignerTest {
	private static final HexFormat HEX = HexFormat.of();
	private static final byte[] MESSAGE = "amp-head-sig-v1\nsuite=ecdsa-p384+ml-dsa-65\n"
			.getBytes(StandardCharsets.UTF_8);

	// Golden inputs: a P-384 key from OpenSSL 4.1.1 (`genpkey ec_paramgen_curve:P-384`) re-wrapped as PKCS#8 without its
	// optional public key, so the public point must be derived; GOLDEN_SPKI is OpenSSL's `pkey -pubout` of the same key.
	// The ML-DSA-65 seed and public key are ACVP keyGen tcId 26. GOLDEN_FINGERPRINT was computed independently with
	// Python hashlib from the wire format in the plan, not with this code.
	private static final byte[] GOLDEN_PKCS8 = HEX.parseHex(
			"304e020100301006072a8648ce3d020106052b810400220437303502010104303feb8ce1e1712a49d488447ba33a4e369ce21e532a5a63b3362a9903b0b0daf824652b34fd06f7c723842c03538db96c");
	private static final byte[] GOLDEN_SPKI = HEX.parseHex(
			"3076301006072a8648ce3d020106052b81040022036200042e226e4212a4c5770fb96fa052e102e9111e56adc58d3ee48ecb37da78eb905cf86e9a8abad5aca57dcee9ce805925426becbd01a9d819d251a5efc28a986b5e0e035639d1c02cb18f88eb703c42e1c83e6d925b55deb3d8f205460e629d728d");
	private static final String GOLDEN_FINGERPRINT = "291cdf8a41f54472fcbdcb82c3adc854e78ecc0f8c339ca4d0df4b6f8904dab0";

	@Test
	void goldenFingerprint() throws GeneralSecurityException {
		JsonObject tc26 = MlDsa65AcvpTest.tests(MlDsa65AcvpTest.vectors().getAsJsonObject("keyGen")).get(0);
		assertEquals(26, tc26.get("tcId").getAsInt());
		byte[] pqPublicKey = MlDsa65AcvpTest.hex(tc26, "pk");

		assertEquals(GOLDEN_FINGERPRINT, HybridPublicKey.fingerprint(HybridPublicKey.SUITE, GOLDEN_SPKI, pqPublicKey));
		HybridSigner signer = HybridSigner.load(HybridPublicKey.SUITE, GOLDEN_PKCS8, MlDsa65AcvpTest.hex(tc26, "seed"));
		assertArrayEquals(GOLDEN_SPKI, signer.publicKey().classicalSpki());
		assertArrayEquals(pqPublicKey, signer.publicKey().pqPublicKey());
		assertEquals(GOLDEN_FINGERPRINT, signer.fingerprint());
		assertEquals(
				GOLDEN_FINGERPRINT,
				HybridPublicKey.parse(HybridPublicKey.SUITE, GOLDEN_SPKI, pqPublicKey).fingerprint());
	}

	@Test
	void roundTripSurvivesReload() throws GeneralSecurityException {
		HybridSigner signer = HybridSigner.generate();
		assertTrue(signer.fingerprint().matches("[0-9a-f]{64}"));
		assertEquals(HybridPublicKey.PQ_PUBLIC_KEY_BYTES, signer.publicKey().pqPublicKey().length);
		HybridSignature signature = signer.sign(MESSAGE);
		assertTrue(signer.publicKey().verify(MESSAGE, signature));

		HybridSigner reloaded = HybridSigner.load(HybridPublicKey.SUITE, signer.classicalPkcs8(), signer.pqSeed());
		assertArrayEquals(signer.publicKey().classicalSpki(), reloaded.publicKey().classicalSpki());
		assertArrayEquals(signer.publicKey().pqPublicKey(), reloaded.publicKey().pqPublicKey());
		assertEquals(signer.fingerprint(), reloaded.fingerprint());
		assertTrue(reloaded.publicKey().verify(MESSAGE, signature));
		assertTrue(signer.publicKey().verify(MESSAGE, reloaded.sign(MESSAGE)));

		HybridPublicKey pinned = HybridPublicKey.parsePinned(
				signer.fingerprint(), HybridPublicKey.SUITE, signer.publicKey().classicalSpki(),
				signer.publicKey().pqPublicKey());
		assertTrue(pinned.verify(MESSAGE, signature));
	}

	@Test
	void loadRejectsAnythingButTheSuiteKeys() throws GeneralSecurityException {
		HybridSigner signer = HybridSigner.generate();
		byte[] pkcs8 = signer.classicalPkcs8();
		byte[] seed = signer.pqSeed();
		assertThrows(GeneralSecurityException.class, () -> HybridSigner.load("ed25519+ml-dsa-65", pkcs8, seed));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridSigner.load(HybridPublicKey.SUITE, pkcs8, Arrays.copyOf(seed, 31)));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridSigner.load(HybridPublicKey.SUITE, pkcs8, Arrays.copyOf(seed, 33)));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridSigner.load(HybridPublicKey.SUITE, ecPkcs8("secp256r1"), seed));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridSigner.load(HybridPublicKey.SUITE, rsaKeys().getPrivate().getEncoded(), seed));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridSigner.load(HybridPublicKey.SUITE, new byte[]{0x30, 0x00}, seed));
	}

	@Test
	void tamperingAnySingleFieldFailsVerification() throws GeneralSecurityException {
		HybridSigner signer = HybridSigner.generate();
		HybridSigner other = HybridSigner.generate();
		HybridPublicKey key = signer.publicKey();
		HybridSignature signature = signer.sign(MESSAGE);
		assertTrue(key.verify(MESSAGE, signature));

		assertFalse(
				key.verify(MESSAGE, new HybridSignature(flip(signature.classical(), 40), signature.pq())),
				"classical signature");
		assertFalse(
				key.verify(MESSAGE, new HybridSignature(signature.classical(), flip(signature.pq(), 1000))),
				"pq signature");
		assertFalse(key.verify(flip(MESSAGE, 3), signature), "message");
		assertFalse(
				key.verify(MESSAGE, new HybridSignature(other.sign(MESSAGE).classical(), signature.pq())),
				"classical half from another key");
		assertFalse(
				key.verify(MESSAGE, new HybridSignature(signature.classical(), other.sign(MESSAGE).pq())),
				"pq half from another key");
		assertFalse(key.verify(MESSAGE, new HybridSignature(new byte[0], signature.pq())), "empty classical signature");
		assertFalse(
				key.verify(MESSAGE, new HybridSignature(signature.classical(), Arrays.copyOf(signature.pq(), 100))),
				"truncated pq signature");

		HybridPublicKey swappedClassical = HybridPublicKey
				.parse(HybridPublicKey.SUITE, other.publicKey().classicalSpki(), key.pqPublicKey());
		assertFalse(swappedClassical.verify(MESSAGE, signature), "classical public key");
		assertNotEquals(key.fingerprint(), swappedClassical.fingerprint());
		HybridPublicKey swappedPq = HybridPublicKey
				.parse(HybridPublicKey.SUITE, key.classicalSpki(), other.publicKey().pqPublicKey());
		assertFalse(swappedPq.verify(MESSAGE, signature), "pq public key");
		assertNotEquals(key.fingerprint(), swappedPq.fingerprint());
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridPublicKey.parsePinned(
						key.fingerprint(), HybridPublicKey.SUITE, key.classicalSpki(),
						other.publicKey().pqPublicKey()));

		assertThrows(
				GeneralSecurityException.class,
				() -> HybridPublicKey.parse("ecdsa-p384+ml-dsa-87", key.classicalSpki(), key.pqPublicKey()), "suite");
		assertThrows(
				GeneralSecurityException.class, () -> HybridPublicKey.parse("", key.classicalSpki(), key.pqPublicKey()),
				"empty suite");
		assertNotEquals(
				key.fingerprint(),
				HybridPublicKey.fingerprint("ecdsa-p384+ml-dsa-87", key.classicalSpki(), key.pqPublicKey()),
				"the fingerprint commits to the suite");
	}

	@Test
	void pqPublicKeyMustBeExactlyPkEncodeLength() throws GeneralSecurityException {
		HybridPublicKey key = HybridSigner.generate().publicKey();
		byte[] pq = key.pqPublicKey();
		assertThrows(
				GeneralSecurityException.class, () -> HybridPublicKey
						.parse(HybridPublicKey.SUITE, key.classicalSpki(), Arrays.copyOf(pq, pq.length - 1)));
		assertThrows(
				GeneralSecurityException.class, () -> HybridPublicKey
						.parse(HybridPublicKey.SUITE, key.classicalSpki(), Arrays.copyOf(pq, pq.length + 1)));
		assertThrows(
				GeneralSecurityException.class,
				() -> HybridPublicKey.parse(HybridPublicKey.SUITE, key.classicalSpki(), new byte[0]));
	}

	@Test
	void nonCanonicalClassicalSpkiIsRejected() throws GeneralSecurityException {
		byte[] pq = HybridSigner.generate().publicKey().pqPublicKey();
		assertDoesNotThrow(() -> HybridPublicKey.parse(HybridPublicKey.SUITE, GOLDEN_SPKI, pq));
		assertEquals(0x76, GOLDEN_SPKI[1], "short-form outer length");

		byte[] trailing = Arrays.copyOf(GOLDEN_SPKI, GOLDEN_SPKI.length + 1);
		byte[] longFormLength = concat(
				new byte[]{0x30, (byte) 0x81, 0x76}, Arrays.copyOfRange(GOLDEN_SPKI, 2, GOLDEN_SPKI.length));
		// 03 32 00 || (02|03 by y parity) || X: the same P-384 point in SEC1 compressed form.
		byte[] x = Arrays.copyOfRange(GOLDEN_SPKI, 24, 72);
		byte prefix = (byte) ((GOLDEN_SPKI[GOLDEN_SPKI.length - 1] & 1) == 0 ? 0x02 : 0x03);
		byte[] compressed = concat(
				new byte[]{0x30, 0x46}, Arrays.copyOfRange(GOLDEN_SPKI, 2, 20), new byte[]{0x03, 0x32, 0x00, prefix},
				x);
		byte[] offCurve = GOLDEN_SPKI.clone();
		offCurve[offCurve.length - 1] ^= 1;
		byte[] p256 = ecSpki("secp256r1");
		byte[] p521 = ecSpki("secp521r1");
		byte[] rsa = rsaKeys().getPublic().getEncoded();

		for (byte[] spki : new byte[][]{trailing, longFormLength, compressed, offCurve, p256, p521, rsa, new byte[0],
				Arrays.copyOf(GOLDEN_SPKI, 60)}) {
			assertThrows(
					GeneralSecurityException.class, () -> HybridPublicKey.parse(HybridPublicKey.SUITE, spki, pq),
					HEX.formatHex(spki));
		}
	}

	private static byte[] flip(byte[] bytes, int index) {
		byte[] copy = bytes.clone();
		copy[index] ^= 0x01;
		return copy;
	}

	private static byte[] concat(byte[]... parts) {
		int length = Arrays.stream(parts).mapToInt(part -> part.length).sum();
		byte[] out = new byte[length];
		int offset = 0;
		for (byte[] part : parts) {
			System.arraycopy(part, 0, out, offset, part.length);
			offset += part.length;
		}
		return out;
	}

	private static byte[] ecPkcs8(String curve) throws GeneralSecurityException {
		return ecKeys(curve).getPrivate().getEncoded();
	}

	private static byte[] ecSpki(String curve) throws GeneralSecurityException {
		return ecKeys(curve).getPublic().getEncoded();
	}

	private static KeyPair ecKeys(String curve) throws GeneralSecurityException {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec(curve));
		return generator.generateKeyPair();
	}

	private static KeyPair rsaKeys() throws GeneralSecurityException {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
		generator.initialize(2048);
		return generator.generateKeyPair();
	}
}
