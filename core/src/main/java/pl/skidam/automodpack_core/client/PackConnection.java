package pl.skidam.automodpack_core.client;

import java.io.IOException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * One session's way to its pack's server. It starts with the connection of the server being joined, with the name of a
 * pack whose saved connection is opened only when something has to be fetched, or with neither and stays offline.
 */
final class PackConnection implements AutoCloseable {
	private static final Logger LOGGER = LogManager.getLogger(PackConnection.class);

	private final ClientStorage storage;
	private final String storedModpackId;
	private final boolean storedMayAskUser;
	private final boolean fromServer;
	private ConnectionJsons.ConnectionInfo info;
	private PackTransport transport;
	private boolean closed;

	PackConnection(ClientStorage storage, PackSession.Source source) {
		this.storage = storage;
		this.info = source.connection();
		this.transport = source.transport();
		this.storedModpackId = source.storedModpackId();
		this.storedMayAskUser = source.storedMayAskUser();
		this.fromServer = info != null;
	}

	/** Whether a server this client is joining, or is on, asked for this session; the player's own switch never counts. */
	boolean fromServer() {
		return fromServer;
	}

	/** The server's address for a screen; empty while no connection is known. */
	synchronized String origin() {
		return info == null ? "" : info.origin.getHostString() + ":" + info.origin.getPort();
	}

	void requireLive() throws IOException {
		synchronized (this) {
			if (info == null || !info.isComplete()) throw new IOException("Modpack connection is unavailable");
		}
		transport();
	}

	/** Saves the connection a committed pack came from, so its next sync finds the server. */
	void remember(String modpackId) {
		ConnectionJsons.ConnectionInfo current;
		synchronized (this) {
			current = info;
		}
		if (current == null || !current.isComplete()) return;
		try {
			ConnectionStore.saveConnection(storage, modpackId, current);
		} catch (IOException e) {
			LOGGER.warn(
					"Modpack generation committed, but the connection record could not be saved; the next sync rewrites it",
					e);
		}
	}

	/** The transfer session, opened from the saved connection on first need; a switch never resolves a head to get one. */
	PackTransport transport() throws IOException {
		synchronized (this) {
			if (transport != null && !closed) return transport;
			if (closed || storedModpackId == null) throw unavailable();
		}
		// Opening may ask the player about a certificate, so it runs outside the lock a cancel needs.
		PackTransport opened;
		ConnectionJsons.ConnectionInfo stored;
		try {
			ModpackSync.Seeded seeded = ModpackSync.seed(storage, storedModpackId);
			if (seeded == null) throw new IOException("Saved modpack connection is unavailable");
			stored = seeded.connection();
			opened = ModpackSync.openTransport(stored, seeded.secret(), storedMayAskUser);
		} catch (IOException e) {
			throw e;
		} catch (Exception e) {
			throw new IOException("Could not open the modpack transfer session", e);
		}
		synchronized (this) {
			if (!closed && transport == null) {
				info = stored;
				transport = opened;
				return transport;
			}
			opened.close();
			if (closed) throw unavailable();
			return transport;
		}
	}

	private static IOException unavailable() {
		return new IOException("Modpack transfer session is unavailable");
	}

	@Override
	public synchronized void close() {
		closed = true;
		if (transport != null) transport.close();
		transport = null;
	}
}
