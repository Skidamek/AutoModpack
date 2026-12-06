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
		boolean malformed = false;
		try {
			ByteBuf slice = in.slice(in.readerIndex(), in.readableBytes());
			if (decoder.writeInbound(slice.retain())) {
				message = decoder.readInbound();
				consumedBytes = slice.readerIndex();
			}
		} catch (Exception ignored) {
			malformed = true;
		} finally {
			decoder.finishAndReleaseAll();
		}
		if (malformed) {
			ctx.close();
			return;
		}
		if (message == null) return;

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
		int v2 = prefixMatch(in, V2_SIG);
		if (v2 == 2) return MatchResult.MATCHED;
		int v1 = prefixMatch(in, V1_SIG);
		if (v1 == 2) return MatchResult.MATCHED;
		return v1 == 1 || v2 == 1 ? MatchResult.PARTIAL : MatchResult.MISMATCH;
	}

	/** 2 when the whole signature matches, 1 when the readable bytes are its prefix, 0 when they diverge. */
	private static int prefixMatch(ByteBuf in, byte[] signature) {
		int start = in.readerIndex();
		int readable = in.readableBytes();
		int compared = Math.min(readable, signature.length);
		for (int i = 0; i < compared; i++) if (in.getByte(start + i) != signature[i]) return 0;
		return readable >= signature.length ? 2 : 1;
	}
}
