package pl.skidam.automodpack_core.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.client.BootstrapConfig;
import pl.skidam.automodpack_core.config.ServerConfigJsons.ServerConfigFieldsV3;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;

/** Bootstrap field validation and endpoint resolution per connection mode. */

class BootstrapConfigTest {

	private static final String FINGERPRINT = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

	@Test
	void installRequiresAndPreservesConnectionMode() {
		String secret = Secrets.generateSecret().secret();
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools.parse(
				"""
						{
						  "origin": "Play.Example.com",
						  "fingerprint": "01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef",
						  "modpackId": "abc1234",
						  "endpoint": "Downloads.Example.com:25564",
						  "connectionMode": "HOLEPUNCH",
						  "secret": "%s",
						  "serverName": "Cool Pack"
						}
						"""
						.formatted(secret),
				ConnectionJsons.KnownHostsBootstrapFields.class);
		BootstrapConfig.Validated validated = BootstrapConfig.validate(fields);
		assertEquals("play.example.com:25565", AddressHelpers.formatAddress(validated.origin()));
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(validated.endpoint()));
		assertEquals(FINGERPRINT, validated.fingerprint());
		assertEquals("abc1234", validated.modpackId());
		assertEquals(ModpackConnectionMode.HOLEPUNCH, validated.connectionMode());
		assertEquals(secret, validated.secret());
		assertEquals("Cool Pack", validated.serverName());
	}

	@Test
	void httpBootstrapValidatesAndInstallsWithoutSecretWhileOriginAloneDoesNotInstall() {
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools.parse(
				"""
						{"origin": "Play.Example.com", "modpackId": "abc1234", "endpoint": "Downloads.Example.com:25564", "connectionMode": "HTTP"}
						""",
				ConnectionJsons.KnownHostsBootstrapFields.class);
		BootstrapConfig.Validated validated = BootstrapConfig.validate(fields);
		assertEquals("play.example.com:25565", AddressHelpers.formatAddress(validated.origin()));
		assertEquals("downloads.example.com:25564", AddressHelpers.formatAddress(validated.endpoint()));
		assertEquals(ModpackConnectionMode.HTTP, validated.connectionMode());
		assertTrue(validated.installsModpack());
		assertFalse(validated.hasSecret());
		assertNull(validated.fingerprint());
		ConnectionJsons.KnownHostsBootstrapFields installed = BootstrapConfig.install(
				validated.origin(), null, validated.modpackId(), validated.endpoint(), ModpackConnectionMode.HTTP, null,
				null);
		assertEquals(ModpackConnectionMode.HTTP, installed.connectionMode);
		assertNull(installed.secret);
		assertNull(installed.serverName);
		ConnectionJsons.KnownHostsBootstrapFields originOnly = new ConnectionJsons.KnownHostsBootstrapFields();
		originOnly.origin = "play.example.com";
		BootstrapConfig.Validated bare = BootstrapConfig.validate(originOnly);
		assertNull(bare.fingerprint());
		assertFalse(bare.installsModpack());
		assertNull(bare.serverName());
	}

	@Test
	void validateRejectsMixedUnsafeAndIncompleteBootstrapForms() {
		ConnectionJsons.KnownHostsBootstrapFields pinWithSecret = new ConnectionJsons.KnownHostsBootstrapFields();
		pinWithSecret.origin = "play.example.com";
		pinWithSecret.fingerprint = FINGERPRINT;
		pinWithSecret.secret = Secrets.generateSecret().secret();
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(pinWithSecret));
		ConnectionJsons.KnownHostsBootstrapFields anonymous = new ConnectionJsons.KnownHostsBootstrapFields();
		anonymous.origin = "play.example.com";
		anonymous.fingerprint = FINGERPRINT;
		anonymous.modpackId = "abc1234";
		anonymous.endpoint = "downloads.example.com:25564";
		anonymous.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		anonymous.secret = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[Secrets.BYTE_LENGTH]);
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(anonymous));
		ConnectionJsons.KnownHostsBootstrapFields noMode = new ConnectionJsons.KnownHostsBootstrapFields();
		noMode.origin = "play.example.com";
		noMode.fingerprint = FINGERPRINT;
		noMode.modpackId = "abc1234";
		noMode.endpoint = "downloads.example.com:25564";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(noMode));
		ConnectionJsons.KnownHostsBootstrapFields mixed = new ConnectionJsons.KnownHostsBootstrapFields();
		mixed.origin = "play.example.com";
		mixed.fingerprint = FINGERPRINT;
		mixed.modpackId = "abc1234";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(mixed));
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("endpointCases")
	void resolveEndpointFollowsTheModeAndAdvertisedOverride(
			String expected,
			String origin,
			ServerConfigFieldsV3 config,
			ModpackConnectionMode mode) {
		assertEquals(
				expected, AddressHelpers.formatAddress(
						BootstrapConfig.resolveEndpoint(AddressHelpers.parseOrigin(origin), config, null, mode)));
	}

	static Stream<Arguments> endpointCases() {
		ServerConfigFieldsV3 bound = new ServerConfigFieldsV3();
		bound.bindPort = 25567;
		ServerConfigFieldsV3 httpBound = new ServerConfigFieldsV3();
		httpBound.bindPort = 25568;
		ServerConfigFieldsV3 advertised = new ServerConfigFieldsV3();
		advertised.advertisedEndpointHost = " Downloads.Example.com ";
		advertised.advertisedEndpointPort = 25564;
		advertised.bindPort = 25568;
		return Stream.of(
				Arguments.of(
						"play.example.com:25566", "play.example.com:25566", new ServerConfigFieldsV3(),
						ModpackConnectionMode.HOLEPUNCH),
				Arguments.of("play.example.com:25567", "play.example.com:25566", bound, ModpackConnectionMode.MAGIC),
				Arguments.of(
						"play.example.com:25566", "play.example.com:25566", new ServerConfigFieldsV3(),
						ModpackConnectionMode.MAGIC),
				Arguments.of("play.example.com:25568", "play.example.com:25566", httpBound, ModpackConnectionMode.HTTP),
				Arguments.of(
						"downloads.example.com:25564", "play.example.com:25566", advertised,
						ModpackConnectionMode.HTTP),
				Arguments.of(
						"downloads.example.com:25564", "play.example.com:25566", advertised,
						ModpackConnectionMode.HOLEPUNCH));
	}

	@Test
	void resolveEndpointKeepsAnIpv6OriginBracketed() {
		assertEquals(
				"[::1]:25566",
				AddressHelpers.formatAddress(
						BootstrapConfig.resolveEndpoint(
								AddressHelpers.parseOrigin("[::1]:25566"), new ServerConfigFieldsV3(), null,
								ModpackConnectionMode.HOLEPUNCH)));

		ServerConfigFieldsV3 advertised = new ServerConfigFieldsV3();
		advertised.advertisedEndpointHost = "2001:DB8::1";
		advertised.advertisedEndpointPort = 25564;
		assertEquals(
				"[2001:db8::1]:25564",
				AddressHelpers.formatAddress(
						BootstrapConfig.resolveEndpoint(
								AddressHelpers.parseOrigin("[::1]:25566"), advertised, null,
								ModpackConnectionMode.HOLEPUNCH)));
	}

	@Test
	void resolveEndpointRequiresBindPortForHttpAndPrefersAnExplicitEndpoint() {
		assertThrows(
				IllegalArgumentException.class,
				() -> BootstrapConfig.resolveEndpoint(
						AddressHelpers.parseOrigin("play.example.com"), new ServerConfigFieldsV3(), null,
						ModpackConnectionMode.HTTP));
		assertEquals(
				"downloads.example.com:25564",
				AddressHelpers.formatAddress(
						BootstrapConfig.resolveEndpoint(
								AddressHelpers.parseOrigin("play.example.com"), new ServerConfigFieldsV3(),
								"Downloads.Example.com:25564", ModpackConnectionMode.HTTP)));
	}

	@Test
	void httpBootstrapValidatesAndPreservesEndpointPaths() {
		ConnectionJsons.KnownHostsBootstrapFields fields = ConfigTools.parse("""
				{
				  "origin": "play.example.com",
				  "modpackId": "abc1234",
				  "endpoint": "cdn.example.com:443",
				  "connectionMode": "HTTP",
				  "path": "my-pack/",
				  "documentsPath": "/v/1.4.0-12/"
				}
				""", ConnectionJsons.KnownHostsBootstrapFields.class);
		BootstrapConfig.Validated validated = BootstrapConfig.validate(fields);
		assertEquals("/my-pack", validated.path());
		assertEquals("/v/1.4.0-12", validated.documentsPath());

		ConnectionJsons.KnownHostsBootstrapFields exported = BootstrapConfig.install(
				validated.origin(), null, validated.modpackId(), validated.endpoint(), ModpackConnectionMode.HTTP,
				"my-pack/", "v/1.4.0-12", null, null);
		assertEquals("/my-pack", exported.path);
		assertEquals("/v/1.4.0-12", exported.documentsPath);

		ConnectionJsons.KnownHostsBootstrapFields holepunchPath = new ConnectionJsons.KnownHostsBootstrapFields();
		holepunchPath.origin = "play.example.com";
		holepunchPath.modpackId = "abc1234";
		holepunchPath.endpoint = "play.example.com:25565";
		holepunchPath.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		holepunchPath.path = "/my-pack";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(holepunchPath));

		ConnectionJsons.KnownHostsBootstrapFields pathWithoutEndpoint = new ConnectionJsons.KnownHostsBootstrapFields();
		pathWithoutEndpoint.origin = "play.example.com";
		pathWithoutEndpoint.path = "/my-pack";
		assertThrows(IllegalArgumentException.class, () -> BootstrapConfig.validate(pathWithoutEndpoint));
	}
}
