package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.Function;

import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.AddressHelpers;
import pl.skidam.automodpack_core.utils.Durable;
import pl.skidam.automodpack_core.utils.FileLocks;

/** Shared exact certificate trust keyed by the original Minecraft server address. */
public final class OriginTrustStore {
	private OriginTrustStore() {}

	public static ConnectionJsons.CertificateTrustEntry get(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return null;
		Durable.Rebuildable<ConnectionJsons.KnownHostsFields> document = document(storage);
		return FileLocks.withLock(document.lockPath(), () -> readUnlocked(document).hosts.get(AddressHelpers.formatAddress(origin)));
	}

	public static void save(ClientStorage storage, InetSocketAddress origin, ConnectionJsons.CertificateTrustEntry trust) throws IOException {
		if (origin == null || trust == null) throw new IllegalArgumentException("Origin and trust entry are required");
		String key = AddressHelpers.formatAddress(origin);
		mutate(storage, fields -> {
			ConnectionJsons.CertificateTrustEntry existing = fields.hosts.put(key, trust);
			return existing == null || !Objects.equals(existing.fingerprint, trust.fingerprint) || !Objects.equals(existing.reason, trust.reason);
		});
	}

	public static void remove(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return;
		mutate(storage, fields -> fields.hosts.remove(AddressHelpers.formatAddress(origin)) != null);
	}

	private static void mutate(ClientStorage storage, Function<ConnectionJsons.KnownHostsFields, Boolean> change) throws IOException {
		Durable.Rebuildable<ConnectionJsons.KnownHostsFields> document = document(storage);
		FileLocks.withLock(document.lockPath(), () -> {
			ConnectionJsons.KnownHostsFields fields = readUnlocked(document);
			if (!change.apply(fields)) return null;
			document.writeUnlocked(fields);
			return null;
		});
	}

	private static ConnectionJsons.KnownHostsFields readUnlocked(Durable.Rebuildable<ConnectionJsons.KnownHostsFields> document) throws IOException {
		return document.readUnlocked().orElseGet(ConnectionJsons.KnownHostsFields::new);
	}

	private static Durable.Rebuildable<ConnectionJsons.KnownHostsFields> document(ClientStorage storage) {
		return Durable.rebuildable(storage.knownHostsFile(), ConnectionJsons.KnownHostsFields.class, "Known-hosts file", OriginTrustStore::normalized,
				Durable.Options.defaults().withLockPath(storage.knownHostsLockFile()));
	}

	private static ConnectionJsons.KnownHostsFields normalized(ConnectionJsons.KnownHostsFields fields) {
		if (fields.hosts == null) fields.hosts = new HashMap<>();
		return fields;
	}
}
