package pl.skidam.automodpack_core.modpack.host;

import java.nio.file.Path;

/**
 * Host trust operations the command wording needs. The process boundary supplies the auth implementation so this
 * package does not import the auth domain.
 */
public interface HostPinServices {
	String provisioningSecret(Path gameDirectory);

	String pinnedAddress(String address, String fingerprint);

	String dnsRecord(String hostname, String fingerprint);
}
