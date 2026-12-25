package pl.skidam.automodpack_core.auth;

import static pl.skidam.automodpack_core.storage.StoragePaths.PROVISIONING_SECRET_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;

/** Operator provisioning secret. Lives in credentials/, not server.conf. */
public final class ProvisioningSecretStore {
	private static final WatchedFile<String> SECRET = new WatchedFile<>(
			PROVISIONING_SECRET_FILE, "the provisioning secret", "AutoModpack Provisioning Secret Refresher #%d",
			null) {
		@Override
		protected String read() throws IOException {
			return readFile(PROVISIONING_SECRET_FILE);
		}
	};
	private static volatile boolean loaded;
	private static boolean inMemory; // guarded by the class lock

	private ProvisioningSecretStore() {}

	/**
	 * The secret as the background stamp watcher last published. A validating request only reads this snapshot: it never
	 * stats the file, so unknown bearer tokens cannot park the Netty event loop on disk IO.
	 */
	public static String get() {
		if (!loaded) initialize();
		return SECRET.value();
	}

	private static synchronized void initialize() {
		if (loaded) return;
		try {
			SECRET.load();
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read provisioning secret", e);
		}
		loaded = true;
		inMemory = false;
		SECRET.startRefresher();
	}

	public static synchronized String ensure() {
		if (!loaded) initialize();
		else refresh();
		String current = SECRET.value();
		if (current != null) return current;
		String generated = Secrets.generateSecret().secret();
		writeFile(PROVISIONING_SECRET_FILE, generated);
		SECRET.publish(generated);
		inMemory = false;
		SECRET.startRefresher();
		return generated;
	}

	/** The secret stored at {@code file}, creating and persisting one when absent; a game-directory-aware sibling of {@link #ensure()}. */
	public static synchronized String ensure(Path file) {
		Path normalized = file.toAbsolutePath().normalize();
		if (normalized.equals(PROVISIONING_SECRET_FILE.toAbsolutePath().normalize())) return ensure();
		String existing;
		try {
			existing = readFile(normalized);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read provisioning secret", e);
		}
		if (existing != null) return existing;
		String generated = Secrets.generateSecret().secret();
		writeFile(normalized, generated);
		return generated;
	}

	static synchronized void load(String secret) {
		SECRET.stopRefresher();
		SECRET.override(secret == null ? null : Secrets.normalizeProvisioningSecret(secret));
		loaded = true;
		inMemory = true;
	}

	static synchronized void reset() {
		SECRET.stopRefresher();
		SECRET.override(null);
		loaded = false;
		inMemory = false;
	}

	static synchronized void refresh() {
		if (loaded && !inMemory) SECRET.refresh();
	}

	private static String readFile(Path file) throws IOException {
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new ConfigTools.ConfigException(
					"Provisioning secret is not a regular file: " + file.toAbsolutePath().normalize());
		}
		String value = Files.readString(file, StandardCharsets.UTF_8).trim();
		if (value.isEmpty()) return null;
		try {
			return Secrets.normalizeProvisioningSecret(value);
		} catch (IllegalArgumentException e) {
			throw new ConfigTools.ConfigParseException("Provisioning secret content is invalid", e);
		}
	}

	private static void writeFile(Path file, String secret) {
		Path normalized = file.toAbsolutePath().normalize();
		try {
			DurableFiles.writeAtomicPrivate(normalized, (secret + "\n").getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to save provisioning secret", e);
		}
	}
}
