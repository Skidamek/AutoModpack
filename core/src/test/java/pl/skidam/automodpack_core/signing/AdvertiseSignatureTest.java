package pl.skidam.automodpack_core.signing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class AdvertiseSignatureTest {
	private static final byte[] ADVERTISE = "{\"contract\":3,\"mcVersion\":\"1.21.1\",\"loader\":\"fabric\"}"
			.getBytes(StandardCharsets.UTF_8);

	private static HybridSigner signer;
	private static byte[] signed;

	@BeforeAll
	static void sign() throws GeneralSecurityException {
		signer = HybridSigner.generate();
		signed = AdvertiseSignature.sign(signer, ADVERTISE);
	}

	@Test
	void payloadIsThePlanBytesExactly() {
		String fingerprint = "0123456789abcdef".repeat(4);
		String advertise = "3".repeat(64);
		assertArrayEquals(
				("amp-advertise-sig-v1\nsuite=ecdsa-p384+ml-dsa-65\nfingerprint=" + fingerprint + "\nadvertise_sha256="
						+ advertise + "\n").getBytes(StandardCharsets.UTF_8),
				AdvertiseSignature.payload("ecdsa-p384+ml-dsa-65", fingerprint, advertise));
	}

	@Test
	void signedDocumentRoundTripsWithExactlyTheEnvelopeAndOneHash() throws GeneralSecurityException {
		AdvertiseSignature parsed = AdvertiseSignature.parse(signed);
		assertEquals(signer.fingerprint(), parsed.fingerprint());
		assertEquals(HeadSignature.sha256Hex(ADVERTISE), parsed.advertiseSha256());

		JsonObject json = json(signed);
		assertEquals(
				Set.of("schema", "suite", "fingerprint", "keys", "advertise_sha256", "signatures"), json.keySet(),
				"no leaf, no counter, no head fields");
		assertEquals(1, json.get("schema").getAsInt());
		assertEquals(HybridPublicKey.SUITE, json.get("suite").getAsString());
		HybridSignature signature = new HybridSignature(
				Base64.getUrlDecoder().decode(json.getAsJsonObject("signatures").get("classical").getAsString()),
				Base64.getUrlDecoder().decode(json.getAsJsonObject("signatures").get("pq").getAsString()));
		assertTrue(
				signer.publicKey()
						.verify(
								AdvertiseSignature
										.payload(HybridPublicKey.SUITE, signer.fingerprint(), parsed.advertiseSha256()),
								signature),
				"both halves sign the advertise payload");
		for (String group : new String[]{"keys", "signatures"}) {
			for (String half : new String[]{"classical", "pq"}) {
				String value = json.getAsJsonObject(group).get(half).getAsString();
				assertTrue(value.matches("[A-Za-z0-9_-]+"), group + "." + half + " is base64url without padding");
			}
		}
	}

	@Test
	void theTwoDocumentsAreDomainSeparated() throws GeneralSecurityException {
		byte[] head = HeadSignature.sign(signer, ADVERTISE, ADVERTISE, "");
		assertThrows(GeneralSecurityException.class, () -> AdvertiseSignature.parse(head));
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse(signed));

		// A splice that carries every field either document reads still fails: each signature covers only its own domain.
		JsonObject both = json(signed);
		both.addProperty("head_sha256", HeadSignature.sha256Hex(ADVERTISE));
		both.addProperty("journal_sha256", HeadSignature.sha256Hex(ADVERTISE));
		both.addProperty("tls_leaf_sha256", "");
		byte[] spliced = both.toString().getBytes(StandardCharsets.UTF_8);
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse(spliced));
		JsonObject reverse = json(head);
		reverse.addProperty("advertise_sha256", HeadSignature.sha256Hex(ADVERTISE));
		byte[] reversed = reverse.toString().getBytes(StandardCharsets.UTF_8);
		assertThrows(GeneralSecurityException.class, () -> AdvertiseSignature.parse(reversed));
	}

	@Test
	void everyNonCanonicalOrForgedFieldIsRefused() throws GeneralSecurityException {
		JsonObject foreign = json(AdvertiseSignature.sign(HybridSigner.generate(), ADVERTISE));
		rejects(json -> json.addProperty("schema", 2));
		rejects(json -> json.remove("schema"));
		rejects(json -> json.addProperty("suite", "ed25519+ml-dsa-65"));
		rejects(json -> json.remove("suite"));
		rejects(json -> json.addProperty("fingerprint", foreign.get("fingerprint").getAsString()));
		rejects(json -> json.remove("fingerprint"));
		rejects(json -> json.add("keys", foreign.get("keys")));
		rejects(
				json -> json.getAsJsonObject("keys")
						.add("classical", foreign.getAsJsonObject("keys").get("classical")));
		rejects(json -> json.add("signatures", foreign.get("signatures")));
		rejects(json -> json.getAsJsonObject("signatures").add("pq", foreign.getAsJsonObject("signatures").get("pq")));
		rejects(
				json -> json.addProperty(
						"advertise_sha256", HeadSignature.sha256Hex("forged".getBytes(StandardCharsets.UTF_8))));
		rejects(
				json -> json.addProperty(
						"advertise_sha256", json.get("advertise_sha256").getAsString().toUpperCase(Locale.ROOT)));
		rejects(json -> json.addProperty("advertise_sha256", "1".repeat(63)));
		rejects(json -> json.remove("advertise_sha256"));
		rejects(
				json -> json.getAsJsonObject("signatures")
						.addProperty(
								"classical", json.getAsJsonObject("signatures").get("classical").getAsString() + "="));
		rejects(json -> json.getAsJsonObject("keys").addProperty("classical", "not+base64url/"));
		rejects(json -> json.remove("keys"));
		rejects(json -> json.getAsJsonObject("signatures").remove("pq"));
		assertThrows(
				GeneralSecurityException.class,
				() -> AdvertiseSignature.parse("not json".getBytes(StandardCharsets.UTF_8)));
		assertThrows(GeneralSecurityException.class, () -> AdvertiseSignature.parse(new byte[0]));
		assertThrows(
				GeneralSecurityException.class, () -> AdvertiseSignature.parse("[1]".getBytes(StandardCharsets.UTF_8)));
	}

	private static void rejects(Consumer<JsonObject> tamper) {
		JsonObject json = json(signed);
		tamper.accept(json);
		byte[] tampered = json.toString().getBytes(StandardCharsets.UTF_8);
		assertThrows(GeneralSecurityException.class, () -> AdvertiseSignature.parse(tampered), json.toString());
	}

	private static JsonObject json(byte[] document) {
		return JsonParser.parseString(new String(document, StandardCharsets.UTF_8)).getAsJsonObject();
	}
}
