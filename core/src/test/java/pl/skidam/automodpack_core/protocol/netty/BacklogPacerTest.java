package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

class BacklogPacerTest {
	private static final int WINDOW = (int) BacklogPacer.WINDOW_BYTES;

	@Test
	void aFullWindowStaysUnwritableUntilTheHiddenQueueDrains() throws Exception {
		AtomicLong queued = new AtomicLong();
		EmbeddedChannel channel = new EmbeddedChannel(new BacklogPacer(queued::get));
		channel.writeOutbound(Unpooled.buffer(WINDOW - 1).writeZero(WINDOW - 1));
		assertTrue(channel.isWritable());
		queued.set(WINDOW);
		channel.writeOutbound(Unpooled.buffer(1).writeZero(1));
		assertFalse(channel.isWritable());
		Thread.sleep(60);
		channel.runPendingTasks();
		assertFalse(channel.isWritable(), "the queue is still full");
		queued.set(WINDOW - 1);
		Thread.sleep(60);
		channel.runPendingTasks();
		assertTrue(channel.isWritable());
		channel.finishAndReleaseAll();
	}

	@Test
	void aLaneWhoseQueueCannotBeReadIsClosed() throws Exception {
		EmbeddedChannel channel = new EmbeddedChannel(
				new BacklogPacer(() -> { throw new IllegalStateException("gone"); }));
		channel.writeOutbound(Unpooled.buffer(WINDOW).writeZero(WINDOW));
		Thread.sleep(60);
		channel.runPendingTasks();
		assertFalse(channel.isOpen());
		channel.finishAndReleaseAll();
	}
}
