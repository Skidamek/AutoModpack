package pl.skidam.automodpack_core.protocol;

import java.security.cert.X509Certificate;

import pl.skidam.automodpack_core.signing.HybridPublicKey;

/**
 * What the player's Verify step offers for one unvouched certificate: its fingerprint, plus the Server fingerprint
 * when the endpoint's {@code /head.sig} verified and names this exact leaf. A paste of either value verifies; Skip
 * accepts both.
 */
public record ManualVerify(X509Certificate certificate, String certificateFingerprint, HybridPublicKey signer) {
	/** The fingerprint the player is asked to compare: the Server fingerprint when the head signature binds this leaf, the certificate's otherwise. */
	public String displayedFingerprint() {
		return signer != null ? signer.fingerprint() : certificateFingerprint;
	}

	/** Every fingerprint a paste may match: the Server fingerprint when offered, and always the certificate's. */
	public String acceptedFingerprints() {
		return signer == null ? certificateFingerprint : signer.fingerprint() + "\n" + certificateFingerprint;
	}

	/** Whether the pasted text names one of the offered fingerprints. */
	public boolean accepts(String pasted) {
		return NetUtils.matchesFingerprint(pasted, acceptedFingerprints());
	}
}
