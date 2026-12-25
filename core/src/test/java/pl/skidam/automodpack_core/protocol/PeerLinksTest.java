package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyPairGenerator;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.protobuf.ProtobufVarint32FrameDecoder;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.mcholepunch.HolepunchClient;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.HolepunchHandler;
import pl.skidam.mcholepunch.HolepunchOptions;
import pl.skidam.mcholepunch.HolepunchRoute;
import pl.skidam.mcholepunch.server.netty.NettyChannelRegistry;
import pl.skidam.mcholepunch.server.netty.NettyLoginClaimHandler;

/** The loopback stand-in for a host only another mod's channel can reach; a plain Netty socket plays that link. */
class PeerLinksTest {
	private static final InetSocketAddress HOST = PeerHosts.origin("0123abcd");

	private final NioEventLoopGroup group = new NioEventLoopGroup(2);

	@AfterEach
	void tearDown() {
		PeerLinks.close();
		group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
	}

	@Test
	void everySocketIsItsOwnLaneAndCarriesItsBytesInOrder() throws Exception {
		AtomicInteger lanes = new AtomicInteger();
		InetSocketAddress host = listen(channel -> {
			lanes.incrementAndGet();
			channel.pipeline().addLast(new Echo());
		});
		link(host);
		InetSocketAddress loopback = PeerLinks.transportAddress(HOST.getHostString());
		assertTrue(loopback.getAddress().isLoopbackAddress());
		byte[] payload = new byte[8 * 1024 * 1024];
		new Random(7).nextBytes(payload);
		try (Socket first = connect(loopback); Socket second = connect(loopback)) {
			CompletableFuture<Void> sent = CompletableFuture.runAsync(() -> {
				try {
					first.getOutputStream().write(payload);
				} catch (IOException e) {
					throw new IllegalStateException(e);
				}
			});
			second.getOutputStream().write(new byte[]{1, 2, 3});
			assertArrayEquals(new byte[]{1, 2, 3}, second.getInputStream().readNBytes(3));
			assertArrayEquals(payload, first.getInputStream().readNBytes(payload.length));
			sent.get(5, TimeUnit.SECONDS);
		}
		assertEquals(2, lanes.get());
	}

	@Test
	void aHolepunchLoginPassesThroughTheLink() throws Exception {
		KeyPairGenerator rsa = KeyPairGenerator.getInstance("RSA");
		rsa.initialize(1024);
		var key = rsa.generateKeyPair();
		InetSocketAddress host = listen(channel -> {
			channel.pipeline().addLast("splitter", new ProtobufVarint32FrameDecoder());
			NettyLoginClaimHandler.install(channel.pipeline(), key, NetUtils.HOLEPUNCH_MARKER, false);
		});
		link(host);
		NettyChannelRegistry.Registration registration = NettyChannelRegistry
				.register(1024 * 1024, (channel, connection) -> channel.pipeline().addLast(new Echo()));
		try {
			HolepunchRoute route = LaneConnector.resolveRouteAsync(
					connection(ModpackConnectionMode.HOLEPUNCH), Deadline.after(NetworkTimings.DIRECT_DNS_TIMEOUT))
					.get(5, TimeUnit.SECONDS);
			assertEquals(HOST.getHostString(), route.handshakeHost());
			CompletableFuture<byte[]> echoed = new CompletableFuture<>();
			HolepunchConnection connection = HolepunchClient.connect(route, 767, new HolepunchHandler() {
				@Override
				public void onRead(ByteBuffer data) {
					byte[] bytes = new byte[data.remaining()];
					data.get(bytes);
					echoed.complete(bytes);
				}
			}, HolepunchOptions.builder().marker(NetUtils.HOLEPUNCH_MARKER).build())
					.toCompletableFuture()
					.get(10, TimeUnit.SECONDS);
			connection.write(ByteBuffer.wrap(new byte[]{4, 5, 6}));
			assertArrayEquals(new byte[]{4, 5, 6}, echoed.get(5, TimeUnit.SECONDS));
			connection.close();
		} finally {
			registration.close();
		}
	}

	@Test
	void eitherSideClosingEndsTheLane() throws Exception {
		CompletableFuture<Channel> accepted = new CompletableFuture<>();
		link(listen(accepted::complete));
		try (Socket socket = connect(PeerLinks.transportAddress(HOST.getHostString()))) {
			accepted.get(5, TimeUnit.SECONDS).close();
			assertEquals(-1, socket.getInputStream().read());
		}
		CompletableFuture<Channel> next = new CompletableFuture<>();
		link(listen(next::complete));
		connect(PeerLinks.transportAddress(HOST.getHostString())).close();
		assertTrue(next.get(5, TimeUnit.SECONDS).closeFuture().await(5, TimeUnit.SECONDS));
	}

	@Test
	void anUnreachableLinkClosesTheSocket() throws Exception {
		link(closedPort());
		try (Socket socket = connect(PeerLinks.transportAddress(HOST.getHostString()))) {
			assertEquals(-1, socket.getInputStream().read());
		}
	}

	@Test
	void onlyTheLinkedHostIsReachableAndOnlyByHolepunch() throws Exception {
		assertRouteFails(ModpackConnectionMode.HOLEPUNCH);
		link(listen(channel -> {}));
		LaneConnector
				.resolveRouteAsync(
						connection(ModpackConnectionMode.HOLEPUNCH), Deadline.after(NetworkTimings.DIRECT_DNS_TIMEOUT))
				.get(5, TimeUnit.SECONDS);
		assertRouteFails(ModpackConnectionMode.HTTP);
		PeerLinks.open(PeerHosts.origin("another"), new PeerLinks.Link(NioSocketChannel::new, () -> HOST));
		assertRouteFails(ModpackConnectionMode.HOLEPUNCH);
	}

	private static void assertRouteFails(ModpackConnectionMode mode) {
		ExecutionException failure = assertThrows(
				ExecutionException.class,
				() -> LaneConnector
						.resolveRouteAsync(connection(mode), Deadline.after(NetworkTimings.DIRECT_DNS_TIMEOUT))
						.get(5, TimeUnit.SECONDS));
		assertInstanceOf(IOException.class, Throwables.unwrap(failure));
	}

	private static ConnectionJsons.ConnectionInfo connection(ModpackConnectionMode mode) {
		return new ConnectionJsons.ConnectionInfo(HOST, HOST, mode, null);
	}

	private static void link(InetSocketAddress host) {
		PeerLinks.open(HOST, new PeerLinks.Link(NioSocketChannel::new, () -> host));
	}

	private static Socket connect(InetSocketAddress address) throws IOException {
		Socket socket = new Socket(address.getAddress(), address.getPort());
		socket.setSoTimeout(10_000);
		return socket;
	}

	private static InetSocketAddress closedPort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			return (InetSocketAddress) socket.getLocalSocketAddress();
		}
	}

	private interface Accept {
		void accept(Channel channel) throws Exception;
	}

	private InetSocketAddress listen(Accept accept) throws Exception {
		return (InetSocketAddress) new ServerBootstrap().group(group)
				.channel(NioServerSocketChannel.class)
				.childHandler(new ChannelInitializer<Channel>() {
					@Override
					protected void initChannel(Channel channel) throws Exception {
						accept.accept(channel);
					}
				})
				.bind(InetAddress.getLoopbackAddress(), 0)
				.sync()
				.channel()
				.localAddress();
	}

	private static final class Echo extends ChannelInboundHandlerAdapter {
		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			ctx.writeAndFlush(msg);
		}
	}
}
