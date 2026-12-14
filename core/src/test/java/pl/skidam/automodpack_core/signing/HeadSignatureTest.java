package pl.skidam.automodpack_core.signing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.Locale;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

class HeadSignatureTest {
	private static final byte[] HEAD = "{\"seq\":3}".getBytes(StandardCharsets.UTF_8);
	private static final byte[] JOURNAL = "{\"seq\":1}\n{\"seq\":2}\n".getBytes(StandardCharsets.UTF_8);
	private static final String LEAF = "ab".repeat(32);

	private static HybridSigner signer;
	private static byte[] signed;

	@BeforeAll
	static void sign() throws GeneralSecurityException {
		signer = HybridSigner.generate();
		signed = HeadSignature.sign(signer, HEAD, JOURNAL, LEAF);
	}

	@Test
	void payloadIsThePlanBytesExactly() {
		String fingerprint = "0123456789abcdef".repeat(4);
		String head = "1".repeat(64);
		String journal = "2".repeat(64);
		assertArrayEquals(
				("amp-head-sig-v1\nsuite=ecdsa-p384+ml-dsa-65\nfingerprint=" + fingerprint + "\nhead_sha256=" + head
						+ "\njournal_sha256=" + journal + "\ntls_leaf_sha256=\n").getBytes(StandardCharsets.UTF_8),
				HeadSignature.payload("ecdsa-p384+ml-dsa-65", fingerprint, head, journal, ""));
	}

	@Test
	void signedDocumentRoundTripsAndBothHalvesSignThePayload() throws GeneralSecurityException {
		HeadSignature parsed = HeadSignature.parse(signed);
		assertEquals(signer.fingerprint(), parsed.fingerprint());
		assertEquals(HeadSignature.sha256Hex(HEAD), parsed.headSha256());
		assertEquals(HeadSignature.sha256Hex(JOURNAL), parsed.journalSha256());
		assertEquals(LEAF, parsed.tlsLeafSha256());

		JsonObject json = json(signed);
		assertEquals(1, json.get("schema").getAsInt());
		assertEquals("ecdsa-p384+ml-dsa-65", json.get("suite").getAsString());
		assertEquals(
				"e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
				HeadSignature.sha256Hex(new byte[0]), "lowercase hex SHA-256");
		byte[] payload = HeadSignature.payload(
				HybridPublicKey.SUITE, signer.fingerprint(), parsed.headSha256(), parsed.journalSha256(), LEAF);
		HybridSignature signature = new HybridSignature(
				Base64.getUrlDecoder().decode(json.getAsJsonObject("signatures").get("classical").getAsString()),
				Base64.getUrlDecoder().decode(json.getAsJsonObject("signatures").get("pq").getAsString()));
		assertTrue(signer.publicKey().verify(payload, signature));
		for (String group : new String[]{"keys", "signatures"}) {
			for (String half : new String[]{"classical", "pq"}) {
				String value = json.getAsJsonObject(group).get(half).getAsString();
				assertTrue(value.matches("[A-Za-z0-9_-]+"), group + "." + half + " is base64url without padding");
			}
		}
		assertArrayEquals(
				signer.publicKey().pqPublicKey(),
				Base64.getUrlDecoder().decode(json.getAsJsonObject("keys").get("pq").getAsString()));
	}

	@Test
	void emptyLeafIsAccepted() throws GeneralSecurityException {
		assertEquals("", HeadSignature.parse(HeadSignature.sign(signer, HEAD, JOURNAL, "")).tlsLeafSha256());
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.sign(signer, HEAD, JOURNAL, "AB".repeat(32)));
	}

	@Test
	void everyNonCanonicalOrForgedFieldIsRefused() throws GeneralSecurityException {
		HybridSigner other = HybridSigner.generate();
		JsonObject foreign = json(HeadSignature.sign(other, HEAD, JOURNAL, LEAF));
		rejects(json -> json.addProperty("schema", 2));
		rejects(json -> json.remove("schema"));
		rejects(json -> json.addProperty("suite", "ed25519+ml-dsa-65"));
		rejects(
				json -> json.addProperty(
						"head_sha256", HeadSignature.sha256Hex("forged".getBytes(StandardCharsets.UTF_8))));
		rejects(json -> json.addProperty("journal_sha256", "1".repeat(64)));
		rejects(json -> json.addProperty("tls_leaf_sha256", "cd".repeat(32)));
		rejects(json -> json.addProperty("tls_leaf_sha256", ""));
		rejects(
				json -> json
						.addProperty("head_sha256", json.get("head_sha256").getAsString().toUpperCase(Locale.ROOT)));
		rejects(json -> json.addProperty("head_sha256", "1".repeat(63)));
		rejects(json -> json.remove("tls_leaf_sha256"));
		rejects(json -> json.addProperty("fingerprint", foreign.get("fingerprint").getAsString()));
		rejects(json -> json.add("keys", foreign.get("keys")));
		rejects(json -> json.add("signatures", foreign.get("signatures")));
		rejects(json -> json.getAsJsonObject("signatures").add("pq", foreign.getAsJsonObject("signatures").get("pq")));
		rejects(
				json -> json.getAsJsonObject("keys")
						.addProperty("pq", json.getAsJsonObject("keys").get("pq").getAsString() + "=="));
		// 1952 bytes mod 3 == 2, so the last base64url char of keys.pq has 2 unused low bits; setting them yields a non-canonical spelling.
		rejects(json -> {
			String pq = json.getAsJsonObject("keys").get("pq").getAsString();
			String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
			char last = pq.charAt(pq.length() - 1);
			char alt = alphabet.charAt(alphabet.indexOf(last) ^ 1);
			json.getAsJsonObject("keys").addProperty("pq", pq.substring(0, pq.length() - 1) + alt);
		});
		rejects(json -> json.getAsJsonObject("keys").addProperty("classical", "not+base64url/"));
		rejects(json -> json.getAsJsonObject("signatures").addProperty("classical", "AAAA"));
		rejects(json -> json.remove("keys"));
		rejects(json -> json.getAsJsonObject("signatures").remove("pq"));
		assertThrows(
				GeneralSecurityException.class, () -> HeadSignature.parse("not json".getBytes(StandardCharsets.UTF_8)));
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse(new byte[0]));
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse("[1]".getBytes(StandardCharsets.UTF_8)));
	}

	private static void rejects(Consumer<JsonObject> tamper) {
		JsonObject json = json(signed);
		tamper.accept(json);
		byte[] tampered = json.toString().getBytes(StandardCharsets.UTF_8);
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse(tampered), json.toString());
	}

	private static JsonObject json(byte[] document) {
		return JsonParser.parseString(new String(document, StandardCharsets.UTF_8)).getAsJsonObject();
	}
}
