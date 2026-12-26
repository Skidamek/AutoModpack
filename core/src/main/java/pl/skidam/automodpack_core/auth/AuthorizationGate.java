package pl.skidam.automodpack_core.auth;

import java.net.SocketAddress;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.SecretsStore.IssuedSecret;
import pl.skidam.automodpack_core.config.ServerConfigStore;

/**
 * Zero-TTL download authorization. Every request reads the current secrets snapshot and tick-published player access
 * snapshot in memory on the Netty event loop; a revoked or expired secret takes effect on the very next request. The
 * game side publishes the player access snapshot about once per second, and a snapshot older than 30 seconds answers
 * unavailable, so a whitelist or ban change stops downloads within 30 seconds even if the server tick stalls.
 */
public final class AuthorizationGate {
	private static final Logger LOGGER = LogManager.getLogger(AuthorizationGate.class);
	// Receipt: docs/security.mdx promises whitelist and ban changes stop downloads within 30 seconds.
	private static final long ACCESS_SNAPSHOT_STALE_NANOS = TimeUnit.SECONDS.toNanos(30);

	@FunctionalInterface
	public interface IssuedSecretLookup {
		IssuedSecret find(String secret);
	}

	private final IssuedSecretLookup secrets;
	private final Supplier<String> provisioningSecret;
	private final BooleanSupplier validateSecrets;
	private final LongSupplier secretLifetimeHours;
	private final LongSupplier nowSeconds;
	private final LongSupplier nanoClock;
	private volatile PublishedAccess publishedAccess;

	private record PublishedAccess(PlayerAccessSnapshot snapshot, long publishedAtNanos) {}

	public AuthorizationGate() {
		this(SecretsStore::getHostSecret, ProvisioningSecretStore::get,
				() -> ServerConfigStore.current().validateSecrets, () -> ServerConfigStore.current().secretLifetime,
				() -> System.currentTimeMillis() / 1000);
	}

	public AuthorizationGate(IssuedSecretLookup secrets, Supplier<String> provisioningSecret,
			BooleanSupplier validateSecrets, LongSupplier secretLifetimeHours, LongSupplier nowSeconds) {
		this(secrets, provisioningSecret, validateSecrets, secretLifetimeHours, nowSeconds, System::nanoTime);
	}

	AuthorizationGate(IssuedSecretLookup secrets, Supplier<String> provisioningSecret, BooleanSupplier validateSecrets,
			LongSupplier secretLifetimeHours, LongSupplier nowSeconds, LongSupplier nanoClock) {
		this.secrets = Objects.requireNonNull(secrets, "secrets");
		this.provisioningSecret = Objects.requireNonNull(provisioningSecret, "provisioning secret");
		this.validateSecrets = Objects.requireNonNull(validateSecrets, "validateSecrets");
		this.secretLifetimeHours = Objects.requireNonNull(secretLifetimeHours, "secret lifetime");
		this.nowSeconds = Objects.requireNonNull(nowSeconds, "clock");
		this.nanoClock = Objects.requireNonNull(nanoClock, "monotonic clock");
	}

	/** Replaces the immutable player access view; every call refreshes its freshness deadline. */
	public void publish(PlayerAccessSnapshot snapshot) {
		PlayerAccessSnapshot next = Objects.requireNonNull(snapshot, "player access snapshot");
		PublishedAccess current = publishedAccess;
		PlayerAccessSnapshot kept = current != null && next.equals(current.snapshot()) ? current.snapshot() : next;
		publishedAccess = new PublishedAccess(kept, nanoClock.getAsLong());
	}

	public PlayerAccessSnapshot accessSnapshot() {
		PublishedAccess current = publishedAccess;
		return current == null ? PlayerAccessSnapshot.unavailable() : current.snapshot();
	}

	public AccessVerdict evaluate(String bearer, SocketAddress remote) {
		if (!validateSecrets.getAsBoolean()) return AccessVerdict.ALLOWED;
		if (bearer == null || bearer.isBlank()) return AccessVerdict.DENIED;
		IssuedSecret issued = secrets.find(bearer);
		if (issued == null) {
			if (Secrets.matchesProvisioningSecret(bearer, provisioningSecret.get())) return AccessVerdict.ALLOWED;
			LOGGER.warn(
					"Rejecting an unknown secret from {}: a newer login replaced it, or another server issued it",
					remote);
			return AccessVerdict.DENIED;
		}
		Long timestamp = issued.timestamp();
		long lifetimeSeconds = secretLifetimeHours.getAsLong() * 3600L;
		if (timestamp == null || timestamp + lifetimeSeconds <= nowSeconds.getAsLong()) {
			LOGGER.warn("Rejecting an expired secret from {}", remote);
			return AccessVerdict.DENIED;
		}
		UUID playerId;
		try {
			playerId = UUID.fromString(issued.playerId());
		} catch (RuntimeException unreadable) {
			LOGGER.warn("Rejecting a secret bound to an unreadable player id from {}", remote);
			return AccessVerdict.DENIED;
		}
		PublishedAccess published = publishedAccess;
		if (published == null || nanoClock.getAsLong() - published.publishedAtNanos() > ACCESS_SNAPSHOT_STALE_NANOS) {
			return AccessVerdict.UNAVAILABLE;
		}
		AccessVerdict verdict = published.snapshot().check(playerId, remote);
		if (verdict == AccessVerdict.DENIED) {
			LOGGER.warn("Rejecting a secret from {}: {} is banned or not on the whitelist", remote, issued.name());
		}
		return verdict;
	}

	/** The activity display name bound to a valid issued bearer, or null when the bearer names no issued secret. */
	public String actor(String bearer) {
		if (bearer == null || !validateSecrets.getAsBoolean()) return null;
		IssuedSecret issued = secrets.find(bearer);
		return issued == null ? null : issued.name();
	}
}
