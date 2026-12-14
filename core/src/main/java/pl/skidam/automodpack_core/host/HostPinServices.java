package pl.skidam.automodpack_core.host;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;

import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.BootstrapPin;

/**
 * Host trust operations the command wording needs. The process boundary supplies the auth implementation so this
 * package does not import the auth domain.
 */
public interface HostPinServices {
	String provisioningSecret(Path gameDirectory);

	/** The address pinned to the Server fingerprint ({@code #amp2=}). */
	String pinnedAddress(String address, String signingFingerprint);

	/** The address pinned to the certificate ({@code #amp1=}), for AutoModpack rc.8 and older. */
	String legacyPinnedAddress(String address, String certificateFingerprint);

	/** The {@code v=amp2} TXT record naming the Server fingerprint. */
	String dnsRecord(String hostname, String signingFingerprint);

	/** The {@code v=amp1} TXT record naming the certificate, for AutoModpack rc.8 and older. */
	String legacyDnsRecord(String hostname, String certificateFingerprint);

	/** Judges {@code servedChain} when this process terminates TLS, otherwise probes {@code endpoint}, pinning only {@code ownFingerprint}. */
	CompletableFuture<BootstrapPin.Decision> bootstrapPin(
			X509Certificate[] servedChain,
			String ownFingerprint,
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode);
}
