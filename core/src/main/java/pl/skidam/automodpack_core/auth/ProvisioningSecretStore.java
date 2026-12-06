package pl.skidam.automodpack_core.auth;

import static pl.skidam.automodpack_core.storage.StoragePaths.PROVISIONING_SECRET_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.utils.DurableFiles;

/** Operator provisioning secret. Lives in credentials/, not server.conf. */
public final class ProvisioningSecretStore {
	private static String cached;
	private static boolean loaded;
	private static boolean fileBacked;

	private ProvisioningSecretStore() {}

	/** The secret, or null. A disk-backed secret re-stats its file on every validation miss, revoking within the cache window. */
	public static synchronized String get() {
		if (!loaded) {
			cached = readFile();
			loaded = true;
			fileBacked = cached != null;
		} else if (fileBacked && !Files.exists(PROVISIONING_SECRET_FILE, LinkOption.NOFOLLOW_LINKS)) {
			return null;
		}
		return cached;
	}

	public static synchronized String ensure() {
		String existing = get();
		if (existing != null) return existing;
		cached = Secrets.generateSecret().secret();
		loaded = fileBacked = true;
		writeFile(PROVISIONING_SECRET_FILE, cached);
		return cached;
	}

	/** The secret stored at {@code file}, creating and persisting one when absent; a game-directory-aware sibling of {@link #ensure()}. */
	public static synchronized String ensure(Path file) {
		Path normalized = file.toAbsolutePath().normalize();
		if (normalized.equals(PROVISIONING_SECRET_FILE.toAbsolutePath().normalize())) return ensure();
		String existing = readFile(normalized);
		if (existing != null) return existing;
		String generated = Secrets.generateSecret().secret();
		writeFile(normalized, generated);
		return generated;
	}

	static synchronized void load(String secret) {
		cached = secret == null ? null : Secrets.normalizeProvisioningSecret(secret);
		loaded = true;
		fileBacked = false;
	}

	static synchronized void reset() {
		cached = null;
		loaded = fileBacked = false;
	}

	private static String readFile() {
		return readFile(PROVISIONING_SECRET_FILE);
	}

	private static String readFile(Path file) {
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
			throw new ConfigTools.ConfigException("Provisioning secret is not a regular file: " + file.toAbsolutePath().normalize());
		try {
			String value = Files.readString(file, StandardCharsets.UTF_8).trim();
			if (value.isEmpty()) return null;
			return Secrets.normalizeProvisioningSecret(value);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read provisioning secret", e);
		}
	}

	private static void writeFile(String secret) {
		writeFile(PROVISIONING_SECRET_FILE, secret);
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
