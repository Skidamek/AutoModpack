package pl.skidam.automodpack.networking;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.OriginTrustStore;
import pl.skidam.automodpack_core.protocol.PeerLinks;

public class ModPackets {
	public record ConnectionAttempt(
			InetSocketAddress origin,
			String expectedFingerprint,
			String expectedSigningFingerprint) {}

	private static volatile ConnectionAttempt connectionAttempt;
	private static final AtomicBoolean loginQueryArrived = new AtomicBoolean();

	public static void setConnectionAttempt(ConnectionAttempt attempt) {
		// Whatever this attempt dials, the last peer world is not what lanes should reach from here on.
		PeerLinks.close();
		connectionAttempt = attempt;
		loginQueryArrived.set(false);
	}

	/**
	 * The attempt under the host's own identity: every OneClient world joins through one placeholder address, so trust and
	 * saved connections would otherwise be shared between unrelated hosts.
	 */
	public static ConnectionAttempt identifyPeer(SocketAddress remote) {
		InetSocketAddress origin = OneClientLink.open(remote);
		if (origin != null) {
			ConnectionJsons.CertificateTrustEntry trust = OriginTrustStore.get(origin);
			connectionAttempt = new ConnectionAttempt(
					origin, trust == null ? null : trust.fingerprint, OriginTrustStore.getSigningFingerprint(origin));
		}
		return connectionAttempt;
	}

	public static ConnectionAttempt getConnectionAttempt() {
		return connectionAttempt;
	}

	public static void markLoginQueryArrived() {
		loginQueryArrived.set(true);
	}

	public static boolean loginQueryArrived() {
		return loginQueryArrived.get();
	}
}
