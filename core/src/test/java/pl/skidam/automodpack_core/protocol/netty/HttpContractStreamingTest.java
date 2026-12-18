package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.airlift.compress.zstd.ZstdCompressor;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.WireCodec;
import pl.skidam.automodpack_core.utils.HashUtils;

/** Streaming identity and zstd bodies, held pipelines and dropped clients. */
class HttpContractStreamingTest extends HttpContractFixtures {
	@Test
	void aPipelinedRequestWaitsForTheStreamingIdentityBodyToFinish() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 3];
		Path object = tempDir.resolve("pipeline.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer pipelineServer = serverWithObject(hash, object, body.length);
		HoldableChannel channel = holdableChannel(pipelineServer, "/objects/" + hash);
		assertFalse(channel.config().isAutoRead(), "socket reads pause while the streaming drain is held");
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
		String secondHead = new String(
				wire, secondHeadStart, Math.min(40, wire.length - secondHeadStart), StandardCharsets.US_ASCII);
		assertTrue(secondHead.startsWith("HTTP/1.1 404 Not Found\r\n"), secondHead);
		assertEquals(
				wire.length, secondHeadStart + headOf(Arrays.copyOfRange(wire, secondHeadStart, wire.length)).length());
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
		assertEquals(
				NetUtils.PIPELINE_MAX_REQUESTS, countOccurrences(wire, "HTTP/1.1 404 Not Found\r\n"),
				"every held head is answered once the body finishes");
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
		assertEquals(
				1, dropServer.activityTracker().snapshot(Map.of()).inFlight().size(),
				"the identity body's span is the one in-flight row");
		channel.finishAndReleaseAll();
		assertTrue(
				dropServer.activityTracker().snapshot(Map.of()).inFlight().isEmpty(),
				"the dropped identity body must complete its span");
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

	@Test
	void aWritabilityChangeBeforeTheStreamInstallsNeverStartsAReadOrReordersTheHead() throws Exception {
		byte[] body = "body-after-head".repeat(64).getBytes(StandardCharsets.UTF_8);
		Path object = tempDir.resolve("early-writability.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		NettyServer earlyServer = serverWithObject(hash, object, body.length);
		List<Runnable> diskReads = new ArrayList<>();
		HttpContractHandler handler = new HttpContractHandler(earlyServer, diskReads::add, false);
		EmbeddedChannel channel = new EmbeddedChannel(handler);
		channels.add(channel);
		channel.writeInbound(Unpooled.wrappedBuffer(request("/objects/" + hash).getBytes(StandardCharsets.UTF_8)));
		assertFalse(diskReads.isEmpty(), "the object open is queued off the loop");

		channel.pipeline().fireChannelWritabilityChanged();

		int idle = 0;
		while (idle < 2) {
			boolean progressed = false;
			if (!diskReads.isEmpty()) {
				// A read scheduled by an early pump can beat the open on a parallel read pool; run it first.
				diskReads.remove(diskReads.size() - 1).run();
				progressed = true;
			}
			int outbound = channel.outboundMessages().size();
			channel.runPendingTasks();
			if (channel.outboundMessages().size() != outbound) progressed = true;
			if (progressed) idle = 0;
			else idle++;
		}
		byte[] wire = drained(channel);
		String head = headOf(wire);
		assertTrue(head.startsWith("HTTP/1.1 200 OK\r\n"), head);
		assertArrayEquals(body, bodyOf(wire), "the body streams after the response head");
	}

	@Test
	void aRejectedObjectOpenCompletesTheSpanAndClosesTheLane() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 2];
		Path object = tempDir.resolve("rejected.bin");
		Files.write(object, body);
		NettyServer rejectedServer = serverWithObject(HashUtils.sha1(body), object, body.length);
		HttpContractHandler handler = new HttpContractHandler(rejectedServer, command -> {
			throw new RejectedExecutionException("read pool gone");
		}, false);
		EmbeddedChannel channel = new EmbeddedChannel(handler);
		channels.add(channel);
		channel.writeInbound(
				Unpooled.wrappedBuffer(request("/objects/" + HashUtils.sha1(body)).getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		ActivityTracker.Snapshot snapshot = rejectedServer.activityTracker().snapshot(Map.of());
		assertTrue(snapshot.inFlight().isEmpty(), "a rejected open must not leave the response span in flight");
		assertEquals(1, snapshot.totalRequests());
		assertFalse(channel.isActive(), "a response that cannot open a body closes its lane");
	}

	@Test
	void aSizeSwapFromAPublishCompletesOne404Span() throws Exception {
		byte[] body = new byte[NetUtils.STREAM_WRITE_BYTES * 2];
		Path object = tempDir.resolve("swapped.bin");
		Files.write(object, body);
		NettyServer swappedServer = serverWithObject(HashUtils.sha1(body), object, body.length + 1);
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(swappedServer, Runnable::run, false));
		channels.add(channel);
		channel.writeInbound(
				Unpooled.wrappedBuffer(request("/objects/" + HashUtils.sha1(body)).getBytes(StandardCharsets.UTF_8)));
		settle(channel);
		ActivityTracker.Snapshot snapshot = swappedServer.activityTracker().snapshot(Map.of());
		assertTrue(snapshot.inFlight().isEmpty(), "a generation swap must complete its span exactly once");
		assertEquals(1, snapshot.totalRequests());
		assertEquals(
				404, snapshot.recent().get(0).status(),
				"the swapped generation answers as missing so the client retries");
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
		channel.writeInbound(
				Unpooled.wrappedBuffer(request("/objects/" + HashUtils.sha1(body)).getBytes(StandardCharsets.UTF_8)));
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
	void aZstdTakeStreamsOneIndependentFramePerWrite() throws Exception {
		// Incompressible bytes in one client-sized take: the stream encoder held all of it back and sent one 4 MiB write.
		byte[] body = new byte[NetUtils.WIRE_CHUNK_BYTES];
		new Random(7).nextBytes(body);
		Path object = tempDir.resolve("zstd.bin");
		Files.write(object, body);
		String hash = HashUtils.sha1(body);
		EmbeddedChannel channel = new EmbeddedChannel(
				new HttpContractHandler(serverWithObject(hash, object, body.length), Runnable::run, false));
		channels.add(channel);
		String take = request("/objects/" + hash, "TE: zstd", "Connection: TE", "Range: bytes=0-" + (body.length - 1));
		channel.writeInbound(Unpooled.wrappedBuffer(take.getBytes(StandardCharsets.UTF_8)));
		settle(channel);

		ByteArrayOutputStream wire = new ByteArrayOutputStream();
		int bodyWrites = -1;
		// One slice's worst-case frame plus its chunk size line, CRLF and the final chunk.
		int writeBound = new ZstdCompressor().maxCompressedLength(NetUtils.STREAM_WRITE_BYTES) + 16;
		Object message;
		while ((message = channel.readOutbound()) != null) {
			ByteBuf write = (ByteBuf) message;
			try {
				if (bodyWrites >= 0) {
					assertTrue(
							write.readableBytes() <= writeBound,
							"a zstd write must carry one slice, got " + write.readableBytes() + " bytes");
				}
				bodyWrites++;
				byte[] bytes = new byte[write.readableBytes()];
				write.readBytes(bytes);
				wire.writeBytes(bytes);
			} finally {
				write.release();
			}
		}
		byte[] response = wire.toByteArray();
		assertTrue(headOf(response).startsWith("HTTP/1.1 206 Partial Content\r\n"), headOf(response));
		assertTrue(headOf(response).contains("Transfer-Encoding: zstd, chunked\r\n"), headOf(response));
		assertEquals(body.length / NetUtils.STREAM_WRITE_BYTES, bodyWrites, "one write per slice");
		try (InputStream decoded = WireCodec.ZSTD.unwrap(new ByteArrayInputStream(deframe(response)))) {
			assertArrayEquals(body, decoded.readAllBytes(), "the client decoder reads the frames back to back");
		}
	}
}
