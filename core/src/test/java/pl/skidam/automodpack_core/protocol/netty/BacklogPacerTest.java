package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;

class BacklogPacerTest {
	private static final int SHARE = (int) SharedBacklog.MIN_WINDOW_BYTES;

	@Test
	void aLargeWriteLeavesInSharesInOrderAndCompletesWithItsLastByte() throws Exception {
		AtomicLong queued = new AtomicLong();
		EmbeddedChannel channel = new EmbeddedChannel(new BacklogPacer(new SharedBacklog(queued::get)));
		byte[] body = new byte[SHARE + 100];
		for (int i = 0; i < body.length; i++) body[i] = (byte) (i * 31);
		ChannelFuture large = channel.writeAndFlush(Unpooled.copiedBuffer(body));
		ChannelFuture next = channel.writeAndFlush(Unpooled.copiedBuffer(new byte[]{42}));
		ByteBuf received = Unpooled.buffer();
		drain(channel, received);
		assertEquals(SHARE, received.readableBytes());
		assertFalse(channel.isWritable());
		assertFalse(large.isDone());

		queued.set(SharedBacklog.MAX_WINDOW_BYTES);
		runLater(channel);
		drain(channel, received);
		assertEquals(SHARE, received.readableBytes(), "the queue is still full");

		queued.set(0);
		runLater(channel);
		drain(channel, received);
		assertTrue(channel.isWritable());
		assertTrue(large.isSuccess() && next.isSuccess());
		assertEquals(
				Unpooled.wrappedBuffer(Unpooled.wrappedBuffer(body), Unpooled.wrappedBuffer(new byte[]{42})), received);
		channel.finishAndReleaseAll();
	}

	@Test
	void smallWritesPassAtOnce() {
		EmbeddedChannel channel = new EmbeddedChannel(new BacklogPacer(new SharedBacklog(() -> 0)));
		for (int i = 0; i < 10; i++) assertTrue(channel.writeAndFlush(Unpooled.buffer(100).writeZero(100)).isSuccess());
		assertTrue(channel.isWritable());
		channel.finishAndReleaseAll();
	}

	@Test
	void closingALaneFailsAndReleasesWhatStillWaits() {
		EmbeddedChannel channel = new EmbeddedChannel(new BacklogPacer(new SharedBacklog(() -> 0)));
		ByteBuf body = Unpooled.buffer(SHARE * 2).writeZero(SHARE * 2);
		ChannelFuture write = channel.writeAndFlush(body);
		channel.close();
		channel.runPendingTasks();
		assertNotNull(write.cause());
		channel.releaseOutbound();
		assertEquals(0, body.refCnt());
	}

	@Test
	void aLaneWhoseQueueCannotBeReadIsClosed() {
		EmbeddedChannel channel = new EmbeddedChannel(new BacklogPacer(new SharedBacklog(() -> {
			throw new IllegalStateException("gone");
		})));
		channel.writeAndFlush(Unpooled.buffer(1).writeZero(1));
		channel.runPendingTasks();
		assertFalse(channel.isOpen());
		channel.finishAndReleaseAll();
	}

	private static void runLater(EmbeddedChannel channel) throws InterruptedException {
		Thread.sleep(60);
		channel.runPendingTasks();
	}

	private static void drain(EmbeddedChannel channel, ByteBuf into) {
		for (ByteBuf out; (out = channel.readOutbound()) != null; out.release()) into.writeBytes(out);
	}
}
