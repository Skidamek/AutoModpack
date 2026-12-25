package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.update.ClientGenerationStore;
import pl.skidam.automodpack_core.update.ClientStorage;

/** Shared per-user route and client-secret state keyed by modpack identity. */
public final class ConnectionStore {
	private static final Logger LOGGER = LogManager.getLogger(ConnectionStore.class);

	private ConnectionStore() {}

	public static ConnectionJsons.ConnectionRecordFields read(ClientStorage storage, String modpackId)
			throws IOException {
		return document(storage, modpackId).read().orElseGet(ConnectionJsons.ConnectionRecordFields::new);
	}

	public static void update(
			ClientStorage storage,
			String modpackId,
			Consumer<ConnectionJsons.ConnectionRecordFields> update) throws IOException {
		document(storage, modpackId).updateIf(ConnectionJsons.ConnectionRecordFields::new, fields -> {
			if (fields.secrets == null) fields.secrets = new HashMap<>();
			update.accept(fields);
			return true;
		});
	}

	public static ConnectionJsons.ConnectionInfo getConnection(ClientStorage storage, String modpackId)
			throws IOException {
		return read(storage, modpackId).connection;
	}

	public static void saveConnection(
			ClientStorage storage,
			String modpackId,
			ConnectionJsons.ConnectionInfo connection) throws IOException {
		ModpackId.requireValid(modpackId);
		if (connection == null || !connection.isComplete()) {
			throw new IllegalArgumentException("Connection origin or endpoint is missing");
		}
		update(storage, modpackId, fields -> {
			if (fields.connection != null) fields.connection.approvedOrigins().forEach(connection::approveOrigin);
			connection.approveOrigin(AddressHelpers.formatAddress(connection.origin));
			fields.connection = connection;
		});
	}

	public static Secrets.Secret getClientSecret(ClientStorage storage, String modpackId, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		return read(storage, modpackId).secrets.get(AddressHelpers.formatAddress(origin));
	}

	/** Persists the origin's client secret; a null secret removes the stored one, because absence is stored as absence. */
	public static void saveClientSecret(
			ClientStorage storage,
			String modpackId,
			InetSocketAddress origin,
			Secrets.Secret secret) throws IOException {
		if (origin == null) throw new IllegalArgumentException("Origin is required");
		if (secret != null && secret.secret().isBlank()) throw new IllegalArgumentException("Secret is blank");
		update(storage, modpackId, fields -> {
			String formattedOrigin = AddressHelpers.formatAddress(origin);
			if (secret == null) fields.secrets.remove(formattedOrigin);
			else fields.secrets.put(formattedOrigin, secret);
		});
	}

	/** Persists the route a live head arrived over and the secret its login issued. */
	static void saveRoute(
			ClientStorage storage,
			String modpackId,
			ConnectionJsons.ConnectionInfo connection,
			Secrets.Secret secret) throws IOException {
		saveConnection(storage, modpackId, connection);
		saveClientSecret(storage, modpackId, connection.origin, secret);
	}

	/** The stored connection, or null when there is none this computer can read. */
	static ConnectionJsons.ConnectionInfo connectionOrNull(ClientStorage storage, String modpackId) {
		try {
			return getConnection(storage, modpackId);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("Cannot read the stored connection for modpack {}", modpackId, e);
			return null;
		}
	}

	/** Installed packs on the active pack's origin, excluding the active pack: leftovers that lost their identity. */
	public static List<String> staleSameOriginPackIds(ClientStorage storage, String activeModpackId)
			throws IOException {
		ConnectionJsons.ConnectionInfo active = getConnection(storage, activeModpackId);
		if (active == null || active.origin == null) return List.of();
		String activeId = ModpackId.requireValid(activeModpackId);
		return originConnections(storage, AddressHelpers.formatAddress(active.origin), activeId).stream()
				.map(OriginConnection::modpackId)
				.toList();
	}

	/** The pack whose origin matches this join, active first: a synced client skips the optional-pack offer. */
	public record OriginConnection(String modpackId, ConnectionJsons.ConnectionInfo connection) {}

	public static OriginConnection connectionForOrigin(ClientStorage storage, InetSocketAddress origin)
			throws IOException {
		if (origin == null) return null;
		String joiningOrigin = AddressHelpers.formatAddress(origin);
		String active = storage.activeModpackId();
		if (!active.isBlank()) {
			OriginConnection originConnection = originConnection(storage, active, joiningOrigin);
			if (originConnection != null) return originConnection;
		}
		List<OriginConnection> connections = originConnections(storage, joiningOrigin, active);
		return connections.isEmpty() ? null : connections.get(0);
	}

	private static List<OriginConnection> originConnections(ClientStorage storage, String origin, String excludeId)
			throws IOException {
		List<OriginConnection> connections = new ArrayList<>();
		for (String modpackId : new ClientGenerationStore(storage).installedPackIds()) {
			if (modpackId.equals(excludeId)) continue;
			OriginConnection connection = originConnection(storage, modpackId, origin);
			if (connection != null) connections.add(connection);
		}
		return connections;
	}

	private static OriginConnection originConnection(ClientStorage storage, String modpackId, String joiningOrigin) {
		try {
			ConnectionJsons.ConnectionInfo connection = getConnection(storage, modpackId);
			if (connection != null && connection.origin != null
					&& AddressHelpers.formatAddress(connection.origin).equals(joiningOrigin)) {
				return new OriginConnection(modpackId, connection);
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.warn(
					"Cannot read the connection record of modpack {}; it does not count as synced here", modpackId, e);
		}
		return null;
	}

	private static Path file(ClientStorage storage, String modpackId) {
		return storage.connectionFile(ModpackId.requireValid(modpackId));
	}

	private static Durable.Unique<ConnectionJsons.ConnectionRecordFields> document(
			ClientStorage storage,
			String modpackId) {
		Path file = file(storage, modpackId);
		return Durable.unique(
				file, ConnectionJsons.ConnectionRecordFields.class, "Connection record", ConnectionStore::normalized,
				Durable.Options.defaults().withLockPath(storage.connectionLockFile(modpackId)));
	}

	private static ConnectionJsons.ConnectionRecordFields normalized(ConnectionJsons.ConnectionRecordFields fields) {
		if (fields.secrets == null) fields.secrets = new HashMap<>();
		return fields;
	}
}
