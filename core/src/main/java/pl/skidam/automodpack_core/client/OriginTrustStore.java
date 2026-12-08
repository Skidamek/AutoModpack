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
import pl.skidam.automodpack_core.update.ClientStorage;

/** Shared exact certificate trust keyed by the original Minecraft server address. */
public final class OriginTrustStore {
	private OriginTrustStore() {}

	public static ConnectionJsons.CertificateTrustEntry get(ClientStorage storage, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		Durable.Unique<ConnectionJsons.KnownHostsFields> document = document(storage);
		return FileLocks.withLock(
				document.lockPath(), () -> readUnlocked(document).hosts.get(AddressHelpers.formatAddress(origin)));
	}

	public static void save(
			ClientStorage storage,
			InetSocketAddress origin,
			ConnectionJsons.CertificateTrustEntry trust) throws IOException {
		if (origin == null || trust == null) throw new IllegalArgumentException("Origin and trust entry are required");
		String key = AddressHelpers.formatAddress(origin);
		mutate(storage, fields -> {
			ConnectionJsons.CertificateTrustEntry existing = fields.hosts.put(key, trust);
			return existing == null || !Objects.equals(existing.fingerprint, trust.fingerprint)
					|| !Objects.equals(existing.reason, trust.reason);
		});
	}

	public static void remove(ClientStorage storage, InetSocketAddress origin) throws IOException {
		if (origin == null) return;
		mutate(storage, fields -> fields.hosts.remove(AddressHelpers.formatAddress(origin)) != null);
	}

	private static void mutate(ClientStorage storage, Function<ConnectionJsons.KnownHostsFields, Boolean> change)
			throws IOException {
		Durable.Unique<ConnectionJsons.KnownHostsFields> document = document(storage);
		FileLocks.withLock(document.lockPath(), () -> {
			ConnectionJsons.KnownHostsFields fields = readUnlocked(document);
			if (!change.apply(fields)) return null;
			document.writeUnlocked(fields);
			return null;
		});
	}

	private static ConnectionJsons.KnownHostsFields readUnlocked(
			Durable.Unique<ConnectionJsons.KnownHostsFields> document) throws IOException {
		return document.readUnlocked().orElseGet(ConnectionJsons.KnownHostsFields::new);
	}

	private static Durable.Unique<ConnectionJsons.KnownHostsFields> document(ClientStorage storage) {
		return Durable.unique(
				storage.knownHostsFile(), ConnectionJsons.KnownHostsFields.class, "Known-hosts file",
				OriginTrustStore::normalized, Durable.Options.defaults().withLockPath(storage.knownHostsLockFile()));
	}

	private static ConnectionJsons.KnownHostsFields normalized(ConnectionJsons.KnownHostsFields fields) {
		if (fields.hosts == null) fields.hosts = new HashMap<>();
		return fields;
	}
}
