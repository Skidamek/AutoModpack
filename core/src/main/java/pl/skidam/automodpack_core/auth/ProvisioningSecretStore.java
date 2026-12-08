package pl.skidam.automodpack_core.auth;

import static pl.skidam.automodpack_core.storage.StoragePaths.PROVISIONING_SECRET_FILE;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.utils.Threads;

/** Operator provisioning secret. Lives in credentials/, not server.conf. */
public final class ProvisioningSecretStore {
	private static final Logger LOGGER = LogManager.getLogger(ProvisioningSecretStore.class);
	// Receipt: one stat per second over a tiny operator-written file; rotation and creation land well inside a login while the IO is negligible.
	private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

	/** The provisioning file as the refresher last saw it; a matching stamp never re-reads it. */
	private record FileStamp(FileTime lastModified, long size, Object fileKey) {
		static final FileStamp ABSENT = new FileStamp(null, -1L, null);

		static FileStamp read(Path file) throws IOException {
			try {
				BasicFileAttributes attributes = Files
						.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				return new FileStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
			} catch (NoSuchFileException e) {
				return ABSENT;
			}
		}

		boolean matches(FileStamp other) {
			return other != null && size == other.size && Objects.equals(lastModified, other.lastModified)
					&& Objects.equals(fileKey, other.fileKey);
		}
	}

	private static volatile String cached;
	private static volatile boolean loaded;
	// Guarded by the class lock, together with the refresher and the non-volatile fields below.
	private static boolean inMemory;
	private static FileStamp stamp = FileStamp.ABSENT;
	private static ScheduledExecutorService refresher;

	private ProvisioningSecretStore() {}

	/**
	 * The secret as the background stamp watcher last published. A validating request only reads this snapshot: it never
	 * stats the file, so unknown bearer tokens cannot park the Netty event loop on disk IO.
	 */
	public static String get() {
		if (!loaded) initialize();
		return cached;
	}

	private static synchronized void initialize() {
		if (loaded) return;
		FileStamp current = readStamp();
		String value = current.equals(FileStamp.ABSENT) ? null : readFile();
		cached = value;
		stamp = current;
		loaded = true;
		inMemory = false;
		startRefresher();
	}

	public static synchronized String ensure() {
		if (!loaded) initialize();
		else refresh();
		if (cached != null) return cached;
		cached = Secrets.generateSecret().secret();
		writeFile(PROVISIONING_SECRET_FILE, cached);
		stamp = readStamp();
		inMemory = false;
		startRefresher();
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
		stopRefresher();
		cached = secret == null ? null : Secrets.normalizeProvisioningSecret(secret);
		loaded = true;
		inMemory = true;
		stamp = FileStamp.ABSENT;
	}

	static synchronized void reset() {
		stopRefresher();
		cached = null;
		loaded = false;
		inMemory = false;
		stamp = FileStamp.ABSENT;
	}

	/** One refresh pass: stat first, and only read the file when its stamp actually changed. Deletions revoke; creations appear. */
	private static synchronized void refresh() {
		if (!loaded || inMemory) return;
		FileStamp current = readStamp();
		if (current.matches(stamp)) return;
		stamp = current;
		if (current.equals(FileStamp.ABSENT)) {
			cached = null;
			return;
		}
		try {
			cached = readFile();
		} catch (ConfigTools.ConfigException e) {
			// A bad rotation must revoke, not keep the previous secret alive; the next file change retries the read.
			LOGGER.error("Failed to refresh the provisioning secret; it stays rejected until the file is fixed", e);
			cached = null;
		}
	}

	private static void startRefresher() {
		if (inMemory || refresher != null) return;
		ScheduledExecutorService executor = Executors
				.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpack Provisioning Secret Refresher #%d"));
		refresher = executor;
		executor.scheduleWithFixedDelay(
				ProvisioningSecretStore::refresh, REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS,
				TimeUnit.MILLISECONDS);
	}

	private static void stopRefresher() {
		ScheduledExecutorService executor = refresher;
		refresher = null;
		if (executor != null) executor.shutdownNow();
	}

	private static FileStamp readStamp() {
		try {
			return FileStamp.read(PROVISIONING_SECRET_FILE);
		} catch (IOException e) {
			return FileStamp.ABSENT;
		}
	}

	private static String readFile() {
		return readFile(PROVISIONING_SECRET_FILE);
	}

	private static String readFile(Path file) {
		if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
		if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
			throw new ConfigTools.ConfigException(
					"Provisioning secret is not a regular file: " + file.toAbsolutePath().normalize());
		}
		try {
			String value = Files.readString(file, StandardCharsets.UTF_8).trim();
			if (value.isEmpty()) return null;
			return Secrets.normalizeProvisioningSecret(value);
		} catch (IOException e) {
			throw new ConfigTools.ConfigException("Failed to read provisioning secret", e);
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
