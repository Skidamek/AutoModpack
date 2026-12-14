package org.bouncycastle.crypto;

import java.security.SecureRandom;

/**
 * Build-time stub of Bouncy Castle's {@link CryptoServicesRegistrar} for the shaded ML-DSA-65 closure. The real class
 * resolves provider configuration and named parameters, which drags ASN.1 and elliptic-curve math into the closure;
 * the lightweight ML-DSA API only needs a SecureRandom and a no-op constraint callback.
 */
public final class CryptoServicesRegistrar {
	private static final SecureRandom RANDOM = new SecureRandom();

	private CryptoServicesRegistrar() {}

	public static SecureRandom getSecureRandom() {
		return RANDOM;
	}

	public static SecureRandom getSecureRandom(SecureRandom random) {
		return random == null ? RANDOM : random;
	}

	public static void checkConstraints(CryptoServiceProperties properties) {}
}
