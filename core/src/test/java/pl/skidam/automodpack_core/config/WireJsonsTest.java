package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.WireJsons;

/** Wire contract JSON round trips and strict unknown-value parsing. */
class WireJsonsTest {

	@Test
	void connectRoundTripsAndDropsSentinels() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		config.advertisedEndpointHost = "";
		config.advertisedEndpointPort = -1;
		WireJsons.RouteFields route = WireJsons.RouteFields.fromServerConfig(config);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, route.mode);
		assertNull(route.host);
		assertNull(route.port);
		WireJsons.ConnectFields connect = new WireJsons.ConnectFields();
		connect.version = "5.0.0-rc.8";
		connect.mcVersion = "1.21.1";
		connect.loader = "fabric";
		connect.required = true;
		connect.route = route;
		connect.secret = new Secrets.Secret("tok", 1234L);
		WireJsons.ConnectFields parsed = WireJsons.ConnectFields.fromJson(connect.toJson());
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.contract);
		assertEquals("5.0.0-rc.8", parsed.version);
		assertEquals("1.21.1", parsed.mcVersion);
		assertEquals("fabric", parsed.loader);
		assertTrue(parsed.required);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, parsed.route.mode);
		assertNull(parsed.route.host);
		assertEquals("tok", parsed.secret.secret());
		assertEquals(1234L, parsed.secret.timestamp());
	}

	@Test
	void connectAcceptsLegacyAdvertiseFields() {
		String rc8Connect = "{\"contract\":1,\"version\":\"5.0.0-rc.8\",\"mcVersion\":\"1.21.1\","
				+ "\"loader\":\"fabric\",\"loaderVersion\":\"0.16.10\",\"required\":false,"
				+ "\"secretRequired\":true,\"pack\":{\"modpackId\":\"pack-id\",\"modpackName\":\"My Pack\","
				+ "\"files\":42,\"size\":9999},\"route\":{\"mode\":\"HOLEPUNCH\",\"host\":null,\"port\":null},"
				+ "\"secret\":{\"secret\":\"tok\",\"timestamp\":1234}}";
		WireJsons.ConnectFields parsed = WireJsons.ConnectFields.fromJson(rc8Connect);
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.contract);
		assertEquals("5.0.0-rc.8", parsed.version);
		assertEquals("1.21.1", parsed.mcVersion);
		assertEquals("fabric", parsed.loader);
		assertFalse(parsed.required);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, parsed.route.mode);
		assertEquals("tok", parsed.secret.secret());
	}

	@Test
	void advertiseRoundTrips() {
		ServerConfigFieldsV3 config = new ServerConfigFieldsV3();
		config.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		config.advertisedEndpointHost = "play.example.com";
		config.advertisedEndpointPort = 24454;
		WireJsons.RouteFields route = WireJsons.RouteFields.fromServerConfig(config);
		WireJsons.AdvertiseFields advertise = new WireJsons.AdvertiseFields();
		advertise.version = "5.0.0-rc.8";
		advertise.mcVersion = "1.21.1";
		advertise.loader = "fabric";
		advertise.loaderVersion = "0.16.10";
		advertise.required = true;
		advertise.secretRequired = true;
		advertise.pack = new WireJsons.PackSummaryFields("pack-id", "My Pack", 42, 9999L);
		advertise.route = route;
		WireJsons.AdvertiseFields parsed = WireJsons.AdvertiseFields.fromJson(advertise.toJson());
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.contract);
		assertEquals("5.0.0-rc.8", parsed.version);
		assertEquals("1.21.1", parsed.mcVersion);
		assertEquals("fabric", parsed.loader);
		assertEquals("0.16.10", parsed.loaderVersion);
		assertTrue(parsed.required);
		assertTrue(parsed.secretRequired);
		assertEquals("pack-id", parsed.pack.modpackId);
		assertEquals("My Pack", parsed.pack.modpackName);
		assertEquals(42, parsed.pack.files);
		assertEquals(9999L, parsed.pack.size);
		assertEquals(ModpackConnectionMode.HOLEPUNCH, parsed.route.mode);
		assertEquals("play.example.com", parsed.route.host);
		assertEquals(24454, parsed.route.port);
		assertNull(WireJsons.AdvertiseFields.fromJson(new WireJsons.AdvertiseFields().toJson()).pack);
	}

	@Test
	void unknownModeFailsStrictParsing() {
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> WireJsons.ConnectFields.fromJson("{\"contract\":1,\"route\":{\"mode\":\"BOGUS\"}}"));
		assertThrows(
				ConfigTools.ConfigParseException.class,
				() -> WireJsons.AdvertiseFields.fromJson("{\"contract\":1,\"route\":{\"mode\":\"BOGUS\"}}"));
	}
}
