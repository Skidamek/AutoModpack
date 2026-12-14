package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.Function;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.protocol.ManualVerify;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.signing.HybridPublicKey;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * Both pins of one origin: the certificate pin in {@code known-hosts.json} (rc.8's shape, owned by
 * {@link OriginTrustStore}) and the Server fingerprint in {@code known-signers.json}, a separate file under its own
 * lock so an rc.8 instance sharing the data root never rewrites it. Removing or replacing an origin's pins always
 * covers both files.
 */
public final class OriginPins {
	private OriginPins() {}

	public static ConnectionJsons.SignerTrustEntry signer(ClientStorage storage, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		Durable.Unique<ConnectionJsons.KnownSignersFields> document = document(storage);
		return FileLocks.withLock(
				document.lockPath(), () -> readUnlocked(document).hosts.get(AddressHelpers.formatAddress(origin)));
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
		mutate(storage, fields -> {
			ConnectionJsons.SignerTrustEntry existing = fields.hosts.put(key, entry);
			return existing == null || !Objects.equals(existing.fingerprint, entry.fingerprint)
					|| !Objects.equals(existing.suite, entry.suite) || !Objects.equals(existing.reason, entry.reason);
		});
	}

	/** The player's Verify or Skip: the certificate pin always, plus the Server fingerprint the step offered. */
	public static void saveVerified(ClientStorage storage, InetSocketAddress origin, ManualVerify verified)
			throws IOException {
		OriginTrustStore.save(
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
			OriginTrustStore.remove(storage, origin);
		} else {
			OriginTrustStore.save(
					storage, origin, new ConnectionJsons.CertificateTrustEntry(
							NetUtils.normalizeFingerprint(certificateFingerprint), reason.name()));
		}
		if (signingFingerprint == null) removeSigner(storage, origin);
		else saveSigner(storage, origin, signingFingerprint, reason);
	}

	/** Forgets every pin of the origin, in both files. */
	public static void remove(ClientStorage storage, InetSocketAddress origin) throws IOException {
		OriginTrustStore.remove(storage, origin);
		removeSigner(storage, origin);
	}

	private static void removeSigner(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return;
		mutate(storage, fields -> fields.hosts.remove(AddressHelpers.formatAddress(origin)) != null);
	}

	private static void mutate(ClientStorage storage, Function<ConnectionJsons.KnownSignersFields, Boolean> change)
			throws IOException {
		Durable.Unique<ConnectionJsons.KnownSignersFields> document = document(storage);
		FileLocks.withLock(document.lockPath(), () -> {
			ConnectionJsons.KnownSignersFields fields = readUnlocked(document);
			if (!change.apply(fields)) return null;
			document.writeUnlocked(fields);
			return null;
		});
	}

	private static ConnectionJsons.KnownSignersFields readUnlocked(
			Durable.Unique<ConnectionJsons.KnownSignersFields> document) throws IOException {
		return document.readUnlocked().orElseGet(ConnectionJsons.KnownSignersFields::new);
	}

	private static Durable.Unique<ConnectionJsons.KnownSignersFields> document(ClientStorage storage) {
		return Durable.unique(
				storage.knownSignersFile(), ConnectionJsons.KnownSignersFields.class, "Known-signers file",
				OriginPins::normalized, Durable.Options.defaults().withLockPath(storage.knownSignersLockFile()));
	}

	private static ConnectionJsons.KnownSignersFields normalized(ConnectionJsons.KnownSignersFields fields) {
		if (fields.hosts == null) fields.hosts = new HashMap<>();
		return fields;
	}
}
