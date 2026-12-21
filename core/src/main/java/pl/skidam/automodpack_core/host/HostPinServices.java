package pl.skidam.automodpack_core.host;

import java.nio.file.Path;

/**
 * Host trust operations the command wording needs. The process boundary supplies the auth implementation so this
 * package does not import the auth domain.
 */
public interface HostPinServices {
	String provisioningSecret(Path gameDirectory);

	/** The address pinned to the Server fingerprint ({@code #amp2=}). */
	String pinnedAddress(String address, String signingFingerprint);

	/** The {@code v=amp2} TXT record naming the Server fingerprint. */
	String dnsRecord(String hostname, String signingFingerprint);
}
