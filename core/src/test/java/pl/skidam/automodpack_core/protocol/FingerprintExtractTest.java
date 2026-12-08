package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

class FingerprintExtractTest {
	private static final String FINGERPRINT = "3f2a9c0b7d4e18f6a5c2e9b1d07f3a6c8e2b4d1f9a0c7e3b5d8f2a4c6e1b9d07";
	private static final String OTHER = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

	private static String grouped(String hex, int groupLength, String separator) {
		StringBuilder out = new StringBuilder();
		for (int index = 0; index < hex.length(); index += groupLength) {
			if (index > 0) out.append(separator);
			out.append(hex, index, index + groupLength);
		}
		return out.toString();
	}

	@Test
	void bareAndSeparatedFingerprintsNormalize() {
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint(FINGERPRINT));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint("  " + FINGERPRINT.toUpperCase(Locale.ROOT) + "\n"));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint(grouped(FINGERPRINT.toUpperCase(Locale.ROOT), 2, ":")));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint(grouped(FINGERPRINT, 2, "-")));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint(grouped(FINGERPRINT, 4, " ")));
	}

	@Test
	void fingerprintInsidePastedTextIsFound() {
		String colons = grouped(FINGERPRINT.toUpperCase(Locale.ROOT), 2, ":");
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint("SHA-256: " + colons));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint("SHA256 Fingerprint=" + colons));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint("fingerprint = " + FINGERPRINT));
		assertEquals(
				FINGERPRINT,
				NetUtils.extractFingerprint(
						"Admin - Today at 18:04\nhey, the server fingerprint is `" + FINGERPRINT
								+ "` paste it when asked :)"));
		assertEquals(
				FINGERPRINT, NetUtils.extractFingerprint("my fingerprint is " + grouped(FINGERPRINT, 2, " ") + " ok"));
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint("**Fingerprint:** ```\n" + FINGERPRINT + "\n```"));
		// The same fingerprint said twice is still one answer.
		assertEquals(FINGERPRINT, NetUtils.extractFingerprint(FINGERPRINT + " (again: " + colons + ")"));
	}

	@Test
	void partialOrPaddedHexIsNeverAFingerprint() {
		assertNull(NetUtils.extractFingerprint(null));
		assertNull(NetUtils.extractFingerprint(""));
		assertNull(NetUtils.extractFingerprint("the fingerprint is coming soon"));
		assertNull(NetUtils.extractFingerprint(FINGERPRINT.substring(0, 63)));
		assertNull(NetUtils.extractFingerprint("fp: " + FINGERPRINT.substring(0, 63) + " thanks"));
		assertNull(NetUtils.extractFingerprint(FINGERPRINT + "0"));
		assertNull(NetUtils.extractFingerprint("fp: " + FINGERPRINT + "0 thanks"));
		assertNull(NetUtils.extractFingerprint("fp: 0x" + FINGERPRINT));
		assertNull(NetUtils.extractFingerprint("fp: " + FINGERPRINT + "g"));
		assertNull(NetUtils.extractFingerprint("fp: " + grouped(FINGERPRINT, 2, ":") + ":ab"));
		assertNull(NetUtils.extractFingerprint("fp: " + grouped(FINGERPRINT.substring(0, 62), 2, ":")));
		// A stray hex word joined by the run's own separator could belong to it, so the run is refused, not trimmed.
		assertNull(NetUtils.extractFingerprint("to be " + grouped(FINGERPRINT, 2, " ")));
	}

	@Test
	void twoDifferentFingerprintsAreAmbiguous() {
		assertNull(NetUtils.extractFingerprint("old: " + OTHER + " new: " + FINGERPRINT));
	}

	@Test
	void matchingUsesTheExtractedFingerprint() {
		assertTrue(
				NetUtils.matchesFingerprint(
						"Server fingerprint (SHA-256): " + grouped(FINGERPRINT.toUpperCase(Locale.ROOT), 2, ":"),
						FINGERPRINT));
		assertFalse(NetUtils.matchesFingerprint("Server fingerprint (SHA-256): " + OTHER, FINGERPRINT));
		assertFalse(NetUtils.matchesFingerprint(FINGERPRINT.substring(0, 63), FINGERPRINT));
		assertFalse(NetUtils.matchesFingerprint("old: " + OTHER + " new: " + FINGERPRINT, FINGERPRINT));
		assertFalse(NetUtils.matchesFingerprint(FINGERPRINT, null));
		assertFalse(NetUtils.matchesFingerprint(null, null));
	}
}
