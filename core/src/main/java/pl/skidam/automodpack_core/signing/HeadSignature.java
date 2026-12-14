package pl.skidam.automodpack_core.signing;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import com.google.gson.annotations.SerializedName;

import pl.skidam.automodpack_core.json.ConfigTools;

/**
 * The {@code /head.sig} document: a hybrid signature binding the exact {@code /head} and {@code /journal} bytes, and
 * the TLS leaf of the listener serving this copy, to one signing key. {@link #parse} returns only a document whose
 * fields are canonical and whose two signatures both verify; the caller still compares the fingerprint, the hashes and
 * the leaf with what it trusts and fetched.
 */
public final class HeadSignature {
	public static final int SCHEMA = SignatureEnvelope.SCHEMA;
	private static final String DOCUMENT = "head signature";
	private static final String DOMAIN = "amp-head-sig-v1\n";

	private final HybridPublicKey key;
	private final String headSha256;
	private final String journalSha256;
	private final String tlsLeafSha256;

	private HeadSignature(HybridPublicKey key, String headSha256, String journalSha256, String tlsLeafSha256) {
		this.key = key;
		this.headSha256 = headSha256;
		this.journalSha256 = journalSha256;
		this.tlsLeafSha256 = tlsLeafSha256;
	}

	/** The wire shape; Gson 2.8.9 needs the no-arg constructors and mutable fields. */
	public static final class Fields {
		public int schema;
		public String suite;
		public String fingerprint;
		public SignatureEnvelope.KeyFields keys;
		@SerializedName("head_sha256")
		public String headSha256;
		@SerializedName("journal_sha256")
		public String journalSha256;
		@SerializedName("tls_leaf_sha256")
		public String tlsLeafSha256;
		public SignatureEnvelope.SignatureFields signatures;

		public Fields() {}
	}

	/**
	 * Signs the served {@code head} and {@code journal} bytes for a listener presenting {@code tlsLeafSha256} (empty
	 * where the listener terminates no TLS) and returns the UTF-8 JSON document.
	 */
	public static byte[] sign(HybridSigner signer, byte[] head, byte[] journal, String tlsLeafSha256)
			throws GeneralSecurityException {
		if (!isLeaf(tlsLeafSha256)) {
			throw new GeneralSecurityException("the TLS leaf must be empty or 64 lowercase hex characters");
		}
		HybridPublicKey key = signer.publicKey();
		String headSha256 = sha256Hex(head);
		String journalSha256 = sha256Hex(journal);
		HybridSignature signature = signer
				.sign(payload(key.suite(), key.fingerprint(), headSha256, journalSha256, tlsLeafSha256));

		Fields fields = new Fields();
		fields.schema = SCHEMA;
		fields.suite = key.suite();
		fields.fingerprint = key.fingerprint();
		fields.keys = SignatureEnvelope.keys(key);
		fields.headSha256 = headSha256;
		fields.journalSha256 = journalSha256;
		fields.tlsLeafSha256 = tlsLeafSha256;
		fields.signatures = SignatureEnvelope.signatures(signature);
		return ConfigTools.COMPACT.toJson(fields).getBytes(StandardCharsets.UTF_8);
	}

	/** Parses and verifies one document; throws on any non-canonical field, a fingerprint the keys do not hash to, or a signature that does not verify. */
	public static HeadSignature parse(byte[] json) throws GeneralSecurityException {
		Fields fields = SignatureEnvelope.read(DOCUMENT, json, Fields.class);
		SignatureEnvelope.requireHeader(DOCUMENT, fields.schema, fields.suite, fields.fingerprint);
		SignatureEnvelope.requireHash("head_sha256", fields.headSha256);
		SignatureEnvelope.requireHash("journal_sha256", fields.journalSha256);
		if (!isLeaf(fields.tlsLeafSha256)) {
			throw new GeneralSecurityException("tls_leaf_sha256 must be empty or 64 lowercase hex characters");
		}
		byte[] message = payload(
				fields.suite, fields.fingerprint, fields.headSha256, fields.journalSha256, fields.tlsLeafSha256);
		HybridPublicKey key = SignatureEnvelope
				.verify(DOCUMENT, fields.suite, fields.fingerprint, fields.keys, fields.signatures, message);
		return new HeadSignature(key, fields.headSha256, fields.journalSha256, fields.tlsLeafSha256);
	}

	/** The exact UTF-8 bytes both halves sign. */
	public static byte[] payload(
			String suite,
			String fingerprint,
			String headSha256,
			String journalSha256,
			String tlsLeafSha256) {
		return (DOMAIN + "suite=" + suite + "\nfingerprint=" + fingerprint + "\nhead_sha256=" + headSha256
				+ "\njournal_sha256=" + journalSha256 + "\ntls_leaf_sha256=" + tlsLeafSha256 + "\n")
				.getBytes(StandardCharsets.UTF_8);
	}

	/** Lowercase hex SHA-256, the form every hash field of a signed document carries. */
	public static String sha256Hex(byte[] bytes) {
		return SignatureEnvelope.sha256Hex(bytes);
	}

	public HybridPublicKey key() {
		return key;
	}

	public String fingerprint() {
		return key.fingerprint();
	}

	public String headSha256() {
		return headSha256;
	}

	public String journalSha256() {
		return journalSha256;
	}

	/** The serving listener's leaf, or empty for an export or a listener behind external TLS. */
	public String tlsLeafSha256() {
		return tlsLeafSha256;
	}

	private static boolean isLeaf(String value) {
		return value != null && (value.isEmpty() || SignatureEnvelope.isHash(value));
	}
}
