package pl.skidam.automodpack_core.protocol;

/**
 * The origin's signing pin is known and the endpoint's {@code /head.sig} is missing, malformed, does not verify, or
 * names another key. It is the same identity mismatch as a certificate pin, so it reaches the same screen; nothing
 * of the pack was downloaded. {@code presentedFingerprint} is null when the endpoint presented no verifiable key.
 */
public final class SigningPinMismatchException extends CertificatePinMismatchException {
	public SigningPinMismatchException(String origin, String expectedFingerprint, String presentedFingerprint,
			String detail) {
		super("Server fingerprint mismatch for " + origin + ": " + detail, origin, expectedFingerprint,
				presentedFingerprint);
	}
}
