package pl.skidam.automodpack_core.signing;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

import com.google.gson.JsonParseException;

import pl.skidam.automodpack_core.json.ConfigTools;

/**
 * What every signed document shares: the schema, the suite, the fingerprint, both public keys and both signatures,
 * all base64url without padding. Each document adds its own hash fields and signs its own domain-prefixed payload.
 */
public final class SignatureEnvelope {
	static final int SCHEMA = 1;
	private static final Base64.Encoder BASE64URL = Base64.getUrlEncoder().withoutPadding();
	private static final Base64.Decoder BASE64URL_DECODER = Base64.getUrlDecoder();

	private SignatureEnvelope() {}

	/** The wire fields every signed document carries; Gson 2.8.9 needs the no-arg constructor and mutable fields. */
	public abstract static class Fields {
		public int schema;
		public String suite;
		public String fingerprint;
		public KeyFields keys;
		public SignatureFields signatures;
	}

	/** The wire shape of both public keys; Gson 2.8.9 needs the no-arg constructor and mutable fields. */
	public static final class KeyFields {
		public String classical;
		public String pq;

		public KeyFields() {}
	}

	/** The wire shape of both signature halves. */
	public static final class SignatureFields {
		public String classical;
		public String pq;

		public SignatureFields() {}
	}

	/** Signs {@code payload}, fills the envelope around a document's own hashes, and returns its UTF-8 JSON. */
	static byte[] seal(HybridSigner signer, Fields fields, byte[] payload) throws GeneralSecurityException {
		HybridPublicKey key = signer.publicKey();
		HybridSignature signature = signer.sign(payload);
		fields.schema = SCHEMA;
		fields.suite = key.suite();
		fields.fingerprint = key.fingerprint();
		fields.keys = new KeyFields();
		fields.keys.classical = BASE64URL.encodeToString(key.classicalSpki());
		fields.keys.pq = BASE64URL.encodeToString(key.pqPublicKey());
		fields.signatures = new SignatureFields();
		fields.signatures.classical = BASE64URL.encodeToString(signature.classical());
		fields.signatures.pq = BASE64URL.encodeToString(signature.pq());
		return ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8);
	}

	static <T extends Fields> T read(String document, byte[] json, Class<T> shape) throws GeneralSecurityException {
		T fields;
		try {
			fields = ConfigTools.COMPACT.fromJson(new String(json, StandardCharsets.UTF_8), shape);
		} catch (JsonParseException | IllegalStateException malformed) {
			throw new GeneralSecurityException(
					"the " + document + " is not valid JSON of the expected shape", malformed);
		}
		if (fields == null) throw new GeneralSecurityException("the " + document + " is empty");
		requireHeader(document, fields);
		return fields;
	}

	/** Checks the envelope's own fields before a document reads its hashes; the suite is the only one a payload embeds verbatim. */
	private static void requireHeader(String document, Fields fields) throws GeneralSecurityException {
		if (fields.schema != SCHEMA) {
			throw new GeneralSecurityException("unknown " + document + " schema " + fields.schema + "; only " + SCHEMA);
		}
		HybridPublicKey.requireSuite(fields.suite);
		requireHash("fingerprint", fields.fingerprint);
	}

	/** Returns the key the fingerprint pins once both halves verify {@code payload}; throws otherwise. */
	static HybridPublicKey verify(String document, Fields fields, byte[] payload) throws GeneralSecurityException {
		if (fields.keys == null || fields.signatures == null) {
			throw new GeneralSecurityException("the " + document + " has no keys or no signatures");
		}
		HybridPublicKey key = HybridPublicKey.parsePinned(
				fields.fingerprint, fields.suite, decode("keys.classical", fields.keys.classical),
				decode("keys.pq", fields.keys.pq));
		HybridSignature signature = new HybridSignature(
				decode("signatures.classical", fields.signatures.classical),
				decode("signatures.pq", fields.signatures.pq));
		if (!key.verify(payload, signature)) {
			throw new GeneralSecurityException("the " + document + " does not verify under key " + key.fingerprint());
		}
		return key;
	}

	static void requireHash(String name, String value) throws GeneralSecurityException {
		if (!isHash(value)) throw new GeneralSecurityException(name + " must be 64 lowercase hex characters");
	}

	static boolean isHash(String value) {
		if (value == null || value.length() != 64) return false;
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if ((c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
		}
		return true;
	}

	private static byte[] decode(String name, String value) throws GeneralSecurityException {
		if (value == null) throw new GeneralSecurityException(name + " is missing");
		// The URL decoder accepts padding and non-zero trailing bits; the wire form has neither, so one encoding means one document.
		if (value.indexOf('=') >= 0) throw new GeneralSecurityException(name + " must be base64url without padding");
		byte[] decoded;
		try {
			decoded = BASE64URL_DECODER.decode(value);
		} catch (IllegalArgumentException e) {
			throw new GeneralSecurityException(name + " is not base64url", e);
		}
		if (!BASE64URL.encodeToString(decoded).equals(value)) {
			throw new GeneralSecurityException(name + " is not canonical base64url without padding");
		}
		return decoded;
	}
}
