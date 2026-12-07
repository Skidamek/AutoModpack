package pl.skidam.automodpack_core.auth;

import java.net.SocketAddress;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.loader.LoaderServices;

public class Secrets {
	private static final Logger LOGGER = LogManager.getLogger(Secrets.class);

	public static final int BYTE_LENGTH = 32;

	public static class Secret { // unfortunately has to be a class instead of record because of older gson version in 1.18 mc
		private String secret; // and these also can't be final
		private Long timestamp;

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
		new SecureRandom().nextBytes(bytes);
		return new Secret(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes), System.currentTimeMillis() / 1000);
	}

	public static String normalizeProvisioningSecret(String secret) {
		if (secret == null || secret.isBlank()) return null;
		byte[] bytes;
		try {
			bytes = Base64.getUrlDecoder().decode(secret);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Bootstrap secret is not valid Base64URL", e);
		}
		if (bytes.length != BYTE_LENGTH || isZeroed(bytes)) throw new IllegalArgumentException("Bootstrap secret must be " + BYTE_LENGTH + " non-zero bytes");
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	private static boolean isZeroed(byte[] bytes) {
		return Arrays.equals(bytes, new byte[bytes.length]);
	}

	private static boolean isProvisioningSecret(String secretStr) {
		String expected = ProvisioningSecretStore.get();
		if (expected == null || expected.isBlank() || secretStr == null || secretStr.isBlank()) return false;
		try {
			return MessageDigest.isEqual(Base64.getUrlDecoder().decode(secretStr), Base64.getUrlDecoder().decode(expected));
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * No positive cache sits in front of the snapshot any more: a revoked or expired secret must stop working on the
	 * next request, and the snapshot lookup itself is an in-memory hash with no disk IO or lock. The provisioning file
	 * is only consulted when no issued secret matches, so the common path never stats it.
	 */
	public static boolean isSecretValid(String secretStr, SocketAddress address) {
		return validate(secretStr, address, true);
	}

	/** For a connection that already passed the player check with this secret: existence and expiry still apply on every request. */
	public static boolean isSecretValidForAuthorizedPlayer(String secretStr, SocketAddress address) {
		return validate(secretStr, address, false);
	}

	private static boolean validate(String secretStr, SocketAddress address, boolean checkPlayer) {
		if (!ServerConfigStore.current().validateSecrets) return true;
		IssuedSecret issued = SecretsStore.getHostSecret(secretStr);
		if (issued == null) {
			if (isProvisioningSecret(secretStr)) return true;
			LOGGER.warn("Rejecting an unknown secret from {}", address);
			return false;
		}
		if (checkPlayer && !LoaderServices.gameCall().isPlayerAuthorized(address, issued.playerId(), issued.name())) {
			LOGGER.warn("Rejecting a secret from {}: {} is no longer authorized - make sure they are whitelisted", address, issued.name());
			return false;
		}
		if (issued.timestamp() + ServerConfigStore.current().secretLifetime * 3600 <= System.currentTimeMillis() / 1000) {
			LOGGER.warn("Rejecting an expired secret from {}", address);
			return false;
		}
		return true;
	}
}
