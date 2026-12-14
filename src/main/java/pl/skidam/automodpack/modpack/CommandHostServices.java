package pl.skidam.automodpack.modpack;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;

import pl.skidam.automodpack_core.auth.ProvisioningSecretStore;
import pl.skidam.automodpack_core.host.HostPinServices;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.BootstrapPin;
import pl.skidam.automodpack_core.protocol.DnsPinResolver;
import pl.skidam.automodpack_core.protocol.ServerAddressPin;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** The process boundary's auth implementation for the host command wording. */
final class CommandHostServices implements HostPinServices {
	static final CommandHostServices INSTANCE = new CommandHostServices();

	private CommandHostServices() {}

	@Override
	public String provisioningSecret(Path gameDirectory) {
		return ProvisioningSecretStore.ensure(gameDirectory.resolve(StoragePaths.PROVISIONING_SECRET_FILE));
	}

	@Override
	public String pinnedAddress(String address, String signingFingerprint) {
		return ServerAddressPin.formatSigning(address, signingFingerprint);
	}

	@Override
	public String legacyPinnedAddress(String address, String certificateFingerprint) {
		return ServerAddressPin.format(address, certificateFingerprint);
	}

	@Override
	public String dnsRecord(String hostname, String signingFingerprint) {
		return DnsPinResolver.formatSigningRecord(hostname, signingFingerprint);
	}

	@Override
	public String legacyDnsRecord(String hostname, String certificateFingerprint) {
		return DnsPinResolver.formatRecord(hostname, certificateFingerprint);
	}

	@Override
	public CompletableFuture<BootstrapPin.Decision> bootstrapPin(
			X509Certificate[] servedChain,
			String ownFingerprint,
			InetSocketAddress origin,
			InetSocketAddress endpoint,
			ModpackConnectionMode mode) {
		return servedChain == null ? BootstrapPin.probe(origin, endpoint, mode, ownFingerprint)
				: BootstrapPin.forServedChain(servedChain, origin.getHostString(), endpoint.getHostString());
	}
}
