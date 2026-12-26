package pl.skidam.automodpack_core.auth;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

	static class SecretsCache extends WatchedFile<Map<String, IssuedSecret>> {
		private static final Pattern KEY_SHAPE = Pattern.compile("[0-9a-f]{64}");
		private static final String DESCRIPTION = "Host secrets";

		private final Durable.Rebuildable<SecretsFields> document;

		SecretsCache(Path file) {
			super(file, "the shared host secrets", "AutoModpack Secrets Refresher #%d", Map.of());
			this.document = Durable.rebuildable(file, SecretsFields.class, DESCRIPTION, SecretsCache::validated);
			refresh();
			startRefresher();
		}

		/**
		 * The issued secret presented by a client, or null when no key was ever issued it. The folder may be shared by
		 * several server processes, so a background refresher republishes the immutable snapshot at most once a second.
		 * This call only reads that snapshot: no file IO, no file lock, and no blocking on the caller's thread.
		 */
		public IssuedSecret bySecret(String secret) {
			return secret == null ? null : value().get(hash(secret));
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
		}

		/** {@code held} while it is stored for this player and unexpired, else a fresh secret that replaces the player's others. */
		synchronized Secrets.Secret keepOrIssue(String playerId, Secrets.Secret held, String playerName) {
			IssuedSecret issued = held == null ? null : bySecret(held.secret());
			long now = System.currentTimeMillis() / 1000;
			if (issued != null && issued.playerId().equals(playerId)
					&& issued.timestamp() + ServerConfigStore.current().secretLifetime * 3600 > now) {
				return held;
			}
			Secrets.Secret fresh = Secrets.generateSecret();
			save(playerId, fresh, playerName);
			return fresh;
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
		}

		@Override
		protected Map<String, IssuedSecret> read() throws IOException {
			return FileLocks.withLock(document.lockPath(), () -> Map.copyOf(readUnlocked()));
		}

		/** Applies one change under the file lock and republishes the secrets; false leaves the file untouched. */
		private void mutate(Function<Map<String, IssuedSecret>, Boolean> change) throws IOException {
			FileLocks.withLock(document.lockPath(), () -> {
				Map<String, IssuedSecret> fresh = readUnlocked();
				if (!change.apply(fresh)) return null;
				SecretsFields fields = new SecretsFields();
				fields.secrets = fresh;
				// The issuing side trusts its caller and writes without the read validator; the validating fate boundary is the read. Same bytes as Durable's pretty serializer.
				document.writeUnlockedUnvalidated(fields);
				publish(Map.copyOf(fresh));
				return null;
			});
		}

		private Map<String, IssuedSecret> readUnlocked() throws IOException {
			return new ConcurrentHashMap<>(document.readUnlocked().map(fields -> fields.secrets).orElseGet(Map::of));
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

	/** Every player holding a secret, from the same in-memory snapshot. */
	public static Collection<IssuedSecret> hostSecretHolders() {
		return hostSecrets().value().values();
	}

	/**
	 * The secret one game connection downloads with; {@code held} is what that connection got before, or null. A new one
	 * revokes the old, so issuing one per notice would cut off a running download and the copy the client saved.
	 */
	public static Secrets.Secret keepOrIssueHostSecret(String playerId, Secrets.Secret held, String playerName) {
		return hostSecrets().keepOrIssue(playerId, held, playerName);
	}

	public static void removeHostSecret(String playerId) {
		hostSecrets().removeByPlayer(playerId);
	}
}
