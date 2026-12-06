package pl.skidam.automodpack_core.protocol.netty.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.airlift.compress.zstd.ZstdInputStream;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.auth.Secrets;
import pl.skidam.automodpack_core.auth.SecretsStore;
import pl.skidam.automodpack_core.client.AdvertiseFetcher;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.config.ModpackJsons;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.config.WireJsons;
import pl.skidam.automodpack_core.loader.GameCallService;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.candidate.StagedObject;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.modpack.group.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.host.HostAdvertisement;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.utils.HashUtils;

/** The hand-rolled HTTP/1.1 contract handler, the AMMH gate, the proxy header, hosting resolution, and the activity ring. */
class HttpContractTest {
	@TempDir
	Path tempDir;

	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;
	private NettyServer server;
	private final List<EmbeddedChannel> channels = new ArrayList<>();

	@BeforeEach
	void setUp() {
		previousConfig = ServerConfigStore.installed();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().validateSecrets = false;
	}

	@AfterEach
	void tearDown() {
		for (EmbeddedChannel channel : channels) channel.finishAndReleaseAll();
		channels.clear();
		if (server != null) server.stop();
		ServerConfigStore.install(previousConfig);
	}

	@Test
	void headAndJournalRoutesServeDocuments() throws Exception {
		Fixture fixture = fixture();
		String head = Files.readString(fixture.headPath(), StandardCharsets.UTF_8);
		byte[] headBytes = head.getBytes(StandardCharsets.UTF_8);
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head"));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("Content-Length: " + headBytes.length + "\r\n"), response);
		assertTrue(response.contains("Content-Type: application/octet-stream\r\n"), response);
		assertFalse(response.contains("ETag:"), response);
		assertEquals(head, bodyOf(response));
		String journal = exchange(channel, request("/journal"));
		assertTrue(journal.startsWith("HTTP/1.1 200 OK\r\n"), journal);
		assertEquals(Files.readString(fixture.journalPath(), StandardCharsets.UTF_8), bodyOf(journal));
		assertTrue(channel.isOpen());
	}

	@Test
	void objectRoutesNormalizeCaseAndRejectBadKeys() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/objects/" + fixture.objectHash().toUpperCase(Locale.ROOT)));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("ETag: \"" + fixture.objectHash() + "\"\r\n"), response);
		assertEquals(fixture.objectContent(), bodyOf(response));
		for (String bad : List.of("/objects/zzzz", "/unknown", "/head/", "/head?v=2", "/waiting-music.ogg")) assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(channel, request(bad))), bad);
		assertTrue(channel.isOpen());
	}

	@Test
	void nonGetPercentEncodingAndDeclaredBodiesAreRejected() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		assertTrue(exchange(channel, "POST /head HTTP/1.1\r\nHost: contract.test\r\n\r\n").startsWith("HTTP/1.1 405 Method Not Allowed\r\n"));
		assertTrue(channel.isOpen());
		assertTrue(exchange(channel, request("/head%2Fx")).startsWith("HTTP/1.1 400 Bad Request\r\n"));
		assertFalse(channel.isOpen());
		EmbeddedChannel smuggled = channel();
		String inner = request("/head");
		String body = "POST /head HTTP/1.1\r\nHost: contract.test\r\nContent-Length: " + inner.length() + "\r\n\r\n" + inner;
		String response = exchange(smuggled, body);
		assertTrue(response.startsWith("HTTP/1.1 400 Bad Request\r\n"), response);
		assertEquals(1, response.split("HTTP/1.1 ", -1).length - 1, "exactly one response for the body-carrying request");
		assertFalse(smuggled.isOpen(), "the rejected request closes the connection");
	}

	@Test
	void ifNoneMatchReturnsNotModifiedOnMatchOnly() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		for (String validator : List.of("\"" + etag + "\"", etag, "W/\"" + etag + "\"", "\"" + "0".repeat(40) + "\", \"" + etag + "\"", "*")) {
			String response = exchange(channel, request("/head", "If-None-Match: " + validator));
			assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), validator + " -> " + response);
			assertEquals("", bodyOf(response));
		}
		String quoted = exchange(channel, request("/head", "If-None-Match: \"" + etag + "\""));
		assertTrue(quoted.contains("ETag: \"" + etag + "\"\r\n"), quoted);
		String mismatch = exchange(channel, request("/head", "If-None-Match: \"" + "0".repeat(40) + "\""));
		assertTrue(mismatch.startsWith("HTTP/1.1 200 OK\r\n"), mismatch);
		assertEquals(Files.readString(fixture.headPath(), StandardCharsets.UTF_8), bodyOf(mismatch));
	}

	@Test
	void rangesServeSlicesAndDegradeToFullBodies() throws Exception {
		Fixture fixture = fixture();
		byte[] headBytes = Files.readAllBytes(fixture.headPath());
		EmbeddedChannel channel = channel();
		String openEnded = exchange(channel, request("/head", "Range: bytes=7-"));
		assertTrue(openEnded.startsWith("HTTP/1.1 206 Partial Content\r\n"), openEnded);
		assertTrue(openEnded.contains("Content-Range: bytes 7-" + (headBytes.length - 1) + "/" + headBytes.length + "\r\n"), openEnded);
		assertTrue(openEnded.contains("Content-Length: " + (headBytes.length - 7) + "\r\n"), openEnded);
		assertEquals(new String(headBytes, 7, headBytes.length - 7, StandardCharsets.UTF_8), bodyOf(openEnded));
		String bounded = exchange(channel, request("/head", "Range: bytes=2-9"));
		assertTrue(bounded.startsWith("HTTP/1.1 206 Partial Content\r\n"), bounded);
		assertTrue(bounded.contains("Content-Range: bytes 2-9/" + headBytes.length + "\r\n"), bounded);
		assertEquals(new String(headBytes, 2, 8, StandardCharsets.UTF_8), bodyOf(bounded));
		String clamped = exchange(channel, request("/head", "Range: bytes=2-999999"));
		assertTrue(clamped.startsWith("HTTP/1.1 206 Partial Content\r\n"), clamped);
		assertTrue(clamped.contains("Content-Range: bytes 2-" + (headBytes.length - 1) + "/" + headBytes.length + "\r\n"), clamped);
		String unsatisfiable = exchange(channel, request("/head", "Range: bytes=" + headBytes.length + "-"));
		assertTrue(unsatisfiable.startsWith("HTTP/1.1 416 Range Not Satisfiable\r\n"), unsatisfiable);
		assertTrue(unsatisfiable.contains("Content-Range: bytes */" + headBytes.length + "\r\n"), unsatisfiable);
		assertEquals("", bodyOf(unsatisfiable));
		for (String malformed : List.of("bytes=abc-", "bytes=-5", "bytes=0-1,5-9", "bytes=9-2", "chunks=0-1")) {
			String full = exchange(channel, request("/head", "Range: " + malformed));
			assertTrue(full.startsWith("HTTP/1.1 200 OK\r\n"), malformed + " -> " + full);
			assertEquals(new String(headBytes, StandardCharsets.UTF_8), bodyOf(full));
		}
		assertTrue(channel.isOpen());
	}

	@Test
	void documentsCompressForZstdClientsAndDecodeToIdentity() throws Exception {
		Fixture fixture = fixture();
		byte[] headBytes = Files.readAllBytes(fixture.headPath());
		EmbeddedChannel channel = channel();
		byte[] response = exchangeBytes(channel, request("/head", "Accept-Encoding: zstd"));
		String head = headOf(response);
		byte[] body = deframe(response);
		assertTrue(head.startsWith("HTTP/1.1 200 OK\r\n"), head);
		assertTrue(head.contains("Content-Encoding: zstd\r\n"), head);
		assertTrue(head.contains("Vary: Accept-Encoding\r\n"), head);
		assertTrue(head.contains("Transfer-Encoding: chunked\r\n"), head);
		assertFalse(head.contains("Content-Length"), head);
		assertArrayEquals(headBytes, zstdDecode(body));
		byte[] listed = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip;q=1.0, identity;q=0.5, zstd"));
		assertTrue(headOf(listed).contains("Content-Encoding: zstd\r\n"), headOf(listed));
		byte[] gzipped = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip"));
		assertTrue(headOf(gzipped).contains("Content-Encoding: gzip\r\n"), headOf(gzipped));
		assertArrayEquals(headBytes, gunzip(deframe(gzipped)));
		byte[] both = exchangeBytes(channel, request("/head", "Accept-Encoding: gzip, zstd"));
		assertTrue(headOf(both).contains("Content-Encoding: zstd\r\n"), headOf(both));
		byte[] object = exchangeBytes(channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: zstd"));
		assertTrue(headOf(object).contains("Content-Encoding: zstd\r\n"), headOf(object));
		assertArrayEquals(fixture.objectContent().getBytes(StandardCharsets.UTF_8), zstdDecode(deframe(object)));
		byte[] ranged = exchangeBytes(channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: zstd", "Range: bytes=0-4"));
		assertTrue(headOf(ranged).startsWith("HTTP/1.1 206 Partial Content\r\n"), headOf(ranged));
		assertTrue(headOf(ranged).contains("Content-Encoding: zstd\r\n"), headOf(ranged));
		assertTrue(headOf(ranged).contains("Transfer-Encoding: chunked\r\n"), headOf(ranged));
		assertTrue(headOf(ranged).contains("Content-Range: bytes 0-4/" + fixture.objectContent().length() + "\r\n"), headOf(ranged));
		byte[] expectedRange = new byte[5];
		System.arraycopy(fixture.objectContent().getBytes(StandardCharsets.UTF_8), 0, expectedRange, 0, 5);
		assertArrayEquals(expectedRange, zstdDecode(deframe(ranged)));
		byte[] plain = exchangeBytes(channel, request("/objects/" + fixture.objectHash()));
		assertFalse(headOf(plain).contains("Content-Encoding"), headOf(plain));
		assertArrayEquals(fixture.objectContent().getBytes(StandardCharsets.UTF_8), bodyOf(plain));
		assertTrue(channel.isOpen());
	}

	@Test
	void aNotModifiedAnswerStaysBodylessAndPlainDocumentsStayIdentity() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/head", "If-None-Match: \"" + etag + "\"", "Accept-Encoding: zstd"));
		assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertEquals("", bodyOf(response));
		String plain = exchange(channel, request("/head"));
		assertTrue(plain.startsWith("HTTP/1.1 200 OK\r\n"), plain);
		assertFalse(plain.contains("Content-Encoding"), plain);
		assertFalse(plain.contains("Vary:"), plain);
	}

	@Test
	void keepAliveServesSequentialRequestsAndCloseIsAnnounced() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String first = exchange(channel, request("/head", "Connection: keep-alive"));
		assertTrue(first.startsWith("HTTP/1.1 200 OK\r\n"), first);
		String second = exchange(channel, request("/objects/" + fixture.objectHash()));
		assertTrue(second.startsWith("HTTP/1.1 200 OK\r\n"), second);
		assertEquals(fixture.objectContent(), bodyOf(second));
		assertTrue(channel.isOpen());
		String closing = exchange(channel, request("/head", "Connection: close"));
		assertTrue(closing.startsWith("HTTP/1.1 200 OK\r\n"), closing);
		assertTrue(closing.contains("Connection: close\r\n"), closing);
		assertFalse(channel.isOpen());
		EmbeddedChannel negotiated = channel();
		byte[] compressedClose = exchangeBytes(negotiated, request("/head", "Accept-Encoding: zstd", "Connection: close"));
		assertTrue(headOf(compressedClose).contains("Transfer-Encoding: chunked\r\n"), headOf(compressedClose));
		assertTrue(headOf(compressedClose).contains("Connection: close\r\n"), headOf(compressedClose));
		assertFalse(negotiated.isOpen(), "a close-announced body ends the connection");
	}

	@Test
	void malformedHeaderLinesMissingHostAndDuplicatesAreBadRequests() throws Exception {
		fixture();
		for (String bad : List.of("GET /head HTTP/1.1\r\nHost: contract.test\r\n X-Folded: continued\r\n\r\n", "GET /head HTTP/1.1\r\nHost : contract.test\r\n\r\n",
				"GET /head HTTP/1.1\r\nAccept: nothing\r\n\r\n", "GET /head HTTP/1.1\r\nHost: contract.test\r\nHost: contract.test\r\n\r\n")) {
			EmbeddedChannel channel = channel();
			assertTrue(exchange(channel, bad).startsWith("HTTP/1.1 400 Bad Request\r\n"), bad);
			assertFalse(channel.isOpen());
		}
		EmbeddedChannel http10NoHost = channel();
		assertTrue(exchange(http10NoHost, "GET /head HTTP/1.0\r\n\r\n").startsWith("HTTP/1.1 200 OK\r\n"));
		assertFalse(http10NoHost.isOpen());
	}

	@Test
	void http10GetsIdentityContentLengthWithoutTransferEncoding() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, "GET /head HTTP/1.0\r\nHost: contract.test\r\nAccept-Encoding: zstd\r\n\r\n");
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertTrue(response.contains("Content-Length: " + Files.size(fixture.headPath()) + "\r\n"), response);
		assertFalse(response.contains("Transfer-Encoding"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertEquals(Files.readString(fixture.headPath(), StandardCharsets.UTF_8), bodyOf(response));
		assertFalse(channel.isOpen());
	}

	@Test
	void aZeroQualityEncodingIsNotNegotiated() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/objects/" + fixture.objectHash(), "Accept-Encoding: gzip;q=0"));
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		assertFalse(response.contains("Content-Encoding"), response);
		assertTrue(response.contains("Content-Length: " + fixture.objectContent().length() + "\r\n"), response);
		assertEquals(fixture.objectContent(), bodyOf(response));
		assertTrue(channel.isOpen());
	}

	@Test
	void errorAndNotModifiedHeadsCarryTheRequiredFields() throws Exception {
		Fixture fixture = fixture();
		String etag = HashUtils.getHash(fixture.headPath());
		EmbeddedChannel channel = channel();
		String notAllowed = exchange(channel, "POST /head HTTP/1.1\r\nHost: contract.test\r\n\r\n");
		assertTrue(notAllowed.startsWith("HTTP/1.1 405 Method Not Allowed\r\n"), notAllowed);
		assertTrue(notAllowed.contains("Allow: GET\r\n"), notAllowed);
		assertTrue(notAllowed.contains("Date: "), notAllowed);
		String notModified = exchange(channel, request("/head", "If-None-Match: \"" + etag + "\""));
		assertTrue(notModified.startsWith("HTTP/1.1 304 Not Modified\r\n"), notModified);
		assertTrue(notModified.contains("Content-Length: " + Files.size(fixture.headPath()) + "\r\n"), notModified);
		assertEquals("", bodyOf(notModified));
	}

	@Test
	void notModifiedResponsesDoNotCountAsServedBytes() throws Exception {
		Fixture fixture = fixture();
		EmbeddedChannel channel = channel();
		String response = exchange(channel, request("/objects/" + fixture.objectHash(), "If-None-Match: \"" + fixture.objectHash() + "\""));
		assertTrue(response.startsWith("HTTP/1.1 304 Not Modified\r\n"), response);
		assertTrue(response.contains("Content-Length: " + fixture.objectContent().length() + "\r\n"), response);
		assertEquals("", bodyOf(response));
		ActivityTracker.Snapshot snapshot = server.activityTracker().snapshot(Map.of());
		assertEquals(1, snapshot.unchangedChecks());
		assertEquals(0, snapshot.totalBytes(), "a 304 sends no body, so it must not count as served bytes");
	}

	@Test
	void oversizedHeaderBlocksAndGarbageCloseTheConnection() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		channel.writeInbound(Unpooled.wrappedBuffer(("GET /head HTTP/1.1\r\nX-Pad: " + "a".repeat(9000) + "\r\n").getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		assertFalse(channel.isOpen());
		EmbeddedChannel garbage = channel();
		garbage.writeInbound(Unpooled.wrappedBuffer("NOT-HTTP AT ALL\r\n\r\n".getBytes(StandardCharsets.UTF_8)));
		garbage.runPendingTasks();
		assertFalse(garbage.isOpen());
	}

	private record AuthCase(String name, boolean validate, String header, boolean secretKnown, int status) {}

	@Test
	void bearerValidationIsOffByDefaultAndRejectsMissingMalformedAndUnknownSecrets() throws Exception {
		fixture();
		EmbeddedChannel open = channel();
		assertTrue(exchange(open, request("/head", "Authorization: Bearer not-a-secret")).startsWith("HTTP/1.1 200 OK\r\n"));
		assertTrue(open.isOpen());
		ServerConfigStore.current().validateSecrets = true;
		List<String> rejected = List.of(request("/head"), request("/head", "Authorization: Basic dXNlcjpwYXNz"), request("/head", "Authorization: Bearer "),
				request("/head", "Authorization: Bearer " + Secrets.generateSecret().secret()));
		for (String bad : rejected) {
			EmbeddedChannel channel = channel();
			String response = exchange(channel, bad);
			assertTrue(response.startsWith("HTTP/1.1 401 Unauthorized\r\n"), response);
			assertEquals("", bodyOf(response));
			assertFalse(channel.isOpen());
		}
		GameCallService previousGameCall = LoaderServices.gameCall();
		LoaderServices.installGameCall((address, id, playerName) -> true);
		var secret = Secrets.generateSecret();
		SecretsStore.saveHostSecret("test-player", secret, "Test Player");
		try {
			EmbeddedChannel channel = channel();
			assertTrue(exchange(channel, request("/head", "Authorization: Bearer " + secret.secret())).startsWith("HTTP/1.1 200 OK\r\n"));
			assertTrue(channel.isOpen());
		} finally {
			LoaderServices.installGameCall(previousGameCall);
		}
	}

	@Test
	void aPipelinedRequestWaitsForTheStreamingIdentityBodyToFinish() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("pipeline.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer pipelineServer = serverWithObject(hash, object, body.length);
		HoldableChannel channel = holdableChannel(pipelineServer, "/objects/" + hash);
		channel.writeInbound(Unpooled.wrappedBuffer(request("/journal").getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		assertEquals(1, channel.outboundMessages().size(), "a pipelined request must be held while a body streams");
		channel.resume();
		settle(channel);
		byte[] wire = drained(channel);
		String firstHead = headOf(wire);
		assertTrue(firstHead.startsWith("HTTP/1.1 200 OK\r\n"), firstHead);
		assertArrayEquals(body, Arrays.copyOfRange(wire, firstHead.length(), firstHead.length() + body.length));
		int secondHeadStart = firstHead.length() + body.length;
		String secondHead = new String(wire, secondHeadStart, Math.min(40, wire.length - secondHeadStart), StandardCharsets.US_ASCII);
		assertTrue(secondHead.startsWith("HTTP/1.1 404 Not Found\r\n"), secondHead);
		assertEquals(wire.length, secondHeadStart + headOf(Arrays.copyOfRange(wire, secondHeadStart, wire.length)).length());
	}

	@Test
	void twoThousandFortyEightPipelinedHeadsAreHeldWhileABodyStreams() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("held.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		HoldableChannel channel = holdableChannel(serverWithObject(hash, object, body.length), "/objects/" + hash);
		byte[] heads = request("/journal").repeat(NetUtils.PIPELINE_MAX_REQUESTS).getBytes(StandardCharsets.UTF_8);
		channel.writeInbound(Unpooled.wrappedBuffer(heads));
		channel.runPendingTasks();
		assertTrue(channel.isOpen(), "a deep pipeline of held heads must not close the connection");
		assertEquals(1, channel.outboundMessages().size(), "every held head waits behind the streaming body");
		channel.resume();
		settle(channel);
		byte[] wire = drained(channel);
		assertTrue(headOf(wire).startsWith("HTTP/1.1 200 OK\r\n"), headOf(wire));
		assertEquals(NetUtils.PIPELINE_MAX_REQUESTS, countOccurrences(wire, "HTTP/1.1 404 Not Found\r\n"), "every held head is answered once the body finishes");
		assertTrue(channel.isOpen(), "serving the held pipeline keeps the connection alive");
	}

	@Test
	void junkPastTheHeldCapWhileABodyStreamsClosesTheConnection() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("junk.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		HoldableChannel channel = holdableChannel(serverWithObject(hash, object, body.length), "/objects/" + hash);
		byte[] junk = new byte[512 * 1024 + 1];
		Arrays.fill(junk, (byte) 'a');
		channel.writeInbound(Unpooled.wrappedBuffer(junk));
		channel.runPendingTasks();
		assertFalse(channel.isOpen(), "junk past the held cap must close the connection");
	}

	@Test
	void aDroppedIdentityBodyCompletesItsTrackerSpan() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("drop.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer dropServer = serverWithObject(hash, object, body.length);
		HoldableChannel channel = holdableChannel(dropServer, "/objects/" + hash);
		assertEquals(1, dropServer.activityTracker().snapshot(Map.of()).inFlight().size(), "the identity body's span is the one in-flight row");
		channel.finishAndReleaseAll();
		assertTrue(dropServer.activityTracker().snapshot(Map.of()).inFlight().isEmpty(), "the dropped identity body must complete its span");
	}

	@Test
	void aDisconnectWhileOpeningTheObjectClosesTheOpenedFile() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("opening.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer openServer = serverWithObject(hash, object, body.length);
		AtomicReference<Runnable> open = new AtomicReference<>();
		HttpContractHandler handler = new HttpContractHandler(openServer, open::set, false);
		EmbeddedChannel channel = new EmbeddedChannel(handler);
		channels.add(channel);
		channel.writeInbound(Unpooled.wrappedBuffer(request("/objects/" + hash).getBytes(StandardCharsets.UTF_8)));
		assertNotNull(open.get(), "the object open is queued off the loop");
		channel.close();
		channel.runPendingTasks();
		open.get().run();
		channel.runPendingTasks();
		FileChannel file = openedFile(handler);
		assertNotNull(file, "the object open ran");
		assertFalse(file.isOpen(), "a disconnect during the open must close the opened file channel");
	}

	private static FileChannel openedFile(HttpContractHandler handler) throws ReflectiveOperationException {
		Field activeStream = HttpContractHandler.class.getDeclaredField("activeStream");
		activeStream.setAccessible(true);
		Object stream = activeStream.get(handler);
		if (stream == null) return null;
		Field file = stream.getClass().getDeclaredField("file");
		file.setAccessible(true);
		return (FileChannel) file.get(stream);
	}

	@Test
	void aStoppedDrainerIsClosedByTheStallFuse() throws Exception {
		byte[] body = new byte[NetUtils.WIRE_CHUNK_BYTES * 2 + 1024];
		Path object = tempDir.resolve("stall.bin");
		Files.write(object, body);
		ExecutorService readers = Executors.newFixedThreadPool(2);
		class SlowChannel extends EmbeddedChannel {
			SlowChannel(ChannelHandler handler) {
				super(handler);
			}

			@Override
			public boolean isWritable() {
				return outboundMessages().size() < 2;
			}
		}
		NettyServer stallServer = serverWithObject(HashUtils.sha1(body), object, body.length);
		SlowChannel channel = new SlowChannel(new HttpContractHandler(stallServer, readers, 1, 3, false));
		channels.add(channel);
		channel.writeInbound(Unpooled.wrappedBuffer(request("/objects/" + HashUtils.sha1(body)).getBytes(StandardCharsets.UTF_8)));
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (channel.outboundMessages().size() < 2 && System.nanoTime() < deadline) channel.runPendingTasks();
		assertTrue(channel.outboundMessages().size() >= 2, "the head and the first chunk must stream before the stall");
		long realDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (channel.isActive() && System.nanoTime() < realDeadline) {
			channel.runScheduledPendingTasks();
			channel.runPendingTasks();
			Thread.sleep(100);
		}
		assertFalse(channel.isActive(), "the stall fuse must close the connection");
		readers.shutdownNow();
	}

	@Test
	void theRequestHeadParseRejectsTheFieldRulesAndKeepsTheHonestHeads() {
		HttpContractHandler.RequestHead full = parse("GET /head HTTP/1.1\r\nhost: h\r\nif-none-match: \"a\"\r\nrange: bytes=1-2\r\nauthorization: Bearer s\r\naccept-encoding: zstd\r\n");
		assertEquals("GET", full.method());
		assertEquals("/head", full.target());
		assertTrue(full.http11() && full.keepAlive(), "keep-alive defaults on for HTTP/1.1");
		assertEquals("\"a\"", full.ifNoneMatch());
		assertEquals("bytes=1-2", full.range());
		assertEquals("Bearer s", full.authorization());
		assertEquals("zstd", full.acceptEncoding());
		HttpContractHandler.RequestHead http10 = parse("GET /head HTTP/1.0\r\n");
		assertFalse(http10.http11(), "HTTP/1.0 predates the Host requirement");
		assertFalse(http10.keepAlive(), "keep-alive defaults off for HTTP/1.0");
		HttpContractHandler.RequestHead closed = parse("GET /head HTTP/1.1\r\nHost: h\r\nConnection: close\r\n");
		assertTrue(closed.http11() && !closed.keepAlive(), "the close token turns keep-alive off");
		for (String rejected : List.of("GET /head HTTP/1.1\r\nHost: h\r\n continued\r\n", "GET /head HTTP/1.1\r\nHost : h\r\n", "GET /head HTTP/1.1\r\nHost: a\r\nHost: b\r\n",
				"GET /head HTTP/1.1\r\n"))
			assertNull(parse(rejected), rejected);
	}

	@Test
	void aProxyHeaderFeedsRealRemoteAddrAndPassesTheRestThrough() {
		EmbeddedChannel channel = new EmbeddedChannel(new ProxyProtocolHandler());
		String proxy = "PROXY TCP4 192.0.2.1 192.0.2.2 5555 25565\r\n";
		byte[] rest = "GET /head HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8);
		channel.writeInbound(Unpooled.wrappedBuffer(proxy.getBytes(StandardCharsets.UTF_8), rest));
		InetSocketAddress remote = (InetSocketAddress) channel.attr(NettyServer.REAL_REMOTE_ADDR).get();
		assertEquals("192.0.2.1", remote.getAddress().getHostAddress());
		assertEquals(5555, remote.getPort());
		assertNull(channel.pipeline().get(ProxyProtocolHandler.class));
		assertArrayEquals(rest, readBytes(channel));
		channel.finishAndReleaseAll();
		EmbeddedChannel plain = new EmbeddedChannel(new ProxyProtocolHandler());
		byte[] untouched = "PLAIN\r\n".getBytes(StandardCharsets.UTF_8);
		plain.writeInbound(Unpooled.wrappedBuffer(untouched));
		assertNull(plain.attr(NettyServer.REAL_REMOTE_ADDR).get());
		assertNull(plain.pipeline().get(ProxyProtocolHandler.class));
		assertArrayEquals(untouched, readBytes(plain));
		plain.finishAndReleaseAll();
	}

	@Test
	void aProxyHeaderSplitAcrossPacketsWaitsForTheRestBeforeFeedingRealRemoteAddr() {
		EmbeddedChannel channel = new EmbeddedChannel(new ProxyProtocolHandler());
		channel.writeInbound(Unpooled.copiedBuffer("PROXY TCP4 192.0.2.1 198.", StandardCharsets.US_ASCII));
		assertTrue(channel.isOpen(), "an incomplete PROXY header must not close the connection");
		channel.writeInbound(Unpooled.copiedBuffer("51.100.1 41000 25565\r\nhello", StandardCharsets.US_ASCII));
		ByteBuf payload = channel.readInbound();
		try {
			assertEquals("hello", payload.toString(StandardCharsets.US_ASCII));
		} finally {
			payload.release();
		}
		assertEquals(new InetSocketAddress("192.0.2.1", 41000), channel.attr(NettyServer.REAL_REMOTE_ADDR).get());
		channel.finishAndReleaseAll();
	}

	private record GateCase(boolean shared, boolean magic, boolean closed, boolean forwarded, boolean served) {}

	static List<GateCase> gateCases() {
		return List.of(new GateCase(false, true, false, false, true), new GateCase(true, true, false, false, true), new GateCase(false, false, true, false, false),
				new GateCase(true, false, false, true, false));
	}

	@Test
	void theMagicGateSwapsOrPassesTrafficByMode() throws Exception {
		for (GateCase gate : gateCases()) {
			fixture();
			server.startSharedTraffic();
			server.startReaders();
			CountingVanillaHandler vanilla = new CountingVanillaHandler();
			EmbeddedChannel channel = new EmbeddedChannel();
			channel.pipeline().addFirst("automodpack-magic-gate", new AmmhGateHandler(server, gate.shared()));
			if (gate.shared() && gate.magic()) channel.pipeline().addLast(vanilla);
			ByteBuf inbound = gate.magic() ? magicPacket("automodpack.example", request("/head")) : Unpooled.wrappedBuffer("GET /head HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
			channel.writeInbound(inbound);
			channel.runPendingTasks();
			if (gate.closed()) assertFalse(channel.isActive(), "non-magic dedicated traffic closes");
			if (gate.forwarded()) {
				assertTrue(channel.isActive());
				assertEquals("GET /head HTTP/1.1\r\n\r\n", new String(readBytes(channel), StandardCharsets.UTF_8));
				assertNull(channel.pipeline().get(HttpContractHandler.class));
			}
			if (gate.served()) {
				ByteBuf amok = channel.readOutbound();
				try {
					assertEquals(NetUtils.MAGIC_AMOK, amok.readInt());
				} finally {
					amok.release();
				}
				long responseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				String response = drain(channel);
				while (!response.startsWith("HTTP/1.1 200 OK\r\n") && System.nanoTime() < responseDeadline) {
					Thread.sleep(10);
					channel.runPendingTasks();
					response = drain(channel);
				}
				assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
				assertNull(channel.pipeline().get(AmmhGateHandler.class));
				assertNotNull(channel.pipeline().get(HttpContractHandler.class));
				assertEquals(0, vanilla.received.get());
			}
			channel.finishAndReleaseAll();
			server.stop();
			server = null;
		}
	}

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
		channel.writeInbound(Unpooled.copiedBuffer("GET /advertise HTTP/1.1\r\nHost: localhost\r\n\r\n", StandardCharsets.UTF_8));
		String response = drain(channel);
		assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
		var parsed = WireJsons.AdvertiseFields.fromJson(bodyOf(response));
		assertEquals(WireJsons.WIRE_CONTRACT_VERSION, parsed.v);
		assertNotNull(parsed.pack);
		assertEquals("testpk1", parsed.pack.id);
		assertEquals("Test Pack", parsed.pack.name);
		assertEquals("1.21.1", parsed.target.mc);
		channel.writeInbound(Unpooled.copiedBuffer("GET /head HTTP/1.1\r\nHost: localhost\r\n\r\n", StandardCharsets.UTF_8));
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
		core.files = Map.of("mods/core.jar", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("100", false, "a".repeat(40), null));
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields opt = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		opt.selection = GroupSelectionMode.OPTIONAL;
		opt.files = Map.of("mods/optional.jar", new ModpackJsons.CompleteModpackContentFields.GroupFileFields("900", false, "b".repeat(40), null));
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
		ConnectionJsons.ConnectionInfo fallback = AdvertiseFetcher.resolveAdvertisedConnection(origin, origin, "fp", new WireJsons.RouteFields(ModpackConnectionMode.HOLEPUNCH, null, null));
		assertEquals("play.example.com", fallback.endpoint.getHostString());
		assertEquals(25565, fallback.endpoint.getPort());
		assertEquals("fp", fallback.expectedFingerprint);
		ConnectionJsons.ConnectionInfo explicit = AdvertiseFetcher.resolveAdvertisedConnection(origin, origin, null, new WireJsons.RouteFields(ModpackConnectionMode.HTTP, "cdn.example.com", 8443));
		assertEquals("cdn.example.com", explicit.endpoint.getHostString());
		assertEquals(8443, explicit.endpoint.getPort());
		assertThrows(IllegalArgumentException.class,
				() -> AdvertiseFetcher.resolveAdvertisedConnection(origin, origin, null, new WireJsons.RouteFields(ModpackConnectionMode.HTTP, "cdn.example.com", 70000)));
		assertTrue(AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("1234.essential-sps", 25565)));
		assertTrue(AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("ABCD.ESSENTIAL-SPS", 25565)));
		assertFalse(AdvertiseFetcher.isEssentialRelayHost(InetSocketAddress.createUnresolved("play.example.com", 25565)));
	}

	@Test
	void theEndpointOwnerFollowsTheModeAndPortRatherThanTheConfigDefaults() {
		NettyServer resolver = new NettyServer();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		assertEquals(NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(), "HOLEPUNCH carries the route over the Minecraft connection itself");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.MAGIC;
		ServerConfigStore.current().bindPort = -1;
		assertEquals(NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(), "MAGIC on the Minecraft port is still this process's listener");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.HTTP;
		assertEquals(NettyServer.EndpointOwner.EXTERNAL, resolver.endpointOwner(), "bindPort defaults to -1, so HTTP with no port configured is the external shape");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().connectionMode = ModpackConnectionMode.HTTP;
		ServerConfigStore.current().bindPort = 40001;
		assertEquals(NettyServer.EndpointOwner.BUILT_IN, resolver.endpointOwner(), "a port of its own makes this process the listener");
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		ServerConfigStore.current().modpackHost = false;
		assertEquals(NettyServer.EndpointOwner.EXTERNAL, resolver.endpointOwner(), "an operator who turned hosting off only advertises");
	}

	@Test
	void storedObjectsResolveThroughCaseInsensitiveSha1Keys() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication first = publish(store, "first");
		server = hosted(store, first);
		String firstHash = hash(first);
		Path projection = tempDir.resolve("host-generations").resolve("current-projection.json");
		assertEquals(DataRootResolver.objectFile(store.objectRoot(), firstHash), server.getPath(firstHash.toUpperCase(Locale.ROOT)).orElseThrow());
		assertEquals(projection, server.getPath(GenerationHosting.HEAD_DOCUMENT_KEY).orElseThrow());
		assertEquals(tempDir.resolve("host-generations").resolve("journal.jsonl"), server.getPath(GenerationHosting.JOURNAL_KEY).orElseThrow());
		GenerationStore.Publication second = publish(store, "second");
		server.replacePaths(second.hostingPaths());
		assertEquals(DataRootResolver.objectFile(store.objectRoot(), hash(second)), server.getPath(hash(second)).orElseThrow());
		assertTrue(server.getPath(firstHash).isEmpty());
		assertTrue(Files.exists(projection));
	}

	@Test
	void rejectsInvalidKeysMissingObjectsAndDirectories() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication publication = publish(store, "content");
		server = hosted(store, publication);
		String valid = hash(publication);
		Path objects = store.objectRoot();
		assertTrue(server.getPath(" ").isEmpty());
		assertTrue(server.getPath(valid.substring(1)).isEmpty());
		assertTrue(server.getPath(valid + "0").isEmpty());
		assertTrue(server.getPath("g".repeat(40)).isEmpty());
		assertTrue(server.getPath("../" + valid).isEmpty());
		assertTrue(server.getPath(valid + "/child").isEmpty());
		assertTrue(server.getPath("a".repeat(40)).isEmpty());
		String orphanKey = "d".repeat(40);
		Files.writeString(objects.resolve(orphanKey), "orphan", StandardCharsets.UTF_8);
		assertTrue(server.getPath(orphanKey).isEmpty());
		String directoryKey = "c".repeat(40);
		Files.createDirectory(objects.resolve(directoryKey));
		assertTrue(server.getPath(directoryKey).isEmpty());
	}

	@Test
	void rejectsSymlinks() throws Exception {
		GenerationStore store = store();
		GenerationStore.Publication publication = publish(store, "content");
		server = hosted(store, publication);
		String valid = hash(publication);
		Path objects = store.objectRoot();
		String symlinkKey = "b".repeat(40);
		Path target = tempDir.resolve("symlink-target");
		Files.writeString(target, "not an object", StandardCharsets.UTF_8);
		try {
			Files.createSymbolicLink(objects.resolve(symlinkKey), target);
		} catch (IOException | UnsupportedOperationException | SecurityException e) {
			Assumptions.assumeTrue(false, "Symbolic links are unavailable: " + e);
		}
		assertTrue(server.getPath(symlinkKey).isEmpty());
		server.replacePaths(new GenerationHosting(Map.of(symlinkKey, objects.resolve(symlinkKey))));
		assertTrue(server.getPath(valid).isEmpty());
		assertTrue(server.getPath(symlinkKey).isEmpty());
	}

	@Test
	void ringStaysBoundedWhileCountersStayExact() {
		ActivityTracker tracker = new ActivityTracker();
		for (int i = 0; i < 300; i++) tracker.complete(span(tracker, "Steve", "head"), 200, 10);
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of());
		assertEquals(300, snapshot.totalRequests());
		assertEquals(3000, snapshot.totalBytes());
		assertEquals(256, snapshot.recent().size());
		assertEquals(1, snapshot.players().size());
		assertEquals(300, snapshot.players().get(0).requests());
	}

	@Test
	void unchangedChecksCountButNeverRingAndUnauthorizedSpansStampTheTime() {
		ActivityTracker tracker = new ActivityTracker();
		tracker.complete(span(tracker, "Steve", "head"), 304, 0);
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of());
		assertEquals(1, snapshot.totalRequests());
		assertEquals(1, snapshot.unchangedChecks());
		assertTrue(snapshot.recent().isEmpty());
		tracker.complete(span(tracker, null, null), 401, 0);
		snapshot = tracker.snapshot(Map.of());
		assertEquals(1, snapshot.unauthorized());
		assertTrue(snapshot.lastUnauthorizedMillis() > 0);
		assertNull(snapshot.recent().get(0).actor());
	}

	@Test
	void inFlightSpansShowProgressAndThenComplete() {
		ActivityTracker tracker = new ActivityTracker();
		ActivityTracker.Span span = span(tracker, "Alex", "a".repeat(40));
		tracker.progress(span, 1024);
		ActivityTracker.Snapshot during = tracker.snapshot(Map.of());
		assertEquals(1, during.inFlight().size());
		assertEquals(1024, during.inFlight().get(0).bytes());
		tracker.complete(span, 206, 4096);
		ActivityTracker.Snapshot after = tracker.snapshot(Map.of());
		assertTrue(after.inFlight().isEmpty());
		assertEquals(1, after.recent().size());
		assertEquals(4096, after.recent().get(0).bytes());
		assertEquals("Alex", after.recent().get(0).actor());
	}

	@Test
	void droppedSpansCompleteOnceAndResolveNamesAgainstTheGeneration() {
		ActivityTracker tracker = new ActivityTracker();
		String sha1 = "a".repeat(40);
		ActivityTracker.Span dropped = span(tracker, "Steve", sha1);
		tracker.progress(dropped, 2048);
		tracker.complete(dropped, ActivityTracker.STATUS_DROPPED, dropped.bytes());
		tracker.complete(dropped, 500, 10);
		ActivityTracker.Snapshot snapshot = tracker.snapshot(Map.of(sha1, "mods/create.jar"));
		assertEquals(1, snapshot.totalRequests());
		assertEquals(1, snapshot.recent().size());
		assertEquals(0, snapshot.recent().get(0).status());
		assertEquals(2048, snapshot.recent().get(0).bytes());
		assertEquals("mods/create.jar", snapshot.recent().get(0).displayName());
		assertEquals(1, snapshot.players().get(0).requests());
	}

	private ActivityTracker.Span span(ActivityTracker tracker, String actor, String routeKey) {
		ActivityTracker.Span span = tracker.start("10.0.0.1:40000");
		span.actor = actor;
		span.routeKey = routeKey;
		return span;
	}

	private EmbeddedChannel channel() {
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(server, Runnable::run, false));
		channels.add(channel);
		return channel;
	}

	private static String request(String target, String... headers) {
		StringBuilder request = new StringBuilder("GET ").append(target).append(" HTTP/1.1\r\nHost: contract.test\r\n");
		for (String header : headers) request.append(header).append("\r\n");
		return request.append("\r\n").toString();
	}

	private static HttpContractHandler.RequestHead parse(String request) {
		String[] lines = request.split("\r\n", -1);
		return HttpContractHandler.parseHead(lines, lines[0].split(" "));
	}

	private static byte[] exchangeBytes(EmbeddedChannel channel, String request) {
		channel.writeInbound(Unpooled.wrappedBuffer(request.getBytes(StandardCharsets.UTF_8)));
		settle(channel);
		return drained(channel);
	}

	private static byte[] drained(EmbeddedChannel channel) {
		ByteArrayOutputStream response = new ByteArrayOutputStream();
		Object message;
		while ((message = channel.readOutbound()) != null) {
			try {
				ByteBuf buffer = (ByteBuf) message;
				byte[] bytes = new byte[buffer.readableBytes()];
				buffer.readBytes(bytes);
				response.writeBytes(bytes);
			} finally {
				ReferenceCountUtil.release(message);
			}
		}
		return response.toByteArray();
	}

	private static String drain(EmbeddedChannel channel) {
		StringBuilder response = new StringBuilder();
		Object message;
		while ((message = channel.readOutbound()) != null) {
			try {
				response.append(((ByteBuf) message).toString(StandardCharsets.UTF_8));
			} finally {
				ReferenceCountUtil.release(message);
			}
		}
		return response.toString();
	}

	private static String exchange(EmbeddedChannel channel, String request) {
		channel.writeInbound(Unpooled.wrappedBuffer(request.getBytes(StandardCharsets.UTF_8)));
		settle(channel);
		return drain(channel);
	}

	private static void settle(EmbeddedChannel channel) {
		int previous = -1;
		while (true) {
			channel.runPendingTasks();
			int size = channel.outboundMessages().size();
			if (size == previous) return;
			previous = size;
		}
	}

	private static String headOf(byte[] response) {
		for (int i = 0; i < response.length - 3; i++) {
			if (response[i] == '\r' && response[i + 1] == '\n' && response[i + 2] == '\r' && response[i + 3] == '\n') return new String(response, 0, i + 4, StandardCharsets.UTF_8);
		}
		return new String(response, StandardCharsets.UTF_8);
	}

	private static byte[] bodyOf(byte[] response) {
		for (int i = 0; i < response.length - 3; i++) {
			if (response[i] == '\r' && response[i + 1] == '\n' && response[i + 2] == '\r' && response[i + 3] == '\n') return Arrays.copyOfRange(response, i + 4, response.length);
		}
		return new byte[0];
	}

	private static String bodyOf(String response) {
		int head = response.indexOf("\r\n\r\n");
		return head < 0 ? "" : response.substring(head + 4);
	}

	private static String statusOf(String response) {
		return response.substring(0, response.indexOf("\r\n"));
	}

	private static byte[] deframe(byte[] response) {
		int body = 0;
		for (int index = 0; index + 4 <= response.length; index++) {
			if (response[index] == '\r' && response[index + 1] == '\n' && response[index + 2] == '\r' && response[index + 3] == '\n') {
				body = index + 4;
				break;
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int offset = body;
		while (true) {
			int lineEnd = offset;
			while (response[lineEnd] != '\r') lineEnd++;
			int size = Integer.parseInt(new String(response, offset, lineEnd - offset, StandardCharsets.US_ASCII), 16);
			offset = lineEnd + 2;
			if (size == 0) return out.toByteArray();
			out.write(response, offset, size);
			offset += size + 2;
		}
	}

	private static byte[] gunzip(byte[] gzipped) throws IOException {
		try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(gzipped))) {
			return gzip.readAllBytes();
		}
	}

	private static byte[] zstdDecode(byte[] compressed) throws Exception {
		try (ZstdInputStream zstd = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
			return zstd.readAllBytes();
		}
	}

	private static int countOccurrences(byte[] wire, String needle) {
		int count = 0;
		for (int index = 0; index + needle.length() <= wire.length; index++) {
			if (wire[index] != needle.charAt(0)) continue;
			boolean matches = true;
			for (int offset = 1; offset < needle.length(); offset++) {
				if (wire[index + offset] != needle.charAt(offset)) {
					matches = false;
					break;
				}
			}
			if (matches) count++;
		}
		return count;
	}

	private static byte[] readBytes(EmbeddedChannel channel) {
		ByteBuf forwarded = channel.readInbound();
		try {
			byte[] actual = new byte[forwarded.readableBytes()];
			forwarded.readBytes(actual);
			return actual;
		} finally {
			forwarded.release();
		}
	}

	private static ByteBuf magicPacket(String hostname, String... tail) {
		byte[] hostnameBytes = hostname.getBytes(StandardCharsets.UTF_8);
		ByteBuf buffer = Unpooled.buffer(Integer.BYTES + Short.BYTES + hostnameBytes.length).writeInt(NetUtils.MAGIC_AMMH).writeShort(hostnameBytes.length).writeBytes(hostnameBytes);
		for (String part : tail) buffer.writeBytes(part.getBytes(StandardCharsets.UTF_8));
		return buffer;
	}

	private static final class CountingVanillaHandler extends ChannelDuplexHandler {
		private final AtomicInteger received = new AtomicInteger();

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			if (msg instanceof ByteBuf buffer) received.addAndGet(buffer.readableBytes());
			ReferenceCountUtil.release(msg);
		}
	}

	private static final class HoldableChannel extends EmbeddedChannel {
		private volatile boolean writable = true;

		HoldableChannel(ChannelHandler handler) {
			super(handler);
		}

		@Override
		public boolean isWritable() {
			return writable;
		}

		void resume() {
			writable = true;
			pipeline().fireChannelWritabilityChanged();
		}
	}

	private HoldableChannel holdableChannel(NettyServer server, String target) {
		HoldableChannel channel = new HoldableChannel(new HttpContractHandler(server, Runnable::run, false));
		channels.add(channel);
		channel.writable = false;
		channel.writeInbound(Unpooled.wrappedBuffer(request(target).getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		assertEquals(1, channel.outboundMessages().size(), "only the response head may be out while the drain is stalled");
		assertTrue(((ByteBuf) channel.outboundMessages().peek()).toString(StandardCharsets.UTF_8).startsWith("HTTP/1.1 200 OK\r\n"));
		return channel;
	}

	private NettyServer serverWithObject(String hash, Path object, long size) {
		NettyServer objectServer = new NettyServer() {
			@Override
			public Optional<GenerationHosting.HostedObject> hosted(String requestKey) {
				return requestKey.equals(hash) ? Optional.of(new GenerationHosting.HostedObject(object, size)) : Optional.empty();
			}
		};
		return objectServer;
	}

	private GenerationJsons.HeadDocumentFields head(String token, String modpackId, String name) {
		GenerationJsons.HeadDocumentFields head = new GenerationJsons.HeadDocumentFields();
		head.contentToken = token;
		head.policy = new ModpackJsons.CompleteModpackContentFields();
		head.policy.modpackId = modpackId;
		head.policy.modpackName = name;
		head.policy.mcVersion = "1.21.1";
		head.policy.loader = "fabric";
		head.policy.loaderVersion = "0.16.10";
		ModpackJsons.CompleteModpackContentFields.ModpackGroupFields core = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		core.selection = GroupSelectionMode.REQUIRED;
		core.files = Map.of();
		head.policy.groups = Map.of("core", core);
		return head;
	}

	private static GenerationHosting hosting(Path headFile, ModpackJsons.CompleteModpackContentFields policy, String contentToken) {
		GroupManifest manifest = GroupManifestValidator.validate(policy);
		return new GenerationHosting(Map.of(GenerationHosting.HEAD_DOCUMENT_KEY, headFile), new GenerationHosting.HostedCatalogue(manifest, contentToken));
	}

	private record Fixture(String objectHash, String objectContent, Path headPath, Path journalPath) {}

	private Fixture fixture() throws Exception {
		GenerationStore store = new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects"));
		byte[] bytes = "object-payload-that-compresses-well\n".repeat(512).getBytes(StandardCharsets.UTF_8);
		Path staging = tempDir.resolve("host-generations").resolve("staging");
		Files.createDirectories(staging);
		Path staged = Files.createTempFile(staging, "candidate-", ".staged");
		Files.write(staged, bytes);
		String hash = HashUtils.getHash(staged);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = "test";
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(bytes.length), false, hash, null));
		fields.groups = Map.of("main", group);
		ModpackCandidate candidate = new ModpackCandidate(GroupManifestValidator.validate(fields), new TreeMap<>(Map.of(hash, new StagedObject(hash, bytes.length, staged))), List.of());
		GenerationStore.Publication publication = store.publish(candidate, "", null);
		server = new NettyServer();
		server.replacePaths(publication.hostingPaths());
		return new Fixture(hash, new String(bytes, StandardCharsets.UTF_8), tempDir.resolve("host-generations").resolve("current-projection.json"), tempDir.resolve("host-generations").resolve("journal.jsonl"));
	}

	private GenerationStore store() {
		return new GenerationStore(tempDir.resolve("host-generations"), tempDir.resolve("objects"));
	}

	private NettyServer hosted(GenerationStore store, GenerationStore.Publication publication) {
		NettyServer hosted = new NettyServer();
		hosted.replacePaths(publication.hostingPaths());
		return hosted;
	}

	private GenerationStore.Publication publish(GenerationStore store, String description) throws Exception {
		try (ModpackCandidate candidate = candidate(store, description)) {
			return store.publish(candidate, "", null);
		}
	}

	private ModpackCandidate candidate(GenerationStore store, String description) throws Exception {
		byte[] bytes = ("object-" + description).getBytes(StandardCharsets.UTF_8);
		Path staging = tempDir.resolve("host-generations").resolve("staging");
		Files.createDirectories(staging);
		Path staged = Files.createTempFile(staging, "candidate-", ".staged");
		Files.write(staged, bytes);
		String hash = HashUtils.getHash(staged);
		ModpackJsons.CompleteModpackContentFields fields = new ModpackJsons.CompleteModpackContentFields();
		fields.modpackId = "abc1234";
		var group = new ModpackJsons.CompleteModpackContentFields.ModpackGroupFields();
		group.selection = GroupSelectionMode.OPTIONAL;
		group.description = description;
		group.files = Map.of("config/example.txt", new ModpackJsons.CompleteModpackContentFields.GroupFileFields(String.valueOf(bytes.length), false, hash, null));
		fields.groups = Map.of("main", group);
		return new ModpackCandidate(GroupManifestValidator.validate(fields), new TreeMap<>(Map.of(hash, new StagedObject(hash, bytes.length, staged))), List.of());
	}

	private static String hash(GenerationStore.Publication publication) {
		return publication.manifest().groups().get("main").files().values().iterator().next().sha1();
	}
}
