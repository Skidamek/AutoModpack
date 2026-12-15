package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.auth.SecretsStore.IssuedSecret;

/** Zero-TTL authorization: every decision is answered from the two live in-memory snapshots. */
class AuthorizationGateTest {
	private static final UUID PLAYER_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final String PLAYER_NAME = "Alex";
	private static final SocketAddress REMOTE = InetSocketAddress.createUnresolved("198.51.100.20", 25565);
	private static final String SECRET = "issued-secret";
	private static final String PROVISIONING = Secrets.generateSecret().secret();

	private final Map<String, IssuedSecret> secrets = new HashMap<>();
	private final AtomicReference<String> provisioning = new AtomicReference<>(PROVISIONING);
	private final AtomicBoolean validateSecrets = new AtomicBoolean(true);
	private final AtomicLong clock = new AtomicLong(10_000);
	private final AtomicLong nanoClock = new AtomicLong(1_000_000_000_000L);
	private final long lifetimeHours = 1;
	private final AuthorizationGate gate = new AuthorizationGate(
			secrets::get, provisioning::get, validateSecrets::get, () -> lifetimeHours, clock::get, nanoClock::get);

	AuthorizationGateTest() {
		gate.publish(allowed());
	}

	private static PlayerAccessSnapshot allowed() {
		return new PlayerAccessSnapshot(true, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
	}

	@Test
	void aRunningAllowedSnapshotAcceptsANonExpiredIssuedSecret() {
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
		assertEquals(PLAYER_NAME, gate.actor(SECRET));
	}

	@Test
	void aStoppedServerAnswersUnavailableAndRecoversWhenTheNextSnapshotPublishes() {
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		gate.publish(PlayerAccessSnapshot.unavailable());
		assertEquals(AccessVerdict.UNAVAILABLE, gate.evaluate(SECRET, REMOTE));
		gate.publish(allowed());
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
	}

	@Test
	void aStaleAccessSnapshotAnswersUnavailableUntilAnyPublishRefreshesIt() {
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(31));
		assertEquals(AccessVerdict.UNAVAILABLE, gate.evaluate(SECRET, REMOTE));
		gate.publish(allowed());
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
		nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(20));
		gate.publish(allowed());
		nanoClock.addAndGet(TimeUnit.SECONDS.toNanos(20));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
	}

	@Test
	void anIssuedSecretTakesPrecedenceOverAProvisioningSecretWithTheSameValue() {
		provisioning.set(SECRET);
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		gate.publish(new PlayerAccessSnapshot(true, true, Set.of(), Set.of(), Set.of(), Set.of(), Set.of()));
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
		gate.publish(allowed());
		clock.set(clock.get() + lifetimeHours * 3600);
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
	}

	@Test
	void anExpiredSecretIsDeniedAtTheLifetimeBoundary() {
		long issuedAt = clock.get();
		secrets.put(SECRET, issued(issuedAt, PLAYER_ID.toString()));
		clock.set(issuedAt + lifetimeHours * 3600 - 1);
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
		clock.set(issuedAt + lifetimeHours * 3600);
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
	}

	@Test
	void aRevokedSecretStopsWorkingOnTheNextRequest() {
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
		secrets.remove(SECRET);
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
		assertNull(gate.actor(SECRET));
	}

	@Test
	void provisioningBypassesExpiryWhitelistBansAndStoppedStateUntilRevoked() {
		gate.publish(
				new PlayerAccessSnapshot(
						false, true, Set.of(), Set.of(), Set.of(PLAYER_ID), Set.of(PLAYER_NAME), Set.of()));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(PROVISIONING, REMOTE));
		assertNull(gate.actor(PROVISIONING));
		provisioning.set(Secrets.generateSecret().secret());
		assertEquals(AccessVerdict.DENIED, gate.evaluate(PROVISIONING, REMOTE));
		provisioning.set(null);
		assertEquals(AccessVerdict.DENIED, gate.evaluate(PROVISIONING, REMOTE));
	}

	@Test
	void disabledSecretValidationAllowsEveryBearerShape() {
		validateSecrets.set(false);
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(null, REMOTE));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate("anything", REMOTE));
		assertNull(gate.actor("anything"));
	}

	@Test
	void missingUnknownAndUnreadableSecretsAreDeniedWithoutThrowing() {
		assertEquals(AccessVerdict.DENIED, gate.evaluate(null, REMOTE));
		assertEquals(AccessVerdict.DENIED, gate.evaluate(" ", REMOTE));
		assertEquals(AccessVerdict.DENIED, gate.evaluate("unknown", REMOTE));
		secrets.put(SECRET, issued(clock.get(), "not-a-uuid"));
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
	}

	@Test
	void bannedOrUnlistedPlayersAreDeniedByTheSnapshot() {
		secrets.put(SECRET, issued(clock.get(), PLAYER_ID.toString()));
		gate.publish(new PlayerAccessSnapshot(true, true, Set.of(), Set.of(), Set.of(), Set.of(), Set.of()));
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
		gate.publish(new PlayerAccessSnapshot(true, true, Set.of(PLAYER_ID), Set.of(), Set.of(), Set.of(), Set.of()));
		assertEquals(AccessVerdict.ALLOWED, gate.evaluate(SECRET, REMOTE));
		gate.publish(new PlayerAccessSnapshot(true, false, Set.of(), Set.of(), Set.of(PLAYER_ID), Set.of(), Set.of()));
		assertEquals(AccessVerdict.DENIED, gate.evaluate(SECRET, REMOTE));
	}

	private static IssuedSecret issued(long timestamp, String playerId) {
		return new IssuedSecret(playerId, timestamp, PLAYER_NAME);
	}
}
