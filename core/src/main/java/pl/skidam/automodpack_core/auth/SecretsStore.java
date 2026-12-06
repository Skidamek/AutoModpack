package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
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

public class SecretsStore {
	private static final Logger LOGGER = LogManager.getLogger(SecretsStore.class);

	static class SecretsCache {
		private static final Pattern KEY_SHAPE = Pattern.compile("[0-9a-f]{64}");
		private static final String DESCRIPTION = "Host secrets";

		private static final long RELOAD_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
		private static final long NEVER_RELOADED = Long.MIN_VALUE;

		private volatile ConcurrentMap<String, IssuedSecret> cache = new ConcurrentHashMap<>();
		// A miss reloads the shared document at most once a second, so a bogus token flood costs one locked read per
		// second instead of one per request on the Netty event loop.
		private volatile long lastReloadNanos = NEVER_RELOADED;
		private final Object reloadGate = new Object();
		private final AtomicLong documentReads = new AtomicLong();
		private final Path file;

		SecretsCache(Path file) {
			this.file = file;
		}

		/** How many times this cache read the secrets document, a direct measure of the reload traffic it causes. */
		long documentReads() {
			return documentReads.get();
		}

		/**
		 * The issued secret presented by a client, or null when no key was ever issued it. The folder may be shared by
		 * several server processes, so a cache miss reloads the document, but only once a second. DownloadManager retries
		 * a failed task immediately (no scheduled delay, MAX_DOWNLOAD_ATTEMPTS = 2), so a secret another process saved
		 * becomes valid on the client's next attempt instead of costing every bogus token a locked file read.
		 */
		public IssuedSecret bySecret(String secret) {
			if (secret == null) return null;
			String key = hash(secret);
			IssuedSecret issued = cache.get(key);
			if (issued != null) return issued;
			if (!reloadIfDue()) return null;
			return cache.get(key);
		}

		/** The first miss always reloads; later misses share one reload per second, and only the winner reads the file. */
		private boolean reloadIfDue() {
			long now = System.nanoTime();
			synchronized (reloadGate) {
				if (lastReloadNanos != NEVER_RELOADED && now - lastReloadNanos < RELOAD_INTERVAL_NANOS) return false;
				lastReloadNanos = now;
			}
			try {
				FileLocks.withLock(lockFile(), () -> {
					cache = new ConcurrentHashMap<>(readSecrets());
					return null;
				});
				return true;
			} catch (IOException | ConfigTools.ConfigException e) {
				LOGGER.error("Failed to read the shared host secrets, rejecting the presented secret", e);
				return false;
			}
		}

		public synchronized void save(String playerId, Secrets.Secret secret, String playerName) throws IllegalArgumentException {
			if (playerId == null || playerId.isBlank() || secret == null || secret.secret().isBlank() || playerName == null || playerName.isBlank())
				throw new IllegalArgumentException("Player id, secret and player name cannot be null or blank");
			String key = hash(secret.secret());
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
		}

		public synchronized void removeByPlayer(String playerId) {
			if (playerId == null || playerId.isBlank()) return;
			try {
				mutate(fresh -> fresh.values().removeIf(existing -> existing != null && playerId.equals(existing.playerId())));
			} catch (IOException e) {
				LOGGER.warn("Failed to revoke unused host secret for {}", playerId, e);
			}
		}

		/** Applies one change under the file lock and republishes the cache; false leaves the file untouched. */
		private void mutate(Function<Map<String, IssuedSecret>, Boolean> change) throws IOException {
			FileLocks.withLock(lockFile(), () -> {
				Map<String, IssuedSecret> fresh = readSecrets();
				if (!change.apply(fresh)) return null;
				write(fresh);
				cache = new ConcurrentHashMap<>(fresh);
				return null;
			});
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

	private static String hash(String secret) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is unavailable", e);
		}
	}

	private static final SecretsCache hostSecrets = new SecretsCache(StoragePaths.SERVER_SECRETS_FILE);

	public static IssuedSecret getHostSecret(String secret) {
		return hostSecrets.bySecret(secret);
	}

	public static void saveHostSecret(String playerId, Secrets.Secret secret, String playerName) {
		hostSecrets.save(playerId, secret, playerName);
	}

	public static void removeHostSecret(String playerId) {
		hostSecrets.removeByPlayer(playerId);
	}
}
