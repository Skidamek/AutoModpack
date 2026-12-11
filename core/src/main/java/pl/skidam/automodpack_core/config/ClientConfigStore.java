package pl.skidam.automodpack_core.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.UnaryOperator;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;

/**
 * One instance's client config document: the current copy, the lock that serializes its read-modify-write, and the
 * durable file behind it.
 * A caller derives a new document from {@link #current()} and hands it to {@link #commit}, which writes and lands it as
 * one step, so a landing can never silently discard a concurrent one.
 */
public final class ClientConfigStore {
	private final Path file;
	private final Object lock = new Object();
	private volatile ClientConfigFieldsV3 current;

	public ClientConfigStore(Path file) {
		this.file = file;
	}

	/** The document, read once at boot and replaced by {@link #commit} or by a reopen; never null after a boot. */
	public ClientConfigFieldsV3 current() {
		return current;
	}

	/** Boot only: the process is still single-threaded, so the document lands without the lock and without a write. */
	public ClientConfigFieldsV3 adopt(ClientConfigFieldsV3 document) {
		current = document;
		return document;
	}

	/**
	 * Re-derives the document from the file. A storage is a re-creatable handle, so an instance that belongs to no live
	 * storage starts from what the file says instead of carrying a copy that no longer exists.
	 */
	public void adoptFromDisk() {
		ClientConfigFieldsV3 previous = current;
		current = TomlConfigs.read(file, ClientConfigFieldsV3.class)
				.orElse(previous != null ? previous : new ClientConfigFieldsV3());
	}

	/** A preference change: derive from the document, write it, land it, one critical section. */
	public ClientConfigFieldsV3 commit(UnaryOperator<ClientConfigFieldsV3> next) {
		synchronized (lock) {
			ClientConfigFieldsV3 landed = next.apply(current);
			write(landed);
			current = landed;
			return landed;
		}
	}

	private void write(ClientConfigFieldsV3 document) {
		try {
			TomlConfigs.save(file, document, ClientConfigFieldsV3.class);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save client configuration", e);
		}
	}
}
