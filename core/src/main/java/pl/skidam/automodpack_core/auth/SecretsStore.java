package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.utils.Threads;

public class SecretsStore {
	private static final Logger LOGGER = LogManager.getLogger(SecretsStore.class);

	/** A host secret bound to the player identity it was issued to. A class, not a record: the gson shipped in 1.18 mc cannot read records. */
	public static class IssuedSecret {
		private String playerId;
		private Long timestamp;
		private String name;

		/** Gson 2.8.9 needs the no-arg constructor; fields stay non-final. */
		public IssuedSecret() {}

		public IssuedSecret(String playerId, long timestamp, String name) {
			this.playerId = playerId;
			this.timestamp = timestamp;
			this.name = name;
		}

		public String playerId() {
			return playerId;
		}

		public Long timestamp() {
			return timestamp;
		}

		public String name() {
			return name;
		}
	}

	/** The secrets document shape; Gson 2.8.9 needs its no-arg constructor and non-final fields. */
	static class SecretsFields {
		public Map<String, IssuedSecret> secrets = new HashMap<>();
	}

	/** The identity of the secrets document as the refresher last saw it, so an unchanged file is never read again. */
	private record DocumentStamp(FileTime lastModified, long size, Object fileKey) {
		static final DocumentStamp ABSENT = new DocumentStamp(null, -1L, null);

		static DocumentStamp read(Path file) throws IOException {
			try {
				BasicFileAttributes attributes = Files.readAttributes(file, BasicFileAttributes.class);
				return new DocumentStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey());
			} catch (NoSuchFileException e) {
				return ABSENT;
			}
		}

		boolean matches(DocumentStamp other) {
			return other != null && size == other.size && Objects.equals(lastModified, other.lastModified)
					&& Objects.equals(fileKey, other.fileKey);
		}
	}

	static String hash(String secret) {
		try {
			return HexFormat.of()
					.formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
	}

	static class SecretsCache {
		private static final Pattern KEY_SHAPE = Pattern.compile("[0-9a-f]{64}");
		private static final String DESCRIPTION = "Host secrets";
		private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

		private volatile Map<String, IssuedSecret> secrets = Map.of();
		private volatile DocumentStamp stamp = DocumentStamp.ABSENT;
		private volatile ScheduledExecutorService refresher;
		private volatile boolean stopped;
		private volatile String refreshThreadName;
		private final AtomicLong documentReads = new AtomicLong();
		private final Path file;
		private final Durable.Rebuildable<SecretsFields> document;

		SecretsCache(Path file) {
			this.file = file;
			this.document = Durable.rebuildable(file, SecretsFields.class, DESCRIPTION, SecretsCache::validated);
			try {
				FileLocks.withLock(document.lockPath(), () -> {
					reload(DocumentStamp.read(file));
					return null;
				});
			} catch (IOException | ConfigTools.ConfigException e) {
				LOGGER.error(
						"Failed to read the shared host secrets, every host secret stays rejected until the document is readable",
						e);
			}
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
			return secret == null ? null : secrets.get(hash(secret));
		}

		public synchronized void save(String playerId, Secrets.Secret secret, String playerName)
				throws IllegalArgumentException {
			if (playerId == null || playerId.isBlank() || secret == null || secret.secret().isBlank()
					|| playerName == null || playerName.isBlank()) {
				throw new IllegalArgumentException("Player id, secret and player name cannot be null or blank");
			}
			String key = hash(secret.secret());
			IssuedSecret issued = new IssuedSecret(playerId, secret.timestamp(), playerName);
			try {
				mutate(fresh -> {
					fresh.values().removeIf(existing -> existing != null && playerId.equals(existing.playerId()));
					fresh.put(key, issued);
					long lifetimeSeconds = ServerConfigStore.current().secretLifetime * 3600;
					long now = System.currentTimeMillis() / 1000;
					fresh.values()
							.removeIf(
									existing -> existing == null || existing.timestamp() == null
											|| existing.timestamp() + lifetimeSeconds <= now);
					return true;
				});
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to save the host secrets", e);
			}
			resumeRefresher();
		}

		public synchronized void removeByPlayer(String playerId) {
			if (playerId == null || playerId.isBlank()) return;
			try {
				mutate(
						fresh -> fresh.values()
								.removeIf(existing -> existing != null && playerId.equals(existing.playerId())));
			} catch (IOException e) {
				LOGGER.warn("Failed to revoke unused host secret for {}", playerId, e);
			}
			resumeRefresher();
		}

		/** Starts the one daemon that keeps the snapshot current; hosting starts it before any listener answers. */
		public synchronized void startRefresher() {
			stopped = false;
			if (refresher != null) return;
			ScheduledExecutorService executor = Executors
					.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpack Secrets Refresher #%d"));
			refresher = executor;
			executor.scheduleWithFixedDelay(
					this::refresh, REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
		}

		/** A save or revoke keeps the daemon alive, but never revives it after the hosting it served stopped. */
		private synchronized void resumeRefresher() {
			if (stopped) return;
			startRefresher();
		}

		/** Stops the daemon on server stop; only an explicit hosting start brings it back. */
		public synchronized void stopRefresher() {
			stopped = true;
			ScheduledExecutorService executor = refresher;
			refresher = null;
			if (executor != null) executor.shutdownNow();
		}

		/** Whether the refresher daemon is currently running, so a test can prove a stopped store stays stopped. */
		boolean isRefresherRunning() {
			return refresher != null;
		}

		/** One refresh pass: stat first, and only take the lock and read when the document actually changed. */
		private void refresh() {
			refreshThreadName = Thread.currentThread().getName();
			try {
				if (stamp.matches(DocumentStamp.read(file))) return;
				synchronized (this) {
					if (stamp.matches(DocumentStamp.read(file))) return;
					FileLocks.withLock(document.lockPath(), () -> {
						reload(DocumentStamp.read(file));
						return null;
					});
				}
			} catch (IOException | ConfigTools.ConfigException e) {
				LOGGER.error("Failed to refresh the shared host secrets, the previous snapshot stays in force", e);
			}
		}

		/** Applies one change under the file lock and republishes the secrets; false leaves the file untouched. */
		private void mutate(Function<Map<String, IssuedSecret>, Boolean> change) throws IOException {
			FileLocks.withLock(document.lockPath(), () -> {
				Map<String, IssuedSecret> fresh = readSecrets();
				if (!change.apply(fresh)) return null;
				write(fresh);
				secrets = Map.copyOf(fresh);
				stamp = DocumentStamp.read(file);
				return null;
			});
		}

		private void reload(DocumentStamp current) {
			secrets = current.equals(DocumentStamp.ABSENT) ? Map.of() : Map.copyOf(readSecrets());
			stamp = current;
		}

		private Map<String, IssuedSecret> readSecrets() {
			documentReads.incrementAndGet();
			try {
				return new ConcurrentHashMap<>(
						document.readUnlocked().map(fields -> fields.secrets).orElseGet(Map::of));
			} catch (IOException e) {
				throw new ConfigTools.ConfigException("Failed to read " + DESCRIPTION, e);
			}
		}

		private void write(Map<String, IssuedSecret> secrets) throws IOException {
			SecretsFields fields = new SecretsFields();
			fields.secrets = new ConcurrentHashMap<>(secrets);
			// The issuing side trusts its caller and writes without the read validator; the validating fate boundary is the read. Same bytes as Durable's pretty serializer.
			document.writeUnlockedUnvalidated(fields);
		}

		private static SecretsFields validated(SecretsFields fields) {
			if (fields == null) fields = new SecretsFields();
			if (fields.secrets == null) fields.secrets = new ConcurrentHashMap<>();
			for (var entry : fields.secrets.entrySet()) {
				if (!KEY_SHAPE.matcher(entry.getKey()).matches()) {
					throw new ConfigTools.ConfigParseException(
							DESCRIPTION + " key is not a lowercase SHA-256 hex digest: " + entry.getKey());
				}
				IssuedSecret issued = entry.getValue();
				if (issued == null || issued.playerId() == null || issued.playerId().isBlank()) {
					throw new ConfigTools.ConfigParseException(
							DESCRIPTION + " entry " + entry.getKey() + " has no player id");
				}
				try {
					UUID.fromString(issued.playerId());
				} catch (IllegalArgumentException e) {
					throw new ConfigTools.ConfigParseException(
							DESCRIPTION + " entry " + entry.getKey() + " has a player id that is not a UUID: "
									+ issued.playerId(),
							e);
				}
				if (issued.name() == null || issued.name().isBlank()) {
					throw new ConfigTools.ConfigParseException(
							DESCRIPTION + " entry " + entry.getKey() + " has no player name");
				}
				if (issued.timestamp() == null || issued.timestamp() <= 0) {
					throw new ConfigTools.ConfigParseException(
							DESCRIPTION + " entry " + entry.getKey() + " has no issue timestamp");
				}
			}
			return fields;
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
