package pl.skidam.automodpack_core.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parses the one-time AutoModpack pin suffixes from a Minecraft address: {@code #amp1=} names the certificate,
 * {@code #amp2=} the Server fingerprint of the signing key; either or both may be present, each at most once.
 */
public final class ServerAddressPin {
	private static final String CERTIFICATE_KEY = "amp1";
	private static final String SIGNING_KEY = "amp2";

	private ServerAddressPin() {}

	public record Parsed(String address, String fingerprint, String signingFingerprint, String error) {
		public boolean hasPin() {
			return fingerprint != null || signingFingerprint != null;
		}

		public boolean isMalformed() {
			return error != null;
		}
	}

	public static Parsed parse(String rawAddress) {
		if (rawAddress == null) return new Parsed(null, null, null, null);
		String[] parts = rawAddress.split("#", -1);
		if (parts.length == 1) return new Parsed(rawAddress, null, null, null);

		String address = parts[0].trim();
		String fingerprint = null;
		String signingFingerprint = null;
		String error = null;
		boolean hasMetadata = false;
		List<String> remainingMetadata = new ArrayList<>();
		for (int i = 1; i < parts.length; i++) {
			String metadata = parts[i];
			int separator = metadata.indexOf('=');
			String key = (separator < 0 ? metadata : metadata.substring(0, separator)).toLowerCase(Locale.ROOT);
			boolean signing = key.equals(SIGNING_KEY);
			if (!signing && !key.equals(CERTIFICATE_KEY)) {
				remainingMetadata.add(metadata);
				continue;
			}
			hasMetadata = true;
			if ((signing ? signingFingerprint : fingerprint) != null || error != null || separator < 0) {
				error = "Invalid AutoModpack pinned address";
				continue;
			}
			try {
				String pin = NetUtils.normalizeFingerprint(metadata.substring(separator + 1));
				if (signing) signingFingerprint = pin;
				else fingerprint = pin;
			} catch (IllegalArgumentException e) {
				error = e.getMessage();
			}
		}

		if (!hasMetadata) return new Parsed(rawAddress, null, null, null);
		if (address.isEmpty()) error = "Invalid AutoModpack pinned address";
		if (!remainingMetadata.isEmpty()) address += "#" + String.join("#", remainingMetadata);
		return error == null ? new Parsed(address, fingerprint, signingFingerprint, null)
				: new Parsed(address, null, null, error);
	}

	/** The address without AutoModpack metadata, or the input unchanged when the pin is malformed, so a broken pin can never poison address parsing. */
	public static String lenientAddress(String rawAddress) {
		Parsed parsed = parse(rawAddress);
		return parsed.isMalformed() ? rawAddress : parsed.address();
	}

	/** The address pinned to a certificate fingerprint ({@code #amp1=}), the only suffix AutoModpack rc.8 and older read. */
	public static String format(String address, String fingerprint) {
		return format(address, CERTIFICATE_KEY, fingerprint);
	}

	/** The address pinned to a Server fingerprint ({@code #amp2=}). */
	public static String formatSigning(String address, String signingFingerprint) {
		return format(address, SIGNING_KEY, signingFingerprint);
	}

	private static String format(String address, String key, String fingerprint) {
		if (address == null || address.isBlank()) throw new IllegalArgumentException("Minecraft address is invalid");
		Parsed parsed = parse(address.trim());
		if (parsed.isMalformed() || parsed.hasPin()) {
			throw new IllegalArgumentException("Minecraft address already contains AutoModpack metadata");
		}
		return address.trim() + "#" + key + "=" + NetUtils.normalizeFingerprint(fingerprint);
	}
}
