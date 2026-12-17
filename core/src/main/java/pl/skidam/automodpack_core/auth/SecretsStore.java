package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.fs.FileLocks;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.json.Durable;
import pl.skidam.automodpack_core.storage.StoragePaths;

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

		private volatile Map<String, IssuedSecret> secrets = Map.of();
		private volatile FileStamp stamp = FileStamp.ABSENT;
		private volatile ScheduledExecutorService refresher;
		private volatile boolean stopped;
		private boolean ioFailing;
		private final Path file;
		private final Durable.Rebuildable<SecretsFields> document;

		SecretsCache(Path file) {
			this.file = file;
			this.document = Durable.rebuildable(file, SecretsFields.class, DESCRIPTION, SecretsCache::validated);
			try {
				FileLocks.withLock(document.lockPath(), () -> {
					reload(FileStamp.read(file));
					return null;
				});
			} catch (IOException e) {
				ioFailed(e);
			} catch (RuntimeException e) {
				secrets = Map.of();
				LOGGER.error(
						"Failed to read the shared host secrets, every host secret stays rejected until the document is readable",
						e);
			}
			startRefresher();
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
			refresher = RefreshLoop.start("AutoModpack Secrets Refresher #%d", this::refresh);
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

		/** One refresh pass: stat first, and only take the file lock and read when the document actually changed. */
		synchronized void refresh() {
			FileStamp current;
			try {
				current = FileStamp.read(file);
			} catch (IOException e) {
				ioFailed(e);
				return;
			}
			if (stamp.matches(current)) {
				ioFailing = false;
				return;
			}
			if (current.equals(FileStamp.ABSENT)) {
				stamp = current;
				secrets = Map.of();
				ioFailing = false;
				return;
			}
			try {
				FileLocks.withLock(document.lockPath(), () -> {
					reload(FileStamp.read(file));
					return null;
				});
			} catch (IOException e) {
				// Leave the stamp stale so the next tick retries an unreadable document instead of latching on its failed read.
				ioFailed(e);
			} catch (RuntimeException e) {
				secrets = Map.of();
				stamp = current;
				ioFailing = false;
				LOGGER.error(
						"Failed to refresh the shared host secrets, every host secret stays rejected until the document is readable",
						e);
			}
		}

		private void ioFailed(IOException failure) {
			secrets = Map.of();
			stamp = FileStamp.ABSENT;
			if (ioFailing) return;
			ioFailing = true;
			LOGGER.error(
					"Failed to refresh the shared host secrets, every host secret stays rejected until the document is readable",
					failure);
		}

		/** Applies one change under the file lock and republishes the secrets; false leaves the file untouched. */
		private void mutate(Function<Map<String, IssuedSecret>, Boolean> change) throws IOException {
			FileLocks.withLock(document.lockPath(), () -> {
				Map<String, IssuedSecret> fresh = readSecrets();
				if (!change.apply(fresh)) return null;
				write(fresh);
				secrets = Map.copyOf(fresh);
				stamp = FileStamp.read(file);
				ioFailing = false;
				return null;
			});
		}

		private void reload(FileStamp current) throws IOException {
			Map<String, IssuedSecret> fresh = current.equals(FileStamp.ABSENT) ? Map.of() : readSecrets();
			stamp = current;
			secrets = current.equals(FileStamp.ABSENT) ? Map.of() : Map.copyOf(fresh);
			ioFailing = false;
		}

		private Map<String, IssuedSecret> readSecrets() throws IOException {
			return new ConcurrentHashMap<>(document.readUnlocked().map(fields -> fields.secrets).orElseGet(Map::of));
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
