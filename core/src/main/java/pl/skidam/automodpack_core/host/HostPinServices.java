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

	String pinnedAddress(String address, String fingerprint);

	String dnsRecord(String hostname, String fingerprint);

	/** Judges {@code servedChain} when this process terminates TLS, otherwise probes {@code endpoint}, pinning only {@code ownFingerprint}. */
	CompletableFuture<BootstrapPin.Decision> bootstrapPin(
			X509Certificate[] servedChain,
			String ownFingerprint,
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode);
}
