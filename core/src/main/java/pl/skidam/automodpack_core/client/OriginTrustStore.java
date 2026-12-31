package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Objects;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.ManualVerify;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.signing.HybridPublicKey;
import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ClientStorageMutation;

/**
 * The game directory's pins keyed by the original Minecraft server identity: the exact certificate pin in
 * {@code known-hosts.json} (rc.8's shape) and the Server fingerprint in {@code known-signers.json}, a separate file
 * under its own lock so an rc.8 instance sharing the data root never rewrites it. Removing or replacing an origin's
 * pins always covers both files. The origin-only overloads open the current game directory and wrap IO failures as
 * {@link ConfigTools.ConfigException} for the game layer.
 */
public final class OriginTrustStore {
	private OriginTrustStore() {}

	public static ConnectionJsons.CertificateTrustEntry get(ClientStorage storage, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		return hosts(storage).read().orElseGet(ConnectionJsons.KnownHostsFields::new).hosts
				.get(AddressHelpers.formatAddress(origin));
	}

	public static void save(
			ClientStorage storage,
			InetSocketAddress origin,
			ConnectionJsons.CertificateTrustEntry trust) throws IOException {
		if (origin == null || trust == null) throw new IllegalArgumentException("Origin and trust entry are required");
		String key = AddressHelpers.formatAddress(origin);
		hosts(storage).updateIf(ConnectionJsons.KnownHostsFields::new, fields -> {
			ConnectionJsons.CertificateTrustEntry existing = fields.hosts.put(key, trust);
			return existing == null || !Objects.equals(existing.fingerprint, trust.fingerprint)
					|| !Objects.equals(existing.reason, trust.reason);
		});
	}

	public static ConnectionJsons.SignerTrustEntry signer(ClientStorage storage, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		return signers(storage).read().orElseGet(ConnectionJsons.KnownSignersFields::new).hosts
				.get(AddressHelpers.formatAddress(origin));
	}

	/** The origin's pinned Server fingerprint, or null. */
	public static String signingFingerprint(ClientStorage storage, InetSocketAddress origin) throws IOException {
		ConnectionJsons.SignerTrustEntry entry = signer(storage, origin);
		return entry == null ? null : entry.fingerprint;
	}

	/** Pins {@code fingerprint} as the origin's signing key; the suite is v1's only one, which the fingerprint commits to. */
	public static void saveSigner(
			ClientStorage storage,
			InetSocketAddress origin,
			String fingerprint,
			ConnectionJsons.Reason reason) throws IOException {
		if (origin == null || reason == null) throw new IllegalArgumentException("Origin and pin reason are required");
		ConnectionJsons.SignerTrustEntry entry = new ConnectionJsons.SignerTrustEntry(
				NetUtils.normalizeFingerprint(fingerprint), HybridPublicKey.SUITE, reason.name());
		String key = AddressHelpers.formatAddress(origin);
		signers(storage).updateIf(ConnectionJsons.KnownSignersFields::new, fields -> {
			ConnectionJsons.SignerTrustEntry existing = fields.hosts.put(key, entry);
			return existing == null || !Objects.equals(existing.fingerprint, entry.fingerprint)
					|| !Objects.equals(existing.suite, entry.suite) || !Objects.equals(existing.reason, entry.reason);
		});
	}

	/** The player's Verify or Skip: the certificate pin always, plus the Server fingerprint the step offered. */
	public static void saveVerified(ClientStorage storage, InetSocketAddress origin, ManualVerify verified)
			throws IOException {
		save(
				storage, origin, new ConnectionJsons.CertificateTrustEntry(
						verified.certificateFingerprint(), ConnectionJsons.Reason.TOFU.name()));
		if (verified.signer() != null) {
			saveSigner(storage, origin, verified.signer().fingerprint(), ConnectionJsons.Reason.TOFU);
		}
	}

	/**
	 * Replaces both pins of the origin with exactly these values (a bootstrap import): a null value removes that pin, so
	 * a stale certificate or signing pin never outlives the bootstrap that superseded it.
	 */
	public static void replace(
			ClientStorage storage,
			InetSocketAddress origin,
			String certificateFingerprint,
			String signingFingerprint,
			ConnectionJsons.Reason reason) throws IOException {
		if (certificateFingerprint == null) {
			removeHost(storage, origin);
		} else {
			save(
					storage, origin, new ConnectionJsons.CertificateTrustEntry(
							NetUtils.normalizeFingerprint(certificateFingerprint), reason.name()));
		}
		if (signingFingerprint == null) removeSigner(storage, origin);
		else saveSigner(storage, origin, signingFingerprint, reason);
	}

	/** Forgets every pin of the origin, in both files, and clears its accepted-head records. */
	public static void remove(ClientStorage storage, InetSocketAddress origin) throws IOException {
		String signerFingerprint = signingFingerprint(storage, origin);
		removeHost(storage, origin);
		removeSigner(storage, origin);
		AcceptedHeadStore.clearForOrigin(storage, origin, signerFingerprint);
	}

	private static void removeHost(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return;
		hosts(storage).updateIf(
				ConnectionJsons.KnownHostsFields::new,
				fields -> fields.hosts.remove(AddressHelpers.formatAddress(origin)) != null);
	}

	private static void removeSigner(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return;
		signers(storage).updateIf(
				ConnectionJsons.KnownSignersFields::new,
				fields -> fields.hosts.remove(AddressHelpers.formatAddress(origin)) != null);
	}

	public static synchronized ConnectionJsons.CertificateTrustEntry get(InetSocketAddress origin) {
		if (origin == null) return null;
		return wrapped(
				"Failed to load certificate trust for " + AddressHelpers.formatAddress(origin),
				() -> get(storage(), origin));
	}

	public static synchronized boolean matches(InetSocketAddress origin, String fingerprint) {
		ConnectionJsons.CertificateTrustEntry entry = get(origin);
		return Objects.equals(entry == null ? null : entry.fingerprint, fingerprint);
	}

	/** The origin's pinned Server fingerprint, or null. */
	public static synchronized String getSigningFingerprint(InetSocketAddress origin) {
		if (origin == null) return null;
		return wrapped(
				"Failed to load the signing pin for " + AddressHelpers.formatAddress(origin),
				() -> signingFingerprint(storage(), origin));
	}

	/** Replaces both pins of the origin with the values carried by an address pin or import; a null value clears that pin. */
	public static synchronized void replace(
			InetSocketAddress origin,
			String certificateFingerprint,
			String signingFingerprint,
			ConnectionJsons.Reason reason) {
		wrapped("Failed to save server trust pins", () -> {
			replace(storage(), origin, certificateFingerprint, signingFingerprint, reason);
			return null;
		});
	}

	/** The player's Verify or Skip: the certificate pin, plus the Server fingerprint when the step offered one. */
	public static synchronized void saveVerified(InetSocketAddress origin, ManualVerify verified) {
		wrapped("Failed to save certificate trust", () -> {
			saveVerified(storage(), origin, verified);
			return null;
		});
	}

	/** Forgets both pins of the origin: the certificate pin and the Server fingerprint. */
	public static synchronized void remove(InetSocketAddress origin) {
		if (origin == null) return;
		wrapped("Failed to remove certificate trust", () -> {
			remove(storage(), origin);
			return null;
		});
	}

	private static Durable.Unique<ConnectionJsons.KnownHostsFields> hosts(ClientStorage storage) {
		return Durable.unique(
				storage.knownHostsFile(), ConnectionJsons.KnownHostsFields.class, "Known-hosts file",
				OriginTrustStore::normalizedHosts,
				Durable.Options.defaults().withLockPath(storage.knownHostsLockFile()));
	}

	private static Durable.Unique<ConnectionJsons.KnownSignersFields> signers(ClientStorage storage) {
		return Durable.unique(
				storage.knownSignersFile(), ConnectionJsons.KnownSignersFields.class, "Known-signers file",
				OriginTrustStore::normalizedSigners,
				Durable.Options.defaults().withLockPath(storage.knownSignersLockFile()));
	}

	private static ConnectionJsons.KnownHostsFields normalizedHosts(ConnectionJsons.KnownHostsFields fields) {
		if (fields.hosts == null) fields.hosts = new HashMap<>();
		return fields;
	}

	private static ConnectionJsons.KnownSignersFields normalizedSigners(ConnectionJsons.KnownSignersFields fields) {
		if (fields.hosts == null) fields.hosts = new HashMap<>();
		return fields;
	}

	private static <T> T wrapped(String failure, ClientStorageMutation.Operation<T> operation) {
		try {
			return operation.run();
		} catch (IOException e) {
			throw new ConfigTools.ConfigException(failure, e);
		}
	}

	private static ClientStorage storage() {
		return ClientStorage.open(GameDirectory.current());
	}
}
