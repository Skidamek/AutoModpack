package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.protobuf.ProtobufVarint32FrameDecoder;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.server.netty.NettyLoginClaimHandler;

/** A pack on a static host, which has no {@code /advertise}, while the Minecraft server answers it on the game port. */
class GamePortAdvertisementTest {
	@TempDir
	Path directory;

	private final NioEventLoopGroup group = new NioEventLoopGroup(2);
	private final AtomicInteger gamePortConnections = new AtomicInteger();
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	private ServerConfigJsons.ServerConfigFieldsV3 config;
	private Environment previousEnvironment;
	private Object previousProtocols;
	private volatile String missingStatus = "404 Not Found";
	private String modpackId;
	private NettyServer server;
	private TlsPeer staticHost;
	private InetSocketAddress gamePort;

	@BeforeEach
	void setUp() throws Exception {
		previousEnvironment = TestEnvironment.swap("fabric", "1.21.1", "5.0.0", "0.16.10");
		previousProtocols = swapProtocols(Map.of("1.21.1", List.of(767)));
		previousConfig = ServerConfigStore.installed();
		config = new ServerConfigJsons.ServerConfigFieldsV3();
		config.connectionMode = ModpackConnectionMode.HTTP;
		config.bindPort = -1;
		config.validateSecrets = false;
		ServerConfigStore.install(config);

		GroupManifest manifest = TestPacks.manifest("Static Pack", "config/example.txt", "one");
		var head = TestPacks.head(manifest);
		modpackId = manifest.modpackId();
		Path headFile = directory.resolve("head.json");
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		server = new NettyServer(directory);
		server.replacePaths(
				new GenerationHosting(
						Map.of(GenerationHosting.HEAD_DOCUMENT_KEY, headFile),
						new GenerationHosting.HostedCatalogue(manifest, head.contentToken)));
		staticHost = new TlsPeer(request -> TlsPeer.Response.status(missingStatus));

		KeyPair loginKey = ServerHolepunchBridge.loginKeyPair();
		gamePort = (InetSocketAddress) new ServerBootstrap().group(group)
				.channel(NioServerSocketChannel.class)
				.childHandler(new ChannelInitializer<Channel>() {
					@Override
					protected void initChannel(Channel channel) {
						gamePortConnections.incrementAndGet();
						if (!ServerHolepunchBridge.isRegistered()) {
							channel.close();
							return;
						}
						channel.pipeline().addLast("splitter", new ProtobufVarint32FrameDecoder());
						NettyLoginClaimHandler
								.install(channel.pipeline(), loginKey, ServerHolepunchBridge.marker(), false);
					}
				})
				.bind(InetAddress.getLoopbackAddress(), 0)
				.sync()
				.channel()
				.localAddress();
	}

	@AfterEach
	void tearDown() throws Exception {
		swapProtocols(previousProtocols);
		server.stop();
		staticHost.close();
		group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
		ServerConfigStore.install(previousConfig);
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void aClientThatKnowsTheServerReadsTheSignedAdvertisementFromTheGamePort() throws Exception {
		server.start();
		assertFalse(server.isRunning(), "advertising hosts no pack");

		assertEquals(modpackId, fetch(server.signingFingerprint()).pack.modpackId);
		assertTrue(staticHost.requests.contains("/advertise.sig"), "the advertised route is asked first");
		assertEquals(1, gamePortConnections.get());

		// A bucket that does not let the public list it answers 403 for a file it does not have.
		missingStatus = "403 Forbidden";
		assertEquals(modpackId, fetch(server.signingFingerprint()).pack.modpackId);
	}

	@Test
	void anotherKeyOnTheGamePortIsStillAnIdentityMismatch() {
		server.start();
		assertTrue(failure("ab".repeat(32)) instanceof SigningPinMismatchException);
	}

	@Test
	void aClientThatDoesNotKnowTheServerNeverMeetsTheGamePortCertificate() {
		server.start();
		assertEquals(HttpStatusException.Verdict.MISSING, HttpStatusException.verdictOf(failure(null)));
		assertEquals(0, gamePortConnections.get());
	}

	@Test
	void aServerThatOnlyPointsAtAnotherHostSignsNothingForIt() {
		config.modpackHost = false;
		server.start();
		assertFalse(ServerHolepunchBridge.isRegistered());
		assertFalse(failure(server.signingFingerprint()) instanceof CertificatePinMismatchException);
	}

	@Test
	void aConfigChangeReplacesTheGamePortAdvertisement() {
		server.start();
		assertTrue(ServerHolepunchBridge.isRegistered());

		config.connectionMode = ModpackConnectionMode.HOLEPUNCH;
		server.start();
		assertTrue(server.isRunning(), "the pack itself is served on the game port now");
		server.stop();

		config.connectionMode = ModpackConnectionMode.HTTP;
		server.start();
		config.modpackHost = false;
		server.start();
		assertFalse(ServerHolepunchBridge.isRegistered(), "turning hosting off closes it");
	}

	/** The protocol table ships in the outer jar, which a unit test does not have. */
	private static Object swapProtocols(Object protocols) throws Exception {
		var field = MinecraftProtocols.class.getDeclaredField("table");
		field.setAccessible(true);
		Object previous = field.get(null);
		field.set(null, protocols);
		return previous;
	}

	private WireJsons.AdvertiseFields fetch(String signingFingerprint) throws Exception {
		ConnectionJsons.ConnectionInfo route = staticHost.pinnedConnectionInfo();
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(
				gamePort, route.endpoint, route.connectionMode, route.expectedFingerprint);
		info.expectedSigningFingerprint = signingFingerprint;
		return AdvertiseFetcher.fetchAsync(info).get(TlsPeer.AWAIT_SECONDS, TimeUnit.SECONDS);
	}

	private Throwable failure(String signingFingerprint) {
		return Throwables.unwrap(assertThrows(ExecutionException.class, () -> fetch(signingFingerprint)));
	}
}
