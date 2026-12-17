package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.protocol.NetUtils;

/** Write backpressure on pipelined responses: unread output stops parsing and socket reads at the high watermark. */
class HttpContractBackpressureTest extends HttpContractFixtures {
	@Test
	void pipelinedUnauthenticatedRequestsStopAtTheWriteHighWatermark() throws Exception {
		fixture();
		String request = request("/head.sig");
		int requests = 512;
		int responseBytes = exchangeBytes(channel(), request).length;

		BackpressureChannel channel = new BackpressureChannel(
				new HttpContractHandler(server, Runnable::run, false), NetUtils.WRITE_BUFFER_LOW_WATER,
				NetUtils.WRITE_BUFFER_HIGH_WATER);
		channels.add(channel);
		channel.writeInbound(Unpooled.copiedBuffer(request.repeat(requests), StandardCharsets.UTF_8));
		settle(channel);

		assertTrue(channel.isOpen(), "a paused pipeline must keep its lane open");
		assertTrue(
				channel.queuedBytes() <= NetUtils.WRITE_BUFFER_HIGH_WATER + responseBytes,
				"queued responses must stop near the high watermark, got " + channel.queuedBytes() + " bytes in "
						+ channel.outboundMessages().size() + " responses");
		assertTrue(
				channel.outboundMessages().size() < requests,
				"the pipeline must not be answered while the client is not reading");
		assertFalse(channel.config().isAutoRead(), "socket reads must pause while responses are backed up");

		int answered = 0;
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (answered < requests && System.nanoTime() < deadline) {
			answered += channel.drainOutbound();
			channel.runPendingTasks();
		}
		assertEquals(requests, answered, "draining resumes and answers every held request");
		assertTrue(channel.config().isAutoRead(), "socket reads resume once the drain clears the watermark");
		assertTrue(channel.isOpen(), "serving the resumed pipeline keeps the connection alive");
	}

	/**
	 * EmbeddedChannel drains writes straight into outboundMessages, so it never crosses the watermark on its own;
	 * this models the production writability and its change events over the queued bytes.
	 */
	private static final class BackpressureChannel extends EmbeddedChannel {
		private final long lowWater;
		private final long highWater;
		private long queuedBytes;
		private boolean writable = true;

		BackpressureChannel(ChannelHandler handler, int lowWater, int highWater) {
			super(handler);
			this.lowWater = lowWater;
			this.highWater = highWater;
			config().setWriteBufferWaterMark(new WriteBufferWaterMark(lowWater, highWater));
		}

		@Override
		public boolean isWritable() {
			return writable;
		}

		@Override
		protected void handleOutboundMessage(Object msg) {
			super.handleOutboundMessage(msg);
			if (msg instanceof ByteBuf buffer) queuedBytes += buffer.readableBytes();
			if (writable && queuedBytes >= highWater) {
				writable = false;
				pipeline().fireChannelWritabilityChanged();
			}
		}

		long queuedBytes() {
			return queuedBytes;
		}

		int drainOutbound() {
			int drained = 0;
			Object message;
			while ((message = readOutbound()) != null) {
				try {
					if (message instanceof ByteBuf buffer) queuedBytes -= buffer.readableBytes();
					drained++;
				} finally {
					ReferenceCountUtil.release(message);
				}
			}
			if (!writable && queuedBytes <= lowWater) {
				writable = true;
				pipeline().fireChannelWritabilityChanged();
			}
			return drained;
		}
	}
}
