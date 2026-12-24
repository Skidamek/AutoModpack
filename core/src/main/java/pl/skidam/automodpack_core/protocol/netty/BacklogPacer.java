package pl.skidam.automodpack_core.protocol.netty;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.util.AttributeKey;

/**
 * Backpressure for a channel that accepts every write at once and queues it out of Netty's sight, where an overfull
 * queue drops data. Once a window is written, the channel reports itself unwritable until that queue has drained.
 */
public final class BacklogPacer extends ChannelOutboundHandlerAdapter {
	/** Set on a channel that needs pacing: how many bytes its hidden queue holds. */
	public static final AttributeKey<LongSupplier> BACKLOG = AttributeKey.valueOf("AUTOMODPACK_BACKLOG");

	private static final Logger LOGGER = LogManager.getLogger(BacklogPacer.class);
	// PolyPlus queues 16 MiB for game traffic and lanes together, so a few lanes of one window and one
	// STREAM_WRITE_BYTES write each stay far below it and a player's packets wait behind little.
	static final long WINDOW_BYTES = 256 * 1024;
	// PolyPlus moves writes into that queue every 1 to 8 ms, so a check after this long sees the bytes just written.
	private static final long CHECK_MILLIS = 20;
	// Netty's traffic shapers use 1 to 3, and PolyPlus uses 1.
	private static final int WRITABILITY_INDEX = 4;

	private final LongSupplier backlog;
	private long written;
	private boolean paused;

	public BacklogPacer(LongSupplier backlog) {
		this.backlog = backlog;
	}

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
		if (msg instanceof ByteBuf bytes) written += bytes.readableBytes();
		ctx.write(msg, promise);
		if (paused || written < WINDOW_BYTES) return;
		paused = true;
		setWritable(ctx, false);
		scheduleCheck(ctx);
	}

	private void scheduleCheck(ChannelHandlerContext ctx) {
		ctx.executor().schedule(() -> check(ctx), CHECK_MILLIS, TimeUnit.MILLISECONDS);
	}

	private void check(ChannelHandlerContext ctx) {
		if (!ctx.channel().isOpen()) return;
		long queued;
		try {
			queued = backlog.getAsLong();
		} catch (RuntimeException e) {
			LOGGER.warn("Cannot read the link's send queue; closing the lane instead of overfilling it", e);
			ctx.close();
			return;
		}
		if (queued >= WINDOW_BYTES) {
			scheduleCheck(ctx);
			return;
		}
		written = 0;
		paused = false;
		setWritable(ctx, true);
	}

	private static void setWritable(ChannelHandlerContext ctx, boolean writable) {
		var buffer = ctx.channel().unsafe().outboundBuffer();
		if (buffer != null) buffer.setUserDefinedWritability(WRITABILITY_INDEX, writable);
	}
}
