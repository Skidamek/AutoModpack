package pl.skidam.automodpack_core.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Origin and endpoint parsing, formatting, and endpoint-host selection. */

class AddressHelpersTest {

	@Test
	void normalizesDnsIpv4AndDefaultOriginPortsWithoutResolution() {
		var origin = AddressHelpers.parseOrigin("  B\u00DCCHER.Example.  ");
		assertTrue(origin.isUnresolved());
		assertEquals("xn--bcher-kva.example", origin.getHostString());
		assertEquals(25565, origin.getPort());
		assertEquals("xn--bcher-kva.example:25565", AddressHelpers.formatAddress(origin));
		var ipv4 = AddressHelpers.parseOrigin("192.0.2.10:24444");
		assertTrue(ipv4.isUnresolved());
		assertEquals("192.0.2.10", ipv4.getHostString());
		assertEquals(24444, ipv4.getPort());
		assertEquals("127.0.0", AddressHelpers.format("127.0.0", 25565).getHostString());
		assertEquals("0.0", AddressHelpers.format("0.0", 25565).getHostString());
	}

	@Test
	void canonicalizesAndBracketsIpv6WhileEndpointsRequireAValidPort() {
		var defaultPort = AddressHelpers.parseOrigin("2001:0DB8:0:0:0:0:0:1");
		var explicitPort = AddressHelpers.parseEndpoint("[2001:0DB8:0:0:0:0:0:1]:24444");
		assertEquals("[2001:db8::1]:25565", AddressHelpers.formatAddress(defaultPort));
		assertEquals("[2001:db8::1]:24444", AddressHelpers.formatAddress(explicitPort));
		assertTrue(defaultPort.isUnresolved());
		assertTrue(explicitPort.isUnresolved());
		for (String invalid : List
				.of("downloads.example.com", "downloads.example.com:0", "downloads.example.com:65536", "2001:db8::1")) {
			assertThrows(IllegalArgumentException.class, () -> AddressHelpers.parseEndpoint(invalid), invalid);
		}
		assertEquals(
				"downloads.example.com:24444",
				AddressHelpers.formatAddress(AddressHelpers.parseEndpoint("Downloads.Example.com:24444")));
	}

	@Test
	void endpointHostKeepsTheReachedLiteralOrConnectedHostname() throws Exception {
		var loopback4 = AddressHelpers.format("127.0.0.1", 25570);
		assertEquals(
				"127.0.0.1",
				AddressHelpers.endpointHost(
						new InetSocketAddress(
								InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1}), 25570),
						loopback4));
		assertEquals(
				"127.0.0.1",
				AddressHelpers.endpointHost(
						new InetSocketAddress(
								InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1}), 25570),
						AddressHelpers.format("localhost", 25570)));
		byte[] loopback6 = new byte[16];
		loopback6[15] = 1;
		var connected6 = new InetSocketAddress(InetAddress.getByAddress("localhost6.example", loopback6), 25570);
		assertEquals(
				"::1",
				AddressHelpers
						.format(AddressHelpers.endpointHost(connected6, AddressHelpers.format("::1", 25570)), 25570)
						.getHostString());
		var edge = InetAddress.getByAddress("edge.example.com", new byte[]{(byte) 203, 0, 113, 8});
		assertEquals(
				"edge.example.com", AddressHelpers.endpointHost(
						new InetSocketAddress(edge, 25565), AddressHelpers.format("play.example.com", 25565)));
		var custom = AddressHelpers.format("random.e4mc.link", 25565);
		assertEquals("random.e4mc.link", AddressHelpers.endpointHost(custom, custom));
	}

	@Test
	void loopbackAndLiteralFormattingUseAddressBytes() throws Exception {
		assertTrue(AddressHelpers.isLoopbackLiteral("127.0.0.1"));
		assertTrue(AddressHelpers.isLoopbackLiteral("::1"));
		assertFalse(AddressHelpers.isLoopbackLiteral("203.0.113.8"));
		assertFalse(AddressHelpers.isLoopbackLiteral("localhost"));
		var named = InetAddress.getByAddress("localhost.example", new byte[]{127, 0, 0, 1});
		assertEquals("127.0.0.1:25565", AddressHelpers.formatAddressLiteral(new InetSocketAddress(named, 25565)));
		byte[] loopback6 = new byte[16];
		loopback6[15] = 1;
		var named6 = InetAddress.getByAddress("localhost6.example", loopback6);
		assertEquals(
				"[0:0:0:0:0:0:0:1]:25565", AddressHelpers.formatAddressLiteral(new InetSocketAddress(named6, 25565)));
	}

	private record AddressRow(String input, String formatOutcome, String originOutcome) {}

	private static final List<AddressRow> ADDRESS_TABLE = List.of(
			new AddressRow("010.0.0.1", "10.0.0.1", "10.0.0.1 port=25565"),
			new AddressRow("001.002.003.004", "1.2.3.4", "1.2.3.4 port=25565"),
			new AddressRow("1.2.3", "1.2.3", "1.2.3 port=25565"), new AddressRow("127.1", "127.1", "127.1 port=25565"),
			new AddressRow("256.0.0.1", "256.0.0.1", "256.0.0.1 port=25565"),
			new AddressRow("999.1.1.1", "999.1.1.1", "999.1.1.1 port=25565"),
			new AddressRow(
					"::ffff:1.2.3.4", "IllegalArgumentException: Invalid IPv6 address: ::ffff:1.2.3.4",
					"IllegalArgumentException: Invalid IPv6 address: ::ffff:1.2.3.4"),
			new AddressRow(
					"::FFFF:1.2.3.4", "IllegalArgumentException: Invalid IPv6 address: ::FFFF:1.2.3.4",
					"IllegalArgumentException: Invalid IPv6 address: ::FFFF:1.2.3.4"),
			new AddressRow(
					"::ffff:010.0.0.1", "IllegalArgumentException: Invalid IPv6 address: ::ffff:010.0.0.1",
					"IllegalArgumentException: Invalid IPv6 address: ::ffff:010.0.0.1"),
			new AddressRow(
					"::ffff:0:0", "IllegalArgumentException: Invalid IPv6 address: ::ffff:0:0",
					"IllegalArgumentException: Invalid IPv6 address: ::ffff:0:0"),
			new AddressRow("::1.2.3.4", "::102:304", "::102:304 port=25565"),
			new AddressRow(
					"00001::1", "IllegalArgumentException: Invalid IPv6 address: 00001::1",
					"IllegalArgumentException: Invalid IPv6 address: 00001::1"),
			new AddressRow(
					"2001:0000ffff::1", "IllegalArgumentException: Invalid IPv6 address: 2001:0000ffff::1",
					"IllegalArgumentException: Invalid IPv6 address: 2001:0000ffff::1"),
			new AddressRow(
					"[00001::1]", "IllegalArgumentException: Invalid IPv6 address: [00001::1]",
					"IllegalArgumentException: Invalid IPv6 address: 00001::1"),
			new AddressRow(
					"::00001:2", "IllegalArgumentException: Invalid IPv6 address: ::00001:2",
					"IllegalArgumentException: Invalid IPv6 address: ::00001:2"),
			new AddressRow(
					"::0001.2.3.4", "IllegalArgumentException: Invalid IPv6 address: ::0001.2.3.4",
					"IllegalArgumentException: Invalid IPv6 address: ::0001.2.3.4"),
			new AddressRow(
					"::ffff:0001.2.3.4", "IllegalArgumentException: Invalid IPv6 address: ::ffff:0001.2.3.4",
					"IllegalArgumentException: Invalid IPv6 address: ::ffff:0001.2.3.4"),
			new AddressRow(
					"fe80::1%eth0", "IllegalArgumentException: Scoped IPv6 addresses are not supported: fe80::1%eth0",
					"IllegalArgumentException: Scoped IPv6 addresses are not supported: fe80::1%eth0"),
			new AddressRow(
					"fe80::1%1", "IllegalArgumentException: Scoped IPv6 addresses are not supported: fe80::1%1",
					"IllegalArgumentException: Scoped IPv6 addresses are not supported: fe80::1%1"),
			new AddressRow(
					"::%eth0", "IllegalArgumentException: Scoped IPv6 addresses are not supported: ::%eth0",
					"IllegalArgumentException: Scoped IPv6 addresses are not supported: ::%eth0"),
			new AddressRow(
					"[fe80::1%eth0]",
					"IllegalArgumentException: Scoped IPv6 addresses are not supported: [fe80::1%eth0]",
					"IllegalArgumentException: Scoped IPv6 addresses are not supported: fe80::1%eth0"),
			new AddressRow("[2001:DB8::1]", "2001:db8::1", "2001:db8::1 port=25565"),
			new AddressRow("[::1]", "::1", "::1 port=25565"),
			new AddressRow(
					"[::1]:24444", "IllegalArgumentException: Invalid IPv6 address: [::1]:24444", "::1 port=24444"),
			new AddressRow(
					"[::1", "IllegalArgumentException: Invalid IPv6 address: [::1",
					"IllegalArgumentException: Bracketed IPv6 address is missing ']'"),
			new AddressRow(
					"::1]", "IllegalArgumentException: Invalid IPv6 address: ::1]",
					"IllegalArgumentException: Invalid IPv6 address: ::1]"),
			new AddressRow(
					"[127.0.0.1]", "IllegalArgumentException: Invalid DNS host: [127.0.0.1]",
					"IllegalArgumentException: Brackets are only valid for IPv6 addresses"),
			new AddressRow("2001:DB8::1", "2001:db8::1", "2001:db8::1 port=25565"),
			new AddressRow("ABCD:EF01::1", "abcd:ef01::1", "abcd:ef01::1 port=25565"),
			new AddressRow("2001:db8::1", "2001:db8::1", "2001:db8::1 port=25565"),
			new AddressRow("::", "::", ":: port=25565"), new AddressRow("::1", "::1", "::1 port=25565"),
			new AddressRow("1::", "1::", "1:: port=25565"), new AddressRow("0:0:0:0:0:0:0:0", "::", ":: port=25565"),
			new AddressRow("0:0:0:0:0:0:0:1", "::1", "::1 port=25565"),
			new AddressRow(
					":1", "IllegalArgumentException: Invalid IPv6 address: :1",
					"IllegalArgumentException: Host is blank"),
			new AddressRow(
					"1:", "IllegalArgumentException: Invalid IPv6 address: 1:",
					"IllegalArgumentException: Port must be numeric"),
			new AddressRow(
					":::", "IllegalArgumentException: Invalid IPv6 address: :::",
					"IllegalArgumentException: Invalid IPv6 address: :::"),
			new AddressRow(
					"1::2::3", "IllegalArgumentException: Invalid IPv6 address: 1::2::3",
					"IllegalArgumentException: Invalid IPv6 address: 1::2::3"),
			new AddressRow(
					"::1::2", "IllegalArgumentException: Invalid IPv6 address: ::1::2",
					"IllegalArgumentException: Invalid IPv6 address: ::1::2"),
			new AddressRow(
					".1.2.3.4", "IllegalArgumentException: Invalid DNS host: .1.2.3.4",
					"IllegalArgumentException: Invalid DNS host: .1.2.3.4"),
			new AddressRow("1.2.3.4.", "1.2.3.4", "1.2.3.4 port=25565"),
			new AddressRow("example.com.", "example.com", "example.com port=25565"),
			new AddressRow(
					"::1.", "IllegalArgumentException: Invalid IPv6 address: ::1.",
					"IllegalArgumentException: Invalid IPv6 address: ::1."),
			new AddressRow(
					".::1", "IllegalArgumentException: Invalid IPv6 address: .::1",
					"IllegalArgumentException: Invalid IPv6 address: .::1"),
			new AddressRow("1.2.3.4..", "1.2.3.4.", "1.2.3.4. port=25565"),
			new AddressRow(
					"2001:db8::1.", "IllegalArgumentException: Invalid IPv6 address: 2001:db8::1.",
					"IllegalArgumentException: Invalid IPv6 address: 2001:db8::1."),
			new AddressRow(" 2001:DB8::1 ", "2001:db8::1", "2001:db8::1 port=25565"),
			new AddressRow(" 010.0.0.1 ", "10.0.0.1", "10.0.0.1 port=25565"),
			new AddressRow(
					"2001: db8::1", "IllegalArgumentException: Invalid IPv6 address: 2001: db8::1",
					"IllegalArgumentException: Invalid IPv6 address: 2001: db8::1"),
			new AddressRow(
					"1.2. 3.4", "IllegalArgumentException: Invalid DNS host: 1.2. 3.4",
					"IllegalArgumentException: Invalid DNS host: 1.2. 3.4"),
			new AddressRow(
					"   ", "IllegalArgumentException: Host is blank", "IllegalArgumentException: Address is blank"),
			new AddressRow("", "IllegalArgumentException: Host is blank", "IllegalArgumentException: Address is blank"),
			new AddressRow("cafe.de", "cafe.de", "cafe.de port=25565"),
			new AddressRow("CAFE.DE", "cafe.de", "cafe.de port=25565"),
			new AddressRow("dead.ee", "dead.ee", "dead.ee port=25565"),
			new AddressRow("beef.ca", "beef.ca", "beef.ca port=25565"),
			new AddressRow("facade.ac", "facade.ac", "facade.ac port=25565"),
			new AddressRow("1234", "1234", "1234 port=25565"),
			new AddressRow("1.2.3.4.5", "1.2.3.4.5", "1.2.3.4.5 port=25565"),
			new AddressRow("123.456.789.0", "123.456.789.0", "123.456.789.0 port=25565"),
			new AddressRow("0x7f.0.0.1", "0x7f.0.0.1", "0x7f.0.0.1 port=25565"),
			new AddressRow("1.2.3.4.example", "1.2.3.4.example", "1.2.3.4.example port=25565"),
			new AddressRow(
					"cafe:dead", "IllegalArgumentException: Invalid IPv6 address: cafe:dead",
					"IllegalArgumentException: Port must be numeric"),
			new AddressRow(
					"abc:def", "IllegalArgumentException: Invalid IPv6 address: abc:def",
					"IllegalArgumentException: Port must be numeric"));

	@Test
	void normalizationKeepsCanonicalFormsAndRejectsOverlongGroups() {
		for (AddressRow row : ADDRESS_TABLE) {
			assertEquals(row.formatOutcome(), formatOutcome(row.input()), "format " + row.input());
			assertEquals(row.originOutcome(), originOutcome(row.input()), "parseOrigin " + row.input());
		}
	}

	private static String formatOutcome(String input) {
		try {
			return AddressHelpers.format(input, 25565).getHostString();
		} catch (IllegalArgumentException e) {
			return e.getClass().getSimpleName() + ": " + e.getMessage();
		}
	}

	private static String originOutcome(String input) {
		try {
			InetSocketAddress origin = AddressHelpers.parseOrigin(input);
			return origin.getHostString() + " port=" + origin.getPort();
		} catch (IllegalArgumentException e) {
			return e.getClass().getSimpleName() + ": " + e.getMessage();
		}
	}
}
