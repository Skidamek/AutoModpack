package pl.skidam.automodpack_core.auth;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

public class Secrets {
	public static final int BYTE_LENGTH = 32;

	// Shared: SecureRandom is thread-safe and self-seeding, so one instance serves every login instead of re-seeding per call.
	private static final SecureRandom RANDOM = new SecureRandom();

	public static class Secret { // unfortunately has to be a class instead of record because of older gson version in 1.18 mc
		private String secret; // and these also can't be final
		private Long timestamp;

		/** Gson 2.8.9 needs the no-arg constructor; fields stay non-final. */
		public Secret() {}

		public Secret(String secret, Long timestamp) {
			this.secret = secret;
			this.timestamp = timestamp;
		}

		public String secret() {
			return secret;
		}

		public Long timestamp() {
			return timestamp;
		}

		@Override
		public String toString() {
			// The raw secret is a bearer credential; logging a Secret object must never print it.
			return "Secret{secret=<redacted>, timestamp=" + timestamp + '}';
		}
	}

	public static Secret generateSecret() {
		byte[] bytes = new byte[BYTE_LENGTH];
		RANDOM.nextBytes(bytes);
		return new Secret(
				Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), System.currentTimeMillis() / 1000);
	}

	public static String normalizeProvisioningSecret(String secret) {
		if (secret == null || secret.isBlank()) return null;
		byte[] bytes;
		try {
			bytes = Base64.getUrlDecoder().decode(secret);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Bootstrap secret is not valid Base64URL", e);
		}
		if (bytes.length != BYTE_LENGTH || isZeroed(bytes)) {
			throw new IllegalArgumentException("Bootstrap secret must be " + BYTE_LENGTH + " non-zero bytes");
		}
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static boolean isZeroed(byte[] bytes) {
		return Arrays.equals(bytes, new byte[bytes.length]);
	}

	static boolean matchesProvisioningSecret(String secretStr, String expected) {
		if (expected == null || expected.isBlank() || secretStr == null || secretStr.isBlank()) return false;
		try {
			byte[] presented = Base64.getUrlDecoder().decode(secretStr);
			byte[] configured = Base64.getUrlDecoder().decode(expected);
			// The length is stated, not implied: a short secret must not be compared byte-wise against a configured one.
			if (presented.length != BYTE_LENGTH || configured.length != BYTE_LENGTH) return false;
			return MessageDigest.isEqual(presented, configured);
		} catch (IllegalArgumentException e) {
			return false;
		}
	}
}
