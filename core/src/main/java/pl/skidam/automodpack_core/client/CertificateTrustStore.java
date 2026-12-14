package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Objects;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.ManualVerify;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The game directory's pins owned by the original Minecraft server identity: the exact certificate pin and the Server fingerprint. */
public final class CertificateTrustStore {
	private CertificateTrustStore() {}

	public static synchronized ConnectionJsons.CertificateTrustEntry get(InetSocketAddress origin) {
		if (origin == null) return null;
		try {
			return OriginTrustStore.get(storage(), origin);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to load certificate trust for " + AddressHelpers.formatAddress(origin), e);
		}
	}

	public static synchronized String getFingerprint(InetSocketAddress origin) {
		ConnectionJsons.CertificateTrustEntry entry = get(origin);
		return entry == null ? null : entry.fingerprint;
	}

	public static synchronized boolean matches(InetSocketAddress origin, String fingerprint) {
		return Objects.equals(getFingerprint(origin), fingerprint);
	}

	public static synchronized void save(InetSocketAddress origin, String fingerprint, ConnectionJsons.Reason reason) {
		if (origin == null || reason == null) {
			throw new IllegalArgumentException("Origin and trust reason are required");
		}
		String normalized = NetUtils.normalizeFingerprint(fingerprint);
		ConnectionJsons.CertificateTrustEntry existing = get(origin);
		if (existing != null && Objects.equals(existing.fingerprint, normalized)
				&& Objects.equals(existing.reason, reason.name())) {
			return;
		}
		try {
			OriginTrustStore
					.save(storage(), origin, new ConnectionJsons.CertificateTrustEntry(normalized, reason.name()));
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save certificate trust", e);
		}
	}

	/** The origin's pinned Server fingerprint, or null. */
	public static synchronized String getSigningFingerprint(InetSocketAddress origin) {
		if (origin == null) return null;
		try {
			return OriginPins.signingFingerprint(storage(), origin);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(
					"Failed to load the signing pin for " + AddressHelpers.formatAddress(origin), e);
		}
	}

	public static synchronized void saveSigner(
			InetSocketAddress origin,
			String fingerprint,
			ConnectionJsons.Reason reason) {
		try {
			OriginPins.saveSigner(storage(), origin, fingerprint, reason);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save the signing pin", e);
		}
	}

	/** Replaces both pins of the origin with the values carried by an address pin or import; a null value clears that pin. */
	public static synchronized void replace(
			InetSocketAddress origin,
			String certificateFingerprint,
			String signingFingerprint,
			ConnectionJsons.Reason reason) {
		try {
			OriginPins.replace(storage(), origin, certificateFingerprint, signingFingerprint, reason);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save server trust pins", e);
		}
	}

	/** The player's Verify or Skip: the certificate pin, plus the Server fingerprint when the step offered one. */
	public static synchronized void saveVerified(InetSocketAddress origin, ManualVerify verified) {
		try {
			OriginPins.saveVerified(storage(), origin, verified);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save certificate trust", e);
		}
	}

	/** Forgets both pins of the origin: the certificate pin and the Server fingerprint. */
	public static synchronized void remove(InetSocketAddress origin) {
		if (origin == null) return;
		try {
			OriginPins.remove(storage(), origin);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to remove certificate trust", e);
		}
	}

	private static ClientStorage storage() {
		return ClientStorage.open(GameDirectory.current());
	}
}
