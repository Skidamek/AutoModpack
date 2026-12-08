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
}
