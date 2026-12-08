package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.HostAdvertisement;
import pl.skidam.automodpack_core.protocol.WireJsons;

/** Advertising, route resolution and endpoint ownership. */
class HostResolutionTest extends HttpContractFixtures {
	@Test
	void advertiseIsPublicAndAdvertiseOnlyRefusesHead() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 cfg = new ServerConfigJsons.ServerConfigFieldsV3();
		cfg.validateSecrets = true;
		cfg.requireModpack = true;
		cfg.modpackHost = true;
		ServerConfigStore.install(cfg);
		Path headFile = tempDir.resolve("head.json");
		GenerationJsons.HeadDocumentFields head = head("gen-1", "testpk1", "Test Pack");
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		server = new NettyServer();
		server.replacePaths(hosting(headFile, head.policy, head.contentToken));
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(server, Runnable::run, true));
		channels.add(channel);
		channel.writeInbound(
				Unpooled.copiedBuffer("GET /advertise HTTP/1.1\r\nHost: localhost\r\n\r\n", StandardCharsets.UTF_8));
		String response = drain(channel);
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		var parsed = WireJsons.AdvertiseFields.fromJson(bodyOf(response));
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.v);
		assertNotNull(parsed.pack);
		assertEquals("testpk1", parsed.pack.id);
		assertEquals("Test Pack", parsed.pack.name);
		assertEquals("1.21.1", parsed.target.mc);
		channel.writeInbound(
				Unpooled.copiedBuffer("GET /head HTTP/1.1\r\nHost: localhost\r\n\r\n", StandardCharsets.UTF_8));
		assertTrue(drain(channel).startsWith("HTTP/1.1 404 Not Found\r\n"));
	}

	@Test
	void hostAdvertisementClearsRouteOnAbsenceAndCountsDefaultVariantOnly() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 cfg = new ServerConfigJsons.ServerConfigFieldsV3();
		cfg.modpackHost = true;
		cfg.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		ServerConfigStore.install(cfg);
		WireJsons.AdvertiseFields absent = HostAdvertisement.build(null, null);
		assertNull(absent.pack);
		assertNull(absent.route);
		assertEquals(PackAbsence.Kind.NEVER_PUBLISHED, absent.absence);
		Path headFile = tempDir.resolve("variant-head.json");
		GenerationJsons.HeadDocumentFields head = head("gen-2", "abc1234", "Variant Pack");
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields core = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		core.selection = GroupSelectionMode.REQUIRED;
		core.files = Map.of(
				"mods/core.jar",
				new ModpackJsons.CompleteModpackContentFields.GroupFileFields("100", false, "a".repeat(40), null));
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields opt = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		opt.selection = GroupSelectionMode.OPTIONAL;
		opt.files = Map.of(
				"mods/optional.jar",
				new ModpackJsons.CompleteModpackContentFields.GroupFileFields("900", false, "b".repeat(40), null));
		Map<String, ModpackJsons.CompleteModpackContentFields.ModpackGroupFields> groups = new LinkedHashMap<>();
		groups.put("core", core);
		groups.put("optional", opt);
		head.policy.groups = groups;
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		GenerationHosting variant = hosting(headFile, head.policy, head.contentToken);
		WireJsons.AdvertiseFields ad = HostAdvertisement.build(variant, null);
		assertNotNull(ad.pack);
		assertNotNull(ad.route);
		assertEquals(1, ad.pack.files);
		assertEquals(100L, ad.pack.bytes);
		cfg.modpackHost = false;
		assertNull(HostAdvertisement.build(variant, null).route);
		head.policy.mcVersion = null;
		head.policy.loader = null;
		head.policy.loaderVersion = null;
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		assertNull(HostAdvertisement.build(hosting(headFile, head.policy, head.contentToken), null).target);
	}

	@Test
	void resolveAdvertisedConnectionHandlesDefaultsAndValidation() {
		InetSocketAddress origin = InetSocketAddress.createUnresolved("play.example.com", 25565);
		assertNull(AdvertiseFetcher.resolveAdvertisedConnection(origin, origin, null, null));
		ConnectionJsons.ConnectionInfo fallback = AdvertiseFetcher.resolveAdvertisedConnection(
				origin, origin, "fp", new WireJsons.RouteFields(ModpackConnectionMode.HOLEPUNCH, null, null));
		assertEquals("play.example.com", fallback.endpoint.getHostString());
		assertEquals(25565, fallback.endpoint.getPort());
		assertEquals("fp", fallback.expectedFingerprint);
		ConnectionJsons.ConnectionInfo explicit = AdvertiseFetcher.resolveAdvertisedConnection(
				origin, origin, null, new WireJsons.RouteFields(ModpackConnectionMode.HTTP, "cdn.example.com", 8443));
		assertEquals("cdn.example.com", explicit.endpoint.getHostString());
		assertEquals(8443, explicit.endpoint.getPort());
		assertThrows(
				IllegalArgumentException.class,
				() -> AdvertiseFetcher.resolveAdvertisedConnection(
						origin, origin, null,
						new WireJsons.RouteFields(ModpackConnectionMode.HTTP, "cdn.example.com", 70000)));
		assertTrue(
				AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("1234.essential-sps", 25565)));
		assertTrue(
				AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("ABCD.ESSENTIAL-SPS", 25565)));
		assertFalse(
				AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("play.example.com", 25565)));
	}

	@Test
	void theEndpointOwnerFollowsTheModeAndPortRatherThanTheConfigDefaults() {
		NettyServer resolver = new NettyServer();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		assertEquals(
				NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(),
				"HOLEPUNCH carries the route over the Minecraft connection itself");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.MAGIC;
		ServerConfigStore.current().bindPort = -1;
		assertEquals(
				NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(),
				"MAGIC on the Minecraft port is still this process's listener");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.HTTP;
		assertEquals(
				NettyServer.EndpointOwner.EXTERNAL, resolver.endpointOwner(),
				"bindPort defaults to -1, so HTTP with no port configured is the external shape");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.HTTP;
		ServerConfigStore.current().bindPort = 40001;
		assertEquals(
				NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(),
				"a port of its own makes this process the listener");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().modpackHost = false;
		assertEquals(
				NettyServer.EndpointOwner.EXTERNAL, resolver.endpointOwner(),
				"an operator who turned hosting off only advertises");
	}
}
