package pl.skidam.automodpack_core.signing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.StreamSupport;

import org.bouncycastle.crypto.CipherParameters;
import org.bouncycastle.crypto.CryptoException;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;
import org.bouncycastle.crypto.params.MLDSAPublicKeyParameters;
import org.bouncycastle.crypto.params.ParametersWithContext;
import org.bouncycastle.crypto.params.ParametersWithRandom;
import org.bouncycastle.crypto.signers.MLDSASigner;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Official NIST ACVP ML-DSA-65 vectors (FIPS 204, external interface, pure, see the resource's {@code source}) against
 * Bouncy Castle and against the exact sign, verify and seed-expansion paths {@link HybridSigner} ships. Every case with
 * an empty context runs through the production path too, since that is the only context HybridSigner uses.
 */
class MlDsa65AcvpTest {
	private static final HexFormat HEX = HexFormat.of();
	private static final JsonObject VECTORS = vectors();

	@Test
	void keyGenFromSeedMatchesPkEncodeAndSkEncode() throws GeneralSecurityException {
		List<JsonObject> tests = tests(VECTORS.getAsJsonObject("keyGen"));
		assertEquals(2, tests.size());
		for (JsonObject test : tests) {
			byte[] seed = hex(test, "seed");
			MLDSAPrivateKeyParameters key = new MLDSAPrivateKeyParameters(HybridPublicKey.PQ_PARAMETERS, seed);
			assertArrayEquals(hex(test, "pk"), key.getPublicKeyParameters().getEncoded(), "pk of tcId " + tcId(test));
			assertArrayEquals(hex(test, "sk"), key.getEncoded(), "sk of tcId " + tcId(test));
			assertArrayEquals(
					hex(test, "pk"),
					HybridSigner.load(HybridPublicKey.SUITE, freshP384Pkcs8(), seed).publicKey().pqPublicKey(),
					"HybridSigner pk of tcId " + tcId(test));
		}
	}

	@Test
	void sigGenMatchesOfficialSignatures() throws GeneralSecurityException, CryptoException {
		int emptyContextCases = 0;
		for (var group : VECTORS.getAsJsonArray("sigGen")) {
			boolean deterministic = group.getAsJsonObject().get("deterministic").getAsBoolean();
			for (JsonObject test : tests(group.getAsJsonObject())) {
				MLDSAPrivateKeyParameters key = new MLDSAPrivateKeyParameters(
						HybridPublicKey.PQ_PARAMETERS, hex(test, "sk"));
				// FIPS 204 deterministic signing is the hedged algorithm with rnd = 0^32.
				SecureRandom rnd = new FixedRandom(deterministic ? new byte[32] : hex(test, "rnd"));
				byte[] message = hex(test, "message");
				byte[] context = hex(test, "context");
				byte[] expected = hex(test, "signature");

				MLDSASigner signer = new MLDSASigner();
				signer.init(true, new ParametersWithContext(new ParametersWithRandom(key, rnd), context));
				signer.update(message, 0, message.length);
				assertArrayEquals(expected, signer.generateSignature(), "signature of tcId " + tcId(test));
				assertTrue(verify(new ParametersWithContext(key.getPublicKeyParameters(), context), message, expected));

				if (context.length == 0) {
					emptyContextCases++;
					rnd = new FixedRandom(deterministic ? new byte[32] : hex(test, "rnd"));
					assertArrayEquals(
							expected, HybridSigner.signPq(key, rnd, message),
							"HybridSigner signature of tcId " + tcId(test));
					assertTrue(HybridPublicKey.verifyPq(key.getPublicKeyParameters(), message, expected));
				}
			}
		}
		assertEquals(2, emptyContextCases, "tcId 45 (deterministic) and 223 (hedged) carry an empty context");
	}

	@Test
	void sigVerMatchesOfficialVerdicts() {
		List<JsonObject> tests = tests(VECTORS.getAsJsonObject("sigVer"));
		assertEquals(5, tests.size());
		boolean sawEmptyContext = false;
		for (JsonObject test : tests) {
			MLDSAPublicKeyParameters key = new MLDSAPublicKeyParameters(HybridPublicKey.PQ_PARAMETERS, hex(test, "pk"));
			byte[] message = hex(test, "message");
			byte[] context = hex(test, "context");
			byte[] signature = hex(test, "signature");
			boolean expected = test.get("testPassed").getAsBoolean();
			String label = "tcId " + tcId(test) + " (" + test.get("reason").getAsString() + ")";
			assertEquals(expected, verify(new ParametersWithContext(key, context), message, signature), label);
			if (context.length == 0) {
				sawEmptyContext = true;
				assertEquals(expected, HybridPublicKey.verifyPq(key, message, signature), "HybridPublicKey " + label);
			}
		}
		assertTrue(sawEmptyContext, "tcId 40 carries an empty context");
	}

	private static boolean verify(CipherParameters key, byte[] message, byte[] signature) {
		MLDSASigner verifier = new MLDSASigner();
		verifier.init(false, key);
		verifier.update(message, 0, message.length);
		return verifier.verifySignature(signature);
	}

	static byte[] freshP384Pkcs8() throws GeneralSecurityException {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp384r1"));
		return generator.generateKeyPair().getPrivate().getEncoded();
	}

	static JsonObject vectors() {
		try (InputStream in = MlDsa65AcvpTest.class.getResourceAsStream("/acvp/ml-dsa-65-fips204.json")) {
			if (in == null) throw new IllegalStateException("missing /acvp/ml-dsa-65-fips204.json");
			return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		} catch (IOException e) {
			throw new IllegalStateException(e);
		}
	}

	static List<JsonObject> tests(JsonObject group) {
		return StreamSupport.stream(group.getAsJsonArray("tests").spliterator(), false)
				.map(element -> element.getAsJsonObject())
				.toList();
	}

	static byte[] hex(JsonObject test, String field) {
		return HEX.parseHex(test.get(field).getAsString());
	}

	private static int tcId(JsonObject test) {
		return test.get("tcId").getAsInt();
	}

	/** Hands out exactly the vector's 32-byte rnd, the only randomness ML-DSA.Sign draws. */
	private static final class FixedRandom extends SecureRandom {
		private final byte[] value;
		private boolean used;

		FixedRandom(byte[] value) {
			this.value = value.clone();
		}

		@Override
		public void nextBytes(byte[] bytes) {
			assertFalse(used, "ML-DSA.Sign draws rnd once");
			assertEquals(value.length, bytes.length);
			System.arraycopy(value, 0, bytes, 0, value.length);
			used = true;
		}
	}
}
