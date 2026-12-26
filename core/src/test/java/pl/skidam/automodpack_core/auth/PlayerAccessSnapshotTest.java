package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** What the immutable player access snapshot answers a download, and which spellings of an address one IP ban covers. */
class PlayerAccessSnapshotTest {
	private static final UUID PLAYER_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final SocketAddress OTHER_IP = InetSocketAddress.createUnresolved("198.51.100.20", 25565);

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
		PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(true, Set.of(), Set.of(bannedIp));
		assertEquals(
				banned ? AccessVerdict.DENIED : AccessVerdict.ALLOWED, snapshot.check(PLAYER_ID, remote),
				bannedIp + " vs " + remote);
	}

	private record IpNormalizationRow(String input, String expected) {}

	private static final List<IpNormalizationRow> IP_NORMALIZATION_TABLE = List.of(
			new IpNormalizationRow("010.0.0.1", "10.0.0.1"), new IpNormalizationRow("001.002.003.004", "1.2.3.4"),
			new IpNormalizationRow("1.2.3", "1.2.3"), new IpNormalizationRow("127.1", "127.1"),
			new IpNormalizationRow("256.0.0.1", "256.0.0.1"), new IpNormalizationRow("999.1.1.1", "999.1.1.1"),
			new IpNormalizationRow("::ffff:1.2.3.4", "1.2.3.4"), new IpNormalizationRow("::FFFF:1.2.3.4", "1.2.3.4"),
			new IpNormalizationRow("::ffff:0:0", "0.0.0.0"), new IpNormalizationRow("::1.2.3.4", "::102:304"),
			new IpNormalizationRow("00001::1", "00001::1"),
			new IpNormalizationRow("2001:0000ffff::1", "2001:0000ffff::1"),
			new IpNormalizationRow("::00001:2", "::00001:2"),
			new IpNormalizationRow("::ffff:0001.2.3.4", "::ffff:0001.2.3.4"),
			new IpNormalizationRow("::0001.2.3.4", "::0001.2.3.4"), new IpNormalizationRow("fe80::1%eth0", "fe80::1"),
			new IpNormalizationRow("fe80::1%1", "fe80::1"), new IpNormalizationRow("::%eth0", "::"),
			new IpNormalizationRow("[2001:DB8::1]", "2001:db8::1"), new IpNormalizationRow("[::1]", "::1"),
			new IpNormalizationRow("[127.0.0.1]", "127.0.0.1"), new IpNormalizationRow("[::1]:24444", "[::1]:24444"),
			new IpNormalizationRow("2001:DB8::1", "2001:db8::1"),
			new IpNormalizationRow("ABCD:EF01::1", "abcd:ef01::1"), new IpNormalizationRow("::", "::"),
			new IpNormalizationRow("::1", "::1"), new IpNormalizationRow("1::", "1::"),
			new IpNormalizationRow("0:0:0:0:0:0:0:0", "::"), new IpNormalizationRow(":1", ":1"),
			new IpNormalizationRow("1:", "1:"), new IpNormalizationRow(":::", ":::"),
			new IpNormalizationRow("1::2::3", "1::2::3"), new IpNormalizationRow(".1.2.3.4", ".1.2.3.4"),
			new IpNormalizationRow("1.2.3.4.", "1.2.3.4."), new IpNormalizationRow("example.com.", "example.com."),
			new IpNormalizationRow("::1.", "::1."), new IpNormalizationRow(".::1", ".::1"),
			new IpNormalizationRow("1.2.3.4..", "1.2.3.4.."), new IpNormalizationRow(" 2001:DB8::1 ", "2001:db8::1"),
			new IpNormalizationRow(" 010.0.0.1 ", "10.0.0.1"), new IpNormalizationRow("2001: db8::1", "2001: db8::1"),
			new IpNormalizationRow("   ", ""), new IpNormalizationRow("", ""),
			new IpNormalizationRow("cafe.de", "cafe.de"), new IpNormalizationRow("CAFE.DE", "cafe.de"),
			new IpNormalizationRow("dead.ee", "dead.ee"), new IpNormalizationRow("beef.ca", "beef.ca"),
			new IpNormalizationRow("facade.ac", "facade.ac"), new IpNormalizationRow("1234", "1234"),
			new IpNormalizationRow("1.2.3.4.5", "1.2.3.4.5"), new IpNormalizationRow("123.456.789.0", "123.456.789.0"),
			new IpNormalizationRow("0x7f.0.0.1", "0x7f.0.0.1"),
			new IpNormalizationRow("1.2.3.4.example", "1.2.3.4.example"),
			new IpNormalizationRow("cafe:dead", "cafe:dead"), new IpNormalizationRow("abc:def", "abc:def"));

	@Test
	void normalizeIpCanonicalizesLiteralsAndKeepsOtherTextLowercased() {
		for (IpNormalizationRow row : IP_NORMALIZATION_TABLE) {
			PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(false, Set.of(), Set.of(row.input()));
			Set<String> expected = row.expected().isEmpty() ? Set.of() : Set.of(row.expected());
			assertEquals(expected, snapshot.bannedIps(), row.input());
		}
	}

	@Test
	void snapshotsAreImmutableCopiesAndNormalizeIps() {
		Set<UUID> refused = new HashSet<>(Set.of(PLAYER_ID));
		Set<String> ips = new HashSet<>(Set.of("[2001:DB8::1]"));
		PlayerAccessSnapshot snapshot = new PlayerAccessSnapshot(true, refused, ips);
		refused.clear();
		ips.clear();
		assertEquals(Set.of(PLAYER_ID), snapshot.refusedPlayers());
		assertEquals(Set.of("2001:db8::1"), snapshot.bannedIps());
		assertThrows(UnsupportedOperationException.class, () -> snapshot.refusedPlayers().add(UUID.randomUUID()));
	}

	@Test
	void aStoppedServerIsUnavailableAndEitherRefusalDenies() {
		SocketAddress remote = InetSocketAddress.createUnresolved("198.51.100.20", 25565);
		for (Set<UUID> refused : List.of(Set.<UUID>of(), Set.of(PLAYER_ID), Set.of(UUID.randomUUID()))) {
			for (Set<String> ips : List.of(Set.<String>of(), Set.of("198.51.100.20"), Set.of("203.0.113.9"))) {
				boolean denied = refused.contains(PLAYER_ID) || ips.contains("198.51.100.20");
				assertEquals(
						denied ? AccessVerdict.DENIED : AccessVerdict.ALLOWED,
						new PlayerAccessSnapshot(true, refused, ips).check(PLAYER_ID, remote));
				assertEquals(
						AccessVerdict.UNAVAILABLE,
						new PlayerAccessSnapshot(false, refused, ips).check(PLAYER_ID, remote));
			}
		}
	}
}
