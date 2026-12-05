package pl.skidam.automodpack_core.protocol.netty.handler;

import java.net.InetSocketAddress;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyMessageDecoder;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.detectors.MatchResult;

/**
 * Consumes the optional PROXY protocol header on the dedicated listener and feeds the claimed source address into
 * {@link NettyServer#REAL_REMOTE_ADDR}; a first read that is not a PROXY header passes through untouched.
 */
public class ProxyProtocolHandler extends ByteToMessageDecoder {
	private static final Logger LOGGER = LogManager.getLogger(ProxyProtocolHandler.class);
	private static final byte[] V1_SIG = {'P', 'R', 'O', 'X', 'Y', ' '};
	private static final byte[] V2_SIG = {(byte) 0x0D, (byte) 0x0A, (byte) 0x0D, (byte) 0x0A, (byte) 0x00, (byte) 0x0D, (byte) 0x0A, (byte) 0x51, (byte) 0x55,
			(byte) 0x49, (byte) 0x54, (byte) 0x0A};

	@Override
	protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
		MatchResult result = check(in);
		if (result == MatchResult.PARTIAL) return;
		if (result == MatchResult.MISMATCH) {
			out.add(in.readRetainedSlice(in.readableBytes()));
			ctx.pipeline().remove(this);
			return;
		}

		EmbeddedChannel decoder = new EmbeddedChannel(new HAProxyMessageDecoder());
		HAProxyMessage message = null;
		int consumedBytes = 0;
		try {
			ByteBuf slice = in.slice(in.readerIndex(), in.readableBytes());
			if (decoder.writeInbound(slice.retain())) {
				message = decoder.readInbound();
				consumedBytes = slice.readerIndex();
			}
		} catch (Exception ignored) {
		} finally {
			decoder.finishAndReleaseAll();
		}
		if (message == null) {
			ctx.close();
			return;
		}

		try {
			in.skipBytes(consumedBytes);
			if (message.sourceAddress() != null) {
				InetSocketAddress remoteAddress = new InetSocketAddress(message.sourceAddress(), message.sourcePort());
				ctx.channel().attr(NettyServer.REAL_REMOTE_ADDR).set(remoteAddress);
				LOGGER.debug("PROXY: Remote address set to {}", remoteAddress);
			}
		} catch (Exception e) {
			LOGGER.error("Error processing HAProxy message", e);
		} finally {
			ReferenceCountUtil.release(message);
		}
		ctx.pipeline().remove(this);
	}

	private static MatchResult check(ByteBuf in) {
		int start = in.readerIndex();
		int readable = in.readableBytes();
		boolean v1Possible = true;
		boolean v2Possible = true;
		for (int i = 0; i < V2_SIG.length; i++) {
			if (readable <= i) break;
			if (in.getByte(start + i) != V2_SIG[i]) {
				v2Possible = false;
				break;
			}
			if (i == V2_SIG.length - 1) return MatchResult.MATCHED;
		}
		for (int i = 0; i < V1_SIG.length; i++) {
			if (readable <= i) break;
			if (in.getByte(start + i) != V1_SIG[i]) {
				v1Possible = false;
				break;
			}
			if (i == V1_SIG.length - 1) return MatchResult.MATCHED;
		}
		return !v1Possible && !v2Possible ? MatchResult.MISMATCH : MatchResult.PARTIAL;
	}
}
