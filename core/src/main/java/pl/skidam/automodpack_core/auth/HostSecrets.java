package pl.skidam.automodpack_core.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/**
 * An immutable snapshot of the host secrets document. The request thread only ever reads this object, so validation
 * performs no file IO and takes no lock; a background refresher publishes a replacement when the document changes.
 */
final class HostSecrets {
	private final Map<String, IssuedSecret> byHash;
	private final DocumentStamp stamp;

	private HostSecrets(Map<String, IssuedSecret> byHash, DocumentStamp stamp) {
		this.byHash = byHash;
		this.stamp = stamp;
	}

	static HostSecrets of(Map<String, IssuedSecret> byHash, DocumentStamp stamp) {
		return new HostSecrets(Map.copyOf(byHash), stamp);
	}

	static HostSecrets empty(DocumentStamp stamp) {
		return new HostSecrets(Map.of(), stamp);
	}

	IssuedSecret bySecret(String secret) {
		return secret == null ? null : byHash.get(hash(secret));
	}

	DocumentStamp stamp() {
		return stamp;
	}

	static String hash(String secret) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
	}
}
