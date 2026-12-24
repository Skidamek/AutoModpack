package pl.skidam.automodpack_core.protocol;

import java.net.InetSocketAddress;
import java.util.Locale;

import pl.skidam.automodpack_core.net.AddressHelpers;

/**
 * The names of hosts reached over a peer-to-peer link: {@code <id>.p2p-link}. Every lane asks for them, also while the
 * game is still launching, when Fabric does not expose Netty yet; {@link PeerLinks} cannot load that early.
 */
public final class PeerHosts {
	private static final String HOST_SUFFIX = ".p2p-link";
	private static final int PORT = 25565;

	private PeerHosts() {}

	/** The origin of the peer {@code id}, which must be a valid DNS label. */
	public static InetSocketAddress origin(String id) {
		return AddressHelpers.format(id + HOST_SUFFIX, PORT);
	}

	public static boolean isPeer(InetSocketAddress address) {
		return address != null && isPeerHost(address.getHostString());
	}

	public static boolean isPeerHost(String host) {
		return host != null && host.toLowerCase(Locale.ROOT).endsWith(HOST_SUFFIX);
	}
}
