package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** The immutable player access snapshot mirrors the old PlayerManager whitelist, ban and IP-ban truth table. */
class PlayerAccessSnapshotTest {
	private static final UUID PLAYER_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final String PLAYER_NAME = "Alex";
	private static final SocketAddress OTHER_IP = InetSocketAddress.createUnresolved("198.51.100.20", 25565);

	@Test
	void aStoppedServerIsAlwaysUnavailable() {
		PlayerAccessSnapshot stopped = new PlayerAccessSnapshot(
				false, true, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
		assertEquals(AccessVerdict.UNAVAILABLE, stopped.check(PLAYER_ID, PLAYER_NAME, OTHER_IP));
		PlayerAccessSnapshot stoppedWithData = new PlayerAccessSnapshot(
				false, true, Set.of(PLAYER_ID), Set.of(PLAYER_NAME), Set.of(PLAYER_ID), Set.of(PLAYER_NAME),
				Set.of("198.51.100.20"));
		assertEquals(AccessVerdict.UNAVAILABLE, stoppedWithData.check(PLAYER_ID, PLAYER_NAME, OTHER_IP));
	}

	@Test
	void whitelistOffAndOnMatchTheJoinRules() {
		PlayerAccessSnapshot off = new PlayerAccessSnapshot(
				true, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
		assertEquals(AccessVerdict.ALLOWED, off.check(PLAYER_ID, PLAYER_NAME, OTHER_IP));

		PlayerAccessSnapshot on = new PlayerAccessSnapshot(
				true, true, Set.of(PLAYER_ID), Set.of("Bob"), Set.of(), Set.of(), Set.of());
		assertEquals(AccessVerdict.ALLOWED, on.check(PLAYER_ID, PLAYER_NAME, OTHER_IP));
		assertEquals(AccessVerdict.ALLOWED, on.check(null, "Bob", OTHER_IP));
		assertEquals(AccessVerdict.DENIED, on.check(UUID.randomUUID(), "Bob", OTHER_IP));
		assertEquals(AccessVerdict.DENIED, on.check(UUID.randomUUID(), "Cara", OTHER_IP));
	}

	@Test
	void userBansMatchByUuidAndOnlyFallBackToNameWhenUuidIsAbsent() {
		PlayerAccessSnapshot byId = new PlayerAccessSnapshot(
				true, true, Set.of(PLAYER_ID), Set.of(PLAYER_NAME), Set.of(PLAYER_ID), Set.of(), Set.of());
		assertEquals(AccessVerdict.DENIED, byId.check(PLAYER_ID, PLAYER_NAME, OTHER_IP));

		PlayerAccessSnapshot byName = new PlayerAccessSnapshot(
				true, false, Set.of(), Set.of(), Set.of(), Set.of(PLAYER_NAME), Set.of());
		assertEquals(AccessVerdict.DENIED, byName.check(null, PLAYER_NAME, OTHER_IP));
		assertEquals(AccessVerdict.ALLOWED, byName.check(UUID.randomUUID(), PLAYER_NAME, OTHER_IP));
		assertEquals(AccessVerdict.ALLOWED, byName.check(null, "Other", OTHER_IP));
	}

	@Test
	void ipBansMatchResolvedAndUnresolvedIpv4AndIpv6Literals() throws Exception {
		assertIpBan("198.51.100.20", InetSocketAddress.createUnresolved("198.51.100.20", 25565), true);
		assertIpBan("198.51.100.20", InetSocketAddress.createUnresolved("198.51.100.21", 25565), false);
		assertIpBan("198.51.100.20", new InetSocketAddress(InetAddress.getByName("198.51.100.20"), 25565), true);
		assertIpBan("198.51.100.20", new InetSocketAddress(InetAddress.getByName("198.51.100.21"), 25565), false);

		assertIpBan("2001:db8::1", InetSocketAddress.createUnresolved("2001:db8::1", 25565), true);
		assertIpBan("2001:db8::1", InetSocketAddress.createUnresolved("[2001:db8::1]", 25565), true);
		assertIpBan("2001:db8:0:0:0:0:0:1", InetSocketAddress.createUnresolved("2001:db8::1", 25565), true);
		assertIpBan("2001:db8::1", new InetSocketAddress(InetAddress.getByName("2001:db8::1"), 25565), true);
		assertIpBan("2001:db8::1", InetSocketAddress.createUnresolved("2001:db8::2", 25565), false);
		assertIpBan("2001:db8::1", new InetSocketAddress(InetAddress.getByName("2001:db8::2"), 25565), false);
	}

	private static void assertIpBan(String bannedIp, SocketAddress remote, boolean banned) {
		PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(
				true, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(bannedIp));
		assertEquals(
				banned ? AccessVerdict.DENIED : AccessVerdict.ALLOWED, snapshot.check(PLAYER_ID, PLAYER_NAME, remote),
				bannedIp + " vs " + remote);
	}

	@Test
	void snapshotsAreImmutableCopiesAndNormalizeIps() {
		Set<UUID> ids = new HashSet<>();
		ids.add(PLAYER_ID);
		Set<String> names = new HashSet<>();
		names.add(PLAYER_NAME);
		Set<String> ips = new HashSet<>();
		ips.add("[2001:DB8::1]");
		PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(true, true, ids, names, Set.of(), Set.of(), ips);
		ids.clear();
		names.clear();
		ips.clear();
		assertEquals(
				AccessVerdict.ALLOWED,
				snapshot.check(PLAYER_ID, PLAYER_NAME, InetSocketAddress.createUnresolved("198.51.100.20", 25565)));
		assertEquals(
				AccessVerdict.DENIED,
				snapshot.check(PLAYER_ID, PLAYER_NAME, InetSocketAddress.createUnresolved("2001:db8::1", 25565)));
		assertThrows(UnsupportedOperationException.class, () -> snapshot.whitelistedIds().add(UUID.randomUUID()));
	}

	@Test
	void matchesTheReferenceTruthTableAcrossStateCombinations() {
		SocketAddress[] remotes = {InetSocketAddress.createUnresolved("198.51.100.20", 25565),
				InetSocketAddress.createUnresolved("2001:db8::1", 25565),
				InetSocketAddress.createUnresolved("203.0.113.9", 25565)};
		for (boolean running : new boolean[]{false, true}) {
			for (boolean whitelist : new boolean[]{false, true}) {
				for (boolean bannedId : new boolean[]{false, true}) {
					for (boolean bannedName : new boolean[]{false, true}) {
						for (boolean whitelisted : new boolean[]{false, true}) {
							for (SocketAddress remote : remotes) {
								String host = ((InetSocketAddress) remote).getHostString();
								boolean ipBanned = host.equals("198.51.100.20") || host.equals("2001:db8::1");
								PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(
										running, whitelist, whitelisted ? Set.of(PLAYER_ID) : Set.of(), Set.of(),
										bannedId ? Set.of(PLAYER_ID) : Set.of(),
										bannedName ? Set.of(PLAYER_NAME) : Set.of(),
										ipBanned ? Set.of(host) : Set.of());
								AccessVerdict expected;
								if (!running) {
									expected = AccessVerdict.UNAVAILABLE;
								} else if (bannedId || (whitelist && !whitelisted) || ipBanned) {
									expected = AccessVerdict.DENIED;
								} else {
									expected = AccessVerdict.ALLOWED;
								}
								assertEquals(expected, snapshot.check(PLAYER_ID, PLAYER_NAME, remote));
							}
						}
					}
				}
			}
		}
	}
}
