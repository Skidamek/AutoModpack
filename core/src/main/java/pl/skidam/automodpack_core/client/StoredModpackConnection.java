package pl.skidam.automodpack_core.client;

import java.io.IOException;

import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.protocol.DownloadClient;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.Throwables;

/** Owns one transfer session opened from a stored per-modpack route; the route's head fetch lives in {@link ModpackSync}. */
public final class StoredModpackConnection implements AutoCloseable {
	private final ConnectionJsons.ConnectionInfo connection;
	private PackTransport transport;

	private StoredModpackConnection(ConnectionJsons.ConnectionInfo connection, PackTransport transport) {
		this.connection = connection;
		this.transport = transport;
	}

	/** A stored connection seeded with its exact certificate pin and the client secret its login issued, when it issued one. */
	public record Seeded(ConnectionJsons.ConnectionInfo connection, Secrets.Secret secret) {}

	/** Loads the stored connection route and seeds its fingerprint-checked connection and secret; null when no complete connection is stored. */
	public static Seeded seed(ClientStorage storage, String modpackId) throws IOException {
		ConnectionJsons.ConnectionInfo stored = ConnectionStore.getConnection(storage, modpackId);
		if (stored == null || stored.connectionMode == null || stored.origin == null || stored.endpoint == null) return null;
		ConnectionJsons.ConnectionInfo connection = new ConnectionJsons.ConnectionInfo(stored.origin, stored.endpoint, stored.connectionMode,
				CertificateTrustStore.getFingerprint(stored.origin));
		stored.approvedOrigins().forEach(connection::approveOrigin);
		return new Seeded(connection, ConnectionStore.getClientSecret(storage, modpackId, stored.origin));
	}

	/** Thrown when the server endpoint could not be reached (offline, refused, DNS failure, timeout). */
	public static final class ServerUnreachableException extends IOException {
		public ServerUnreachableException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	/**
	 * Opens only the stored route's transfer session. No head is fetched or resolved, so the caller's already-resolved
	 * target stays authoritative.
	 */
	public static StoredModpackConnection openTransport(ClientStorage storage, String modpackId, boolean allowAskingUser) throws Exception {
		Seeded seeded = seed(storage, modpackId);
		if (seeded == null) throw new IOException("Saved modpack connection is unavailable");
		ConnectionJsons.ConnectionInfo connection = seeded.connection();
		Secrets.Secret secret = seeded.secret();
		PackTransport opened;
		try {
			opened = ManifestFetcher.await(DownloadClient.createAsync(connection, secret == null ? null : secret.secret(), ManifestFetcher.manualValidationCallbackAsync(connection, allowAskingUser)),
					null, null);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw e;
		} catch (Exception e) {
			Throwable cause = Throwables.unwrap(e);
			String message = cause.getMessage() == null ? "Could not open the modpack transfer session" : cause.getMessage();
			if (ManifestFetcher.classify(cause).serverUnreachable()) throw new ServerUnreachableException(message, cause);
			if (cause instanceof RuntimeException runtime) throw runtime;
			throw cause instanceof Exception exception ? exception : new IOException(message, cause);
		}
		return new StoredModpackConnection(connection, opened);
	}

	/** The live transfer, or null after {@link #takeTransport} consumed it or {@link #close} ran. */
	public synchronized PackTransport transport() {
		return transport;
	}

	ConnectionJsons.ConnectionInfo connectionInfo() {
		return connection;
	}

	/** Transfers this session's transport ownership to the caller. This connection becomes empty. */
	synchronized PackTransport takeTransport() {
		if (transport == null) throw new IllegalStateException("Stored modpack transfer session was already consumed");
		PackTransport transferred = transport;
		transport = null;
		return transferred;
	}

	@Override
	public synchronized void close() {
		if (transport != null) {
			transport.close();
			transport = null;
		}
	}
}
