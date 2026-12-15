package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.auth.AuthorizationGate;
import pl.skidam.automodpack_core.auth.PlayerAccessSnapshot;
import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore.IssuedSecret;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Synchronous event-loop authorization: fresh snapshots, immediate revocation, and zero disk-reader involvement. */
class HttpContractAuthorizationTest extends HttpContractFixtures {
	private static final UUID PLAYER_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
	private static final String PLAYER_NAME = "Player";
	private static final String BEARER = Secrets.generateSecret().secret();
	private static final long ISSUED_AT = 1_700_000_000L;
	private static final long LIFETIME_HOURS = 1;

	private static final class AuthFixture {
		final Map<String, IssuedSecret> secrets = new HashMap<>();
		final AtomicReference<String> provisioning = new AtomicReference<>();
		final AtomicLong clock = new AtomicLong(ISSUED_AT);
		final AuthorizationGate gate = new AuthorizationGate(
				secrets::get, provisioning::get, () -> true, () -> LIFETIME_HOURS, clock::get);

		AuthFixture() {
			secrets.put(BEARER, new IssuedSecret(PLAYER_ID.toString(), ISSUED_AT, PLAYER_NAME));
			gate.publish(allowed());
		}

		AuthorizationGate gate() {
			return gate;
		}

		void publish(PlayerAccessSnapshot snapshot) {
			gate.publish(snapshot);
		}
	}

	private static PlayerAccessSnapshot allowed() {
		return new PlayerAccessSnapshot(true, false, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
	}

	private static PlayerAccessSnapshot whitelistWithoutPlayer() {
		return new PlayerAccessSnapshot(true, true, Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
	}

	@Test
	void anExpiredSecretIsRejectedWith401AndClosesTheLane() throws Exception {
		AuthFixture auth = new AuthFixture();
		auth.clock.set(ISSUED_AT + LIFETIME_HOURS * 3600);
		fixture(auth.gate());
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head", "Authorization: Bearer " + BEARER));
		assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
		assertEquals("", bodyOf(response));
		assertFalse(channel.isOpen(), "a denied request closes its lane");
		ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
		assertTrue(snapshot.inFlight().isEmpty());
		assertEquals(1, snapshot.totalRequests());
		assertEquals(401, snapshot.recent().get(0).status());
	}

	@Test
	void aRevokedSecretStopsWorkingOnTheNextRequestOfALiveLane() throws Exception {
		AuthFixture auth = new AuthFixture();
		fixture(auth.gate());
		EmbeddedChannel channel = channel();
		String first = exchange(channel, request("/head", "Authorization: Bearer " + BEARER));
		assertTrue(first.startsWith("HTTP/1.1 200 OK\r\n"), first);
		assertTrue(channel.isOpen());
		auth.secrets.remove(BEARER);
		String second = exchange(channel, request("/head", "Authorization: Bearer " + BEARER));
		assertTrue(second.startsWith("HTTP/1.1 401 Unauthorized\r\n"), second);
		assertFalse(channel.isOpen());
	}

	@Test
	void aStoppedServerAnswers503WithRetryAfterAndCompletesTheSpan() throws Exception {
		AuthFixture auth = new AuthFixture();
		auth.publish(PlayerAccessSnapshot.unavailable());
		fixture(auth.gate());
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head", "Authorization: Bearer " + BEARER));
		assertTrue(response.startsWith("HTTP/1.1 503 Service Unavailable\r\n"), response);
		assertTrue(response.contains("Retry-After: 2\r\n"), response);
		assertTrue(response.contains("Connection: close\r\n"), response);
		assertFalse(channel.isOpen(), "a transient authorization failure closes the lane so the client redials");
		ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
		assertTrue(snapshot.inFlight().isEmpty());
		assertEquals(1, snapshot.totalRequests());
		assertEquals(503, snapshot.recent().get(0).status());

		auth.publish(allowed());
		EmbeddedChannel recovered = channel();
		assertTrue(
				exchange(recovered, request("/head", "Authorization: Bearer " + BEARER))
						.startsWith("HTTP/1.1 200 OK\r\n"));
	}

	@Test
	void aDeniedPlayerAnswers401AndCompletesItsSpan() throws Exception {
		AuthFixture auth = new AuthFixture();
		auth.publish(whitelistWithoutPlayer());
		fixture(auth.gate());
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head", "Authorization: Bearer " + BEARER));
		assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
		assertFalse(channel.isOpen(), "a whitelist denial closes the lane");
		ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
		assertTrue(snapshot.inFlight().isEmpty());
		assertEquals(401, snapshot.recent().get(0).status());
	}

	@Test
	void provisioningBypassesBansAndExpiryAndRevocationAppliesImmediately() throws Exception {
		AuthFixture auth = new AuthFixture();
		String provisioning = Secrets.generateSecret().secret();
		auth.provisioning.set(provisioning);
		auth.publish(
				new PlayerAccessSnapshot(
						false, true, Set.of(), Set.of(), Set.of(PLAYER_ID), Set.of(PLAYER_NAME), Set.of()));
		auth.clock.set(Long.MAX_VALUE / 2);
		fixture(auth.gate());
		EmbeddedChannel channel = channel();
		String allowed = exchange(channel, request("/head", "Authorization: Bearer " + provisioning));
		assertTrue(allowed.startsWith("HTTP/1.1 200 OK\r\n"), allowed);
		assertTrue(channel.isOpen());
		auth.provisioning.set(null);
		String revoked = exchange(channel, request("/head", "Authorization: Bearer " + provisioning));
		assertTrue(revoked.startsWith("HTTP/1.1 401 Unauthorized\r\n"), revoked);
		assertFalse(channel.isOpen());
	}

	@Test
	void aRunningStreamFinishesWhileTheNextRequestStopsImmediately() throws Exception {
		AuthFixture auth = new AuthFixture();
		byte[] body = new byte[512 * 1024 * 3];
		new Random(7).nextBytes(body);
		Path object = tempDir.resolve("running.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer objectServer = new NettyServer(tempDir, auth.gate()) {
			@Override
			public Optional<GenerationHosting.HostedObject> hosted(String requestKey) {
				return requestKey.equals(hash) ? Optional.of(new GenerationHosting.HostedObject(object, body.length))
						: Optional.empty();
			}
		};
		HoldableChannel channel = new HoldableChannel(new HttpContractHandler(objectServer, Runnable::run, false));
		channels.add(channel);
		channel.writable = false;
		channel.writeInbound(
				Unpooled.copiedBuffer(
						request("/objects/" + hash, "Authorization: Bearer " + BEARER), StandardCharsets.UTF_8));
		channel.runPendingTasks();
		assertEquals(1, channel.outboundMessages().size(), "only the response head runs while draining is held");

		auth.publish(whitelistWithoutPlayer());
		channel.writeInbound(
				Unpooled.copiedBuffer(request("/head", "Authorization: Bearer " + BEARER), StandardCharsets.UTF_8));
		channel.runPendingTasks();
		assertEquals(1, channel.outboundMessages().size(), "the next request waits behind the running stream");

		channel.resume();
		settle(channel);
		byte[] wire = drained(channel);
		String firstHead = headOf(wire);
		assertTrue(firstHead.startsWith("HTTP/1.1 200 OK\r\n"), firstHead);
		assertTrue(firstHead.contains("Content-Length: " + body.length + "\r\n"), firstHead);
		int firstHeadEnd = firstHead.length();
		assertArrayEquals(body, Arrays.copyOfRange(wire, firstHeadEnd, firstHeadEnd + body.length));
		String secondHead = new String(wire, firstHeadEnd + body.length, 32, StandardCharsets.US_ASCII);
		assertTrue(secondHead.startsWith("HTTP/1.1 401 Unauthorized\r\n"), secondHead);
		assertFalse(channel.isOpen(), "the denied follow-up closes the lane after the running stream ended");
	}

	@Test
	void authorizationAndSlowObjectReadsNeverShareTheDiskReaderPool() throws Exception {
		AuthFixture auth = new AuthFixture();
		Fixture fixture = fixture(auth.gate());
		ServerConfigStore.current().validateSecrets = true;
		ServerConfigStore.current().disableInternalTLS = true;
		listenOnLoopback();
		assertTrue(server.start().isPresent());
		int port = port();

		Field readersField = NettyServer.class.getDeclaredField("diskReads");
		readersField.setAccessible(true);
		ExecutorService readers = (ExecutorService) readersField.get(server);
		TrackingExecutor tracking = new TrackingExecutor(readers);
		readersField.set(server, tracking);

		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		tracking.block(entered, release);
		CompletableFuture<byte[]> objectResponse = CompletableFuture.supplyAsync(() -> {
			try {
				return exchangePlain(
						port,
						request(
								"/objects/" + fixture.objectHash(), "Authorization: Bearer " + BEARER,
								"Connection: close"));
			} catch (IOException e) {
				throw new RuntimeException(e);
			}
		});
		try {
			assertTrue(entered.await(5, TimeUnit.SECONDS), "the object open must reach the reader pool");
			int readerTasksWhileBlocked = tracking.submitted.get();

			byte[] head = exchangePlain(port, request("/head", "Authorization: Bearer " + BEARER, "Connection: close"));
			assertTrue(headOf(head).startsWith("HTTP/1.1 200 OK\r\n"), headOf(head));
			assertArrayEquals(Files.readAllBytes(fixture.headPath()), bodyOf(head));
			assertEquals(
					readerTasksWhileBlocked, tracking.submitted.get(),
					"authorization and cached documents must never submit disk-reader tasks");

			byte[] denied = exchangePlain(port, request("/journal", "Connection: close"));
			assertTrue(headOf(denied).startsWith("HTTP/1.1 401 Unauthorized\r\n"), headOf(denied));
			assertEquals(
					readerTasksWhileBlocked, tracking.submitted.get(),
					"a rejected request must not submit a disk-reader task either");
		} finally {
			release.countDown();
		}
		byte[] objectWire = objectResponse.get(10, TimeUnit.SECONDS);
		assertTrue(headOf(objectWire).startsWith("HTTP/1.1 200 OK\r\n"), headOf(objectWire));
		assertArrayEquals(
				fixture.objectContent().getBytes(StandardCharsets.UTF_8), bodyOf(objectWire),
				"the blocked object stream completes unimpeded");
	}

	private static byte[] exchangePlain(int port, String request) throws IOException {
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5000);
			socket.setSoTimeout(15000);
			socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
			socket.getOutputStream().flush();
			return socket.getInputStream().readAllBytes();
		}
	}

	private static final class TrackingExecutor extends AbstractExecutorService {
		private final ExecutorService delegate;
		final AtomicInteger submitted = new AtomicInteger();
		private volatile CountDownLatch entered;
		private volatile CountDownLatch release;

		private TrackingExecutor(ExecutorService delegate) {
			this.delegate = delegate;
		}

		void block(CountDownLatch entered, CountDownLatch release) {
			this.entered = entered;
			this.release = release;
		}

		@Override
		public void execute(Runnable command) {
			submitted.incrementAndGet();
			CountDownLatch currentEntered = entered;
			CountDownLatch currentRelease = release;
			if (currentEntered == null || currentRelease == null) {
				delegate.execute(command);
				return;
			}
			delegate.execute(() -> {
				currentEntered.countDown();
				try {
					currentRelease.await(10, TimeUnit.SECONDS);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
				}
				command.run();
			});
		}

		@Override
		public void shutdown() {
			delegate.shutdown();
		}

		@Override
		public List<Runnable> shutdownNow() {
			return delegate.shutdownNow();
		}

		@Override
		public boolean isShutdown() {
			return delegate.isShutdown();
		}

		@Override
		public boolean isTerminated() {
			return delegate.isTerminated();
		}

		@Override
		public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
			return delegate.awaitTermination(timeout, unit);
		}
	}
}
