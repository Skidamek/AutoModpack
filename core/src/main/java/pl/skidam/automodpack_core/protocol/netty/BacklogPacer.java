package pl.skidam.automodpack_core.protocol.netty;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;

/**
 * Backpressure for a channel that accepts every write at once and queues it out of Netty's sight, together with game
 * traffic. Bytes past the lane's share wait here, with the channel unwritable, and leave in the shares {@link SharedBacklog} grants.
 */
public final class BacklogPacer extends ChannelOutboundHandlerAdapter {
	/** Set on a channel that needs pacing: the hidden queue it shares with others. */
	public static final AttributeKey<SharedBacklog> BACKLOG = AttributeKey.valueOf("AUTOMODPACK_BACKLOG");

	private static final Logger LOGGER = LogManager.getLogger(BacklogPacer.class);
	// Netty's traffic shapers use 1 to 3, and PolyPlus uses 1.
	private static final int WRITABILITY_INDEX = 4;

	private record Pending(Object message, ChannelPromise promise) {}

	private final SharedBacklog backlog;
	private final ArrayDeque<Pending> pending = new ArrayDeque<>();
	private long lastSample;
	private long taken;
	private boolean waiting;

	public BacklogPacer(SharedBacklog backlog) {
		this.backlog = backlog;
	}

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
		pending.add(new Pending(msg, promise));
		if (waiting) return;
		waiting = true;
		backlog.laneWaits();
		release(ctx);
		if (waiting) setWritable(ctx, false);
	}

	private void release(ChannelHandlerContext ctx) {
		if (!waiting) return;
		long sample;
		try {
			sample = backlog.sample();
		} catch (RuntimeException e) {
			LOGGER.warn("Cannot read the link's send queue; closing the lane instead of overfilling it", e);
			ctx.close();
			return;
		}
		if (sample != lastSample) {
			lastSample = sample;
			taken = 0;
		}
		writeShare(ctx);
		if (pending.isEmpty()) {
			stopWaiting();
			setWritable(ctx, true);
		} else {
			ctx.executor().schedule(() -> release(ctx), SharedBacklog.SAMPLE_NANOS, TimeUnit.NANOSECONDS);
		}
	}

	private void writeShare(ChannelHandlerContext ctx) {
		long wanted = 0;
		for (Pending next : pending) wanted += size(next.message());
		long share = backlog.take(wanted, taken);
		taken += share;
		while (!pending.isEmpty()) {
			Pending next = pending.peek();
			int size = size(next.message());
			if (size > share) {
				if (share > 0) ctx.write(((ByteBuf) next.message()).readRetainedSlice((int) share));
				break;
			}
			share -= size;
			pending.remove();
			ctx.write(next.message(), next.promise());
		}
		ctx.flush();
	}

	private static int size(Object message) {
		return message instanceof ByteBuf bytes ? bytes.readableBytes() : 0;
	}

	@Override
	public void handlerRemoved(ChannelHandlerContext ctx) {
		if (waiting) stopWaiting();
		for (Pending next; (next = pending.poll()) != null;) {
			ReferenceCountUtil.release(next.message());
			next.promise().tryFailure(new ClosedChannelException());
		}
	}

	private void stopWaiting() {
		waiting = false;
		backlog.laneDone();
	}

	private static void setWritable(ChannelHandlerContext ctx, boolean writable) {
		var buffer = ctx.channel().unsafe().outboundBuffer();
		if (buffer != null) buffer.setUserDefinedWritability(WRITABILITY_INDEX, writable);
	}
}
