package pl.skidam.automodpack_core.signing;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import com.google.gson.annotations.SerializedName;

/**
 * The {@code /advertise.sig} document: a hybrid signature over the exact {@code /advertise} bytes served. It carries no
 * TLS leaf, so it binds no lane; {@link #parse} returns only a canonical document whose two signatures both verify,
 * and the caller still compares the fingerprint with its pin and the hash with the bytes it fetched.
 */
public final class AdvertiseSignature {
	private static final String DOCUMENT = "advertise signature";
	private static final String DOMAIN = "amp-advertise-sig-v1\n";

	private final HybridPublicKey key;
	private final String advertiseSha256;

	private AdvertiseSignature(HybridPublicKey key, String advertiseSha256) {
		this.key = key;
		this.advertiseSha256 = advertiseSha256;
	}

	/** The wire shape; Gson 2.8.9 needs the no-arg constructor and mutable fields. */
	public static final class Fields extends SignatureEnvelope.Fields {
		@SerializedName("advertise_sha256")
		public String advertiseSha256;

		public Fields() {}
	}

	/** Signs the served {@code advertise} bytes and returns the UTF-8 JSON document. */
	public static byte[] sign(HybridSigner signer, byte[] advertise) throws GeneralSecurityException {
		HybridPublicKey key = signer.publicKey();
		Fields fields = new Fields();
		fields.advertiseSha256 = HybridPublicKey.sha256Hex(advertise);
		return SignatureEnvelope.seal(signer, fields, payload(key.suite(), key.fingerprint(), fields.advertiseSha256));
	}

	/** Parses and verifies one document; throws on any non-canonical field, a fingerprint the keys do not hash to, or a signature that does not verify. */
	public static AdvertiseSignature parse(byte[] json) throws GeneralSecurityException {
		Fields fields = SignatureEnvelope.read(DOCUMENT, json, Fields.class);
		SignatureEnvelope.requireHash("advertise_sha256", fields.advertiseSha256);
		byte[] message = payload(fields.suite, fields.fingerprint, fields.advertiseSha256);
		HybridPublicKey key = SignatureEnvelope.verify(DOCUMENT, fields, message);
		return new AdvertiseSignature(key, fields.advertiseSha256);
	}

	/** The exact UTF-8 bytes both halves sign. */
	public static byte[] payload(String suite, String fingerprint, String advertiseSha256) {
		return (DOMAIN + "suite=" + suite + "\nfingerprint=" + fingerprint + "\nadvertise_sha256=" + advertiseSha256
				+ "\n").getBytes(StandardCharsets.UTF_8);
	}

	public HybridPublicKey key() {
		return key;
	}

	public String fingerprint() {
		return key.fingerprint();
	}

	public String advertiseSha256() {
		return advertiseSha256;
	}
}
