package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.AuthJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.FileLocks;
import pl.skidam.automodpack_core.utils.Threads;

public class SecretsStore {
	private static final Logger LOGGER = LogManager.getLogger(SecretsStore.class);

	static class SecretsCache {
		private static final Pattern KEY_SHAPE = Pattern.compile("[0-9a-f]{64}");
		private static final String DESCRIPTION = "Host secrets";

		private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

		private volatile HostSecrets snapshot;
		private volatile ScheduledExecutorService refresher;
		private final AtomicBoolean refresherRunning = new AtomicBoolean();
		private final AtomicLong documentReads = new AtomicLong();
		private volatile String refreshThreadName;
		private final Path file;

		SecretsCache(Path file) {
			this.file = file;
			this.snapshot = HostSecrets.empty(DocumentStamp.ABSENT);
			loadInitial();
			startRefresher();
		}

		/** How many times this cache read the secrets document, a direct measure of the reload traffic it causes. */
		long documentReads() {
			return documentReads.get();
		}

		/** The thread that last ran the refresher, so a test can prove the disk work never lands on an event loop. */
		String refreshThreadName() {
			return refreshThreadName;
		}

		/**
		 * The issued secret presented by a client, or null when no key was ever issued it. The folder may be shared by
		 * several server processes, so a background refresher republishes the immutable snapshot at most once a second.
		 * This call only reads that snapshot: no file IO, no file lock, and no blocking on the caller's thread.
		 */
		public IssuedSecret bySecret(String secret) {
			return snapshot.bySecret(secret);
		}

		public synchronized void save(String playerId, Secrets.Secret secret, String playerName) throws IllegalArgumentException {
			if (playerId == null || playerId.isBlank() || secret == null || secret.secret().isBlank() || playerName == null || playerName.isBlank())
				throw new IllegalArgumentException("Player id, secret and player name cannot be null or blank");
			String key = HostSecrets.hash(secret.secret());
			IssuedSecret issued = new IssuedSecret(playerId, secret.timestamp(), playerName);
			try {
				mutate(fresh -> {
					fresh.values().removeIf(existing -> existing != null && playerId.equals(existing.playerId()));
					fresh.put(key, issued);
					long lifetimeSeconds = ServerConfigStore.current().secretLifetime * 3600;
					long now = System.currentTimeMillis() / 1000;
					fresh.values().removeIf(existing -> existing == null || existing.timestamp() == null || existing.timestamp() + lifetimeSeconds <= now);
					return true;
				});
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to save the host secrets", e);
			}
			startRefresher();
		}

		public synchronized void removeByPlayer(String playerId) {
			if (playerId == null || playerId.isBlank()) return;
			try {
				mutate(fresh -> fresh.values().removeIf(existing -> existing != null && playerId.equals(existing.playerId())));
			} catch (IOException e) {
				LOGGER.warn("Failed to revoke unused host secret for {}", playerId, e);
			}
			startRefresher();
		}

		/** Starts the one daemon that keeps the snapshot current; hosting starts it before any listener answers. */
		public void startRefresher() {
			if (!refresherRunning.compareAndSet(false, true)) return;
			ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpack Secrets Refresher #%d"));
			refresher = executor;
			executor.scheduleWithFixedDelay(this::refresh, REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
		}

		/** Stops the daemon on server stop; a later save or hosting start brings it back. */
		public void stopRefresher() {
			refresherRunning.set(false);
			ScheduledExecutorService executor = refresher;
			refresher = null;
			if (executor != null) executor.shutdownNow();
		}

		private void loadInitial() {
			try {
				FileLocks.withLock(lockFile(), () -> {
					snapshot = readSnapshot();
					return null;
				});
			} catch (IOException | ConfigTools.ConfigException e) {
				LOGGER.error("Failed to read the shared host secrets, every host secret stays rejected until the document is readable", e);
			}
		}

		/** One refresh pass: stat first, and only take the lock and read when the document actually changed. */
		private void refresh() {
			refreshThreadName = Thread.currentThread().getName();
			try {
				if (snapshot.stamp().matches(DocumentStamp.read(file))) return;
				synchronized (this) {
					if (snapshot.stamp().matches(DocumentStamp.read(file))) return;
					FileLocks.withLock(lockFile(), () -> {
						DocumentStamp stamp = DocumentStamp.read(file);
						if (!snapshot.stamp().matches(stamp)) snapshot = readSnapshot(stamp);
						return null;
					});
				}
			} catch (IOException | ConfigTools.ConfigException e) {
				LOGGER.error("Failed to refresh the shared host secrets, the previous snapshot stays in force", e);
			}
		}

		/** Applies one change under the file lock and republishes the snapshot; false leaves the file untouched. */
		private void mutate(Function<Map<String, IssuedSecret>, Boolean> change) throws IOException {
			FileLocks.withLock(lockFile(), () -> {
				Map<String, IssuedSecret> fresh = readSecrets();
				if (!change.apply(fresh)) return null;
				write(fresh);
				snapshot = HostSecrets.of(fresh, DocumentStamp.read(file));
				return null;
			});
		}

		private HostSecrets readSnapshot() throws IOException {
			return readSnapshot(DocumentStamp.read(file));
		}

		private HostSecrets readSnapshot(DocumentStamp stamp) {
			if (stamp.equals(DocumentStamp.ABSENT)) return HostSecrets.empty(stamp);
			return HostSecrets.of(readSecrets(), stamp);
		}

		private Map<String, IssuedSecret> readSecrets() {
			documentReads.incrementAndGet();
			try {
				return new ConcurrentHashMap<>(ConfigTools.readState(file, AuthJsons.SecretsFields.class, DESCRIPTION, SecretsCache::validated).orElseGet(Map::of));
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to read " + DESCRIPTION, e);
			}
		}

		private void write(Map<String, IssuedSecret> secrets) throws IOException {
			AuthJsons.SecretsFields fields = new AuthJsons.SecretsFields();
			fields.secrets = new ConcurrentHashMap<>(secrets);
			ConfigTools.writeAtomic(file, fields);
		}

		private static Map<String, IssuedSecret> validated(AuthJsons.SecretsFields fields) {
			if (fields == null || fields.secrets == null) return Map.of();
			for (var entry : fields.secrets.entrySet()) {
				if (!KEY_SHAPE.matcher(entry.getKey()).matches()) throw new ConfigTools.ConfigParseException(DESCRIPTION + " key is not a lowercase SHA-256 hex digest: " + entry.getKey());
				IssuedSecret issued = entry.getValue();
				if (issued == null || issued.playerId() == null || issued.playerId().isBlank()) throw new ConfigTools.ConfigParseException(DESCRIPTION + " entry " + entry.getKey() + " has no player id");
				try {
					UUID.fromString(issued.playerId());
				} catch (IllegalArgumentException e) {
					throw new ConfigTools.ConfigParseException(DESCRIPTION + " entry " + entry.getKey() + " has a player id that is not a UUID: " + issued.playerId(), e);
				}
				if (issued.name() == null || issued.name().isBlank()) throw new ConfigTools.ConfigParseException(DESCRIPTION + " entry " + entry.getKey() + " has no player name");
				if (issued.timestamp() == null || issued.timestamp() <= 0) throw new ConfigTools.ConfigParseException(DESCRIPTION + " entry " + entry.getKey() + " has no issue timestamp");
			}
			return fields.secrets;
		}

		private Path lockFile() {
			return file.resolveSibling(file.getFileName() + ".lock");
		}
	}

	private static volatile SecretsCache hostSecrets;

	private static SecretsCache hostSecrets() {
		SecretsCache cache = hostSecrets;
		if (cache != null) return cache;
		synchronized (SecretsStore.class) {
			if (hostSecrets == null) hostSecrets = new SecretsCache(StoragePaths.SERVER_SECRETS_FILE);
			return hostSecrets;
		}
	}

	/** Starts the shared snapshot refresher before hosting begins so the first request never reads the document. */
	public static void start() {
		hostSecrets().startRefresher();
	}

	/** Stops the refresher with the server; the daemon never outlives the hosting it serves. */
	public static void stop() {
		SecretsCache cache = hostSecrets;
		if (cache != null) cache.stopRefresher();
	}

	public static IssuedSecret getHostSecret(String secret) {
		return hostSecrets().bySecret(secret);
	}

	public static void saveHostSecret(String playerId, Secrets.Secret secret, String playerName) {
		hostSecrets().save(playerId, secret, playerName);
	}

	public static void removeHostSecret(String playerId) {
		hostSecrets().removeByPlayer(playerId);
	}
}
