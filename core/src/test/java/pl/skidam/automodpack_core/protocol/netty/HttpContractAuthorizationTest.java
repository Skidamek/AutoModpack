package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.loader.GameCallService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.utils.Threads;

/** Player authorization runs off the event loop while request order and failure handling stay exact. */
class HttpContractAuthorizationTest extends HttpContractFixtures {
	@Test
	void aBlockedPlayerCheckDoesNotStallAnotherChannelOnTheSameEventLoop() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		fixture();
		Secrets.Secret blockedSecret = Secrets.generateSecret();
		Secrets.Secret fastSecret = Secrets.generateSecret();
		String blockedId = UUID.randomUUID().toString();
		String fastId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(blockedId, blockedSecret, "BlockedPlayer");
		SecretsStore.saveHostSecret(fastId, fastSecret, "FastPlayer");

		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		GameCallService previous = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> {
			if ("BlockedPlayer".equals(playerName)) {
				entered.countDown();
				try {
					release.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
			return true;
		});
		ExecutorService authExecutor = Executors.newFixedThreadPool(2, Threads.daemon("test-auth-%d"));
		DefaultEventLoopGroup eventLoop = new DefaultEventLoopGroup(1, Threads.daemon("test-contract-loop-%d"));
		Channel serverChannel = null;
		try {
			LocalAddress address = new LocalAddress("http-contract-" + UUID.randomUUID());
			serverChannel = new ServerBootstrap().group(eventLoop)
					.channel(LocalServerChannel.class)
					.childHandler(new ChannelInitializer<LocalChannel>() {
						@Override
						protected void initChannel(LocalChannel channel) {
							channel.pipeline().addLast(new HttpContractHandler(server, authExecutor, false));
						}
					})
					.bind(address)
					.sync()
					.channel();

			CompletableFuture<byte[]> blocked = new CompletableFuture<>();
			Channel blockedChannel = connect(eventLoop, address, blocked);
			blockedChannel.writeAndFlush(
					Unpooled.copiedBuffer(
							request("/head", "Authorization: Bearer " + blockedSecret.secret(), "Connection: close"),
							StandardCharsets.UTF_8));
			assertTrue(entered.await(5, TimeUnit.SECONDS), "the blocked player check must reach the game call");

			CompletableFuture<byte[]> fast = new CompletableFuture<>();
			Channel fastChannel = connect(eventLoop, address, fast);
			fastChannel.writeAndFlush(
					Unpooled.copiedBuffer(
							request("/head", "Authorization: Bearer " + fastSecret.secret(), "Connection: close"),
							StandardCharsets.UTF_8));
			byte[] fastResponse = fast.get(5, TimeUnit.SECONDS);
			assertTrue(headOf(fastResponse).startsWith("HTTP/1.1 200 OK\r\n"), headOf(fastResponse));
			assertEquals(1, release.getCount(), "the fast channel answered while the blocked check was still parked");

			release.countDown();
			byte[] blockedResponse = blocked.get(5, TimeUnit.SECONDS);
			assertTrue(headOf(blockedResponse).startsWith("HTTP/1.1 200 OK\r\n"), headOf(blockedResponse));
		} finally {
			release.countDown();
			LoaderServices.installGameCall(previous);
			SecretsStore.removeHostSecret(blockedId);
			SecretsStore.removeHostSecret(fastId);
			if (serverChannel != null) serverChannel.close().sync();
			eventLoop.shutdownGracefully().sync();
			authExecutor.shutdownNow();
		}
	}

	@Test
	void pipelinedRequestsWaitInOrderWhileAFreshPlayerCheckRuns() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		Fixture fixture = fixture();
		Secrets.Secret secret = Secrets.generateSecret();
		String playerId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(playerId, secret, "Player");
		AtomicInteger gameCalls = new AtomicInteger();
		GameCallService previous = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> {
			gameCalls.incrementAndGet();
			return true;
		});
		try {
			ManualExecutor authExecutor = new ManualExecutor();
			HttpContractHandler handler = new HttpContractHandler(server, authExecutor, false);
			EmbeddedChannel channel = new EmbeddedChannel(handler);
			channels.add(channel);
			String first = request("/head", "Authorization: Bearer " + secret.secret());
			String second = request("/journal", "Authorization: Bearer " + secret.secret());
			channel.writeInbound(Unpooled.copiedBuffer(first + second, StandardCharsets.UTF_8));
			channel.runPendingTasks();
			assertEquals(
					0, channel.outboundMessages().size(),
					"a pipelined request must wait behind the fresh player check");
			assertEquals(1, authExecutor.size());

			authExecutor.runAll();
			settle(channel);
			byte[] wire = drained(channel);
			assertEquals(1, gameCalls.get(), "the accepted player answer is reused inside the keep-alive window");
			assertEquals(2, countOccurrences(wire, "HTTP/1.1 200 OK\r\n"));

			int firstHeadEnd = headerEnd(wire);
			int firstLength = contentLength(new String(wire, 0, firstHeadEnd, StandardCharsets.US_ASCII));
			int secondStart = firstHeadEnd + firstLength;
			int secondHeadEnd = secondStart + headerEnd(Arrays.copyOfRange(wire, secondStart, wire.length));
			assertArrayEquals(
					Files.readAllBytes(fixture.headPath()), Arrays.copyOfRange(wire, firstHeadEnd, secondStart));
			assertTrue(
					new String(wire, secondStart, secondHeadEnd - secondStart, StandardCharsets.US_ASCII)
							.startsWith("HTTP/1.1 200 OK\r\n"));
			assertArrayEquals(
					Files.readAllBytes(fixture.journalPath()), Arrays.copyOfRange(wire, secondHeadEnd, wire.length));
		} finally {
			LoaderServices.installGameCall(previous);
			SecretsStore.removeHostSecret(playerId);
		}
	}

	@Test
	void aDisconnectWhileThePlayerCheckIsInFlightDropsTheSpan() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		fixture();
		Secrets.Secret secret = Secrets.generateSecret();
		String playerId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(playerId, secret, "Player");
		GameCallService previous = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> true);
		try {
			ManualExecutor authExecutor = new ManualExecutor();
			HttpContractHandler handler = new HttpContractHandler(server, authExecutor, false);
			EmbeddedChannel channel = new EmbeddedChannel(handler);
			channels.add(channel);
			channel.writeInbound(
					Unpooled.copiedBuffer(
							request("/head", "Authorization: Bearer " + secret.secret()), StandardCharsets.UTF_8));
			channel.runPendingTasks();
			assertEquals(1, server.activityTracker().snapshot(Map.of()).inFlight().size(), "the check is still queued");

			channel.close();
			channel.runPendingTasks();
			assertTrue(
					server.activityTracker().snapshot(Map.of()).inFlight().isEmpty(),
					"a disconnect must complete the in-flight span");
			authExecutor.runAll();
			channel.runPendingTasks();
			assertTrue(
					server.activityTracker().snapshot(Map.of()).inFlight().isEmpty(),
					"the late answer must not revive the dropped span");
		} finally {
			LoaderServices.installGameCall(previous);
			SecretsStore.removeHostSecret(playerId);
		}
	}

	@Test
	void aRejectedAuthorizationExecutorFailsClosedAndCompletesTheSpan() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		fixture();
		Secrets.Secret secret = Secrets.generateSecret();
		String playerId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(playerId, secret, "Player");
		try {
			HttpContractHandler handler = new HttpContractHandler(server, command -> {
				throw new RejectedExecutionException("authorization executor gone");
			}, false);
			EmbeddedChannel channel = new EmbeddedChannel(handler);
			channels.add(channel);
			String response = exchange(channel, request("/head", "Authorization: Bearer " + secret.secret()));
			assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
			assertFalse(channel.isOpen(), "an authorization failure closes the lane");
			ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
			assertTrue(snapshot.inFlight().isEmpty(), "a rejected check must complete its span");
			assertEquals(1, snapshot.totalRequests());
			assertEquals(401, snapshot.recent().get(0).status());
		} finally {
			SecretsStore.removeHostSecret(playerId);
		}
	}

	@Test
	void aFailingPlayerCheckFailsClosedAndCompletesTheSpan() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		fixture();
		Secrets.Secret secret = Secrets.generateSecret();
		String playerId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(playerId, secret, "Player");
		GameCallService previous = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> {
			throw new IllegalStateException("game thread unavailable");
		});
		try {
			HttpContractHandler handler = new HttpContractHandler(server, Runnable::run, false);
			EmbeddedChannel channel = new EmbeddedChannel(handler);
			channels.add(channel);
			String response = exchange(channel, request("/head", "Authorization: Bearer " + secret.secret()));
			assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
			assertFalse(channel.isOpen(), "a failed check closes the lane");
			ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
			assertTrue(snapshot.inFlight().isEmpty(), "a failed check must complete its span");
			assertEquals(1, snapshot.totalRequests());
			assertEquals(401, snapshot.recent().get(0).status());
		} finally {
			LoaderServices.installGameCall(previous);
			SecretsStore.removeHostSecret(playerId);
		}
	}

	@Test
	void aTimedOutPlayerCheckAnswers503WithRetryAfterAndCompletesTheSpan() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		fixture();
		Secrets.Secret secret = Secrets.generateSecret();
		String playerId = UUID.randomUUID().toString();
		SecretsStore.saveHostSecret(playerId, secret, "Player");
		GameCallService previous = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> {
			throw new Secrets.AuthorizationUnavailableException(
					"the server tick thread timed out", new TimeoutException("5 s"));
		});
		try {
			HttpContractHandler handler = new HttpContractHandler(server, Runnable::run, false);
			EmbeddedChannel channel = new EmbeddedChannel(handler);
			channels.add(channel);
			String response = exchange(channel, request("/head", "Authorization: Bearer " + secret.secret()));
			assertTrue(response.startsWith("HTTP/1.1 503 Service Unavailable\r\n"), response);
			assertTrue(response.contains("Retry-After: 2\r\n"), response);
			assertFalse(channel.isOpen(), "a transient authorization failure closes the lane so the client redials");
			ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
			assertTrue(snapshot.inFlight().isEmpty(), "a timed-out check must complete its span");
			assertEquals(1, snapshot.totalRequests());
			assertEquals(503, snapshot.recent().get(0).status());
		} finally {
			LoaderServices.installGameCall(previous);
			SecretsStore.removeHostSecret(playerId);
		}
	}

	private static Channel connect(
			DefaultEventLoopGroup eventLoop,
			LocalAddress address,
			CompletableFuture<byte[]> response) throws InterruptedException {
		Bootstrap bootstrap = new Bootstrap().group(eventLoop)
				.channel(LocalChannel.class)
				.handler(new ChannelInitializer<LocalChannel>() {
					@Override
					protected void initChannel(LocalChannel channel) {
						channel.pipeline().addLast(new Collector(response));
					}
				});
		ChannelFuture connected = bootstrap.connect(address);
		assertTrue(connected.await(5, TimeUnit.SECONDS), "a channel on the shared event loop must connect");
		return connected.channel();
	}

	/** Collects one close-framed response; every test request asks the server to close after its body. */
	private static final class Collector extends ChannelInboundHandlerAdapter {
		private final CompletableFuture<byte[]> response;
		private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

		Collector(CompletableFuture<byte[]> response) {
			this.response = response;
		}

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			try {
				if (msg instanceof ByteBuf buffer) {
					byte[] chunk = new byte[buffer.readableBytes()];
					buffer.readBytes(chunk);
					bytes.writeBytes(chunk);
				}
			} finally {
				ReferenceCountUtil.release(msg);
			}
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) {
			response.complete(bytes.toByteArray());
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			response.completeExceptionally(cause);
			ctx.close();
		}
	}

	private static final class ManualExecutor implements Executor {
		private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

		@Override
		public void execute(Runnable command) {
			tasks.addLast(command);
		}

		int size() {
			return tasks.size();
		}

		void runAll() {
			while (!tasks.isEmpty()) tasks.removeFirst().run();
		}
	}

	private static int headerEnd(byte[] wire) {
		for (int index = 0; index + 4 <= wire.length; index++) {
			if (wire[index] == '\r' && wire[index + 1] == '\n' && wire[index + 2] == '\r' && wire[index + 3] == '\n') {
				return index + 4;
			}
		}
		throw new AssertionError("No response head terminator");
	}

	private static int contentLength(String head) {
		for (String line : head.split("\r\n")) {
			if (line.regionMatches(true, 0, "Content-Length: ", 0, "Content-Length: ".length())) {
				return Integer.parseInt(line.substring("Content-Length: ".length()));
			}
		}
		throw new AssertionError("No Content-Length in " + head);
	}
}
