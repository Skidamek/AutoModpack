package pl.skidam.automodpack_core.protocol.netty.handler;

import static pl.skidam.automodpack_core.protocol.NetUtils.HTTP_IDLE_REAP_SECONDS;
import static pl.skidam.automodpack_core.protocol.NetUtils.MAGIC_AMMH;
import static pl.skidam.automodpack_core.protocol.NetUtils.MAGIC_AMOK;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;

import pl.skidam.automodpack_core.protocol.netty.NettyServer;

/**
 * The pre-TLS AMMH gate for MAGIC hosting. On a dedicated socket any non-magic first read is closed; on the shared
 * Minecraft socket vanilla traffic passes untouched, while an AMMH match swaps the channel to TLS and the contract.
 */
public class AmmhGateHandler extends ByteToMessageDecoder {
	private static final Logger LOGGER = LogManager.getLogger(AmmhGateHandler.class);
	private static final byte[] MAGIC_AMMH_ARRAY = {(byte) (MAGIC_AMMH >>> 24), (byte) (MAGIC_AMMH >>> 16), (byte) (MAGIC_AMMH >>> 8), (byte) MAGIC_AMMH};

	private final NettyServer server;
	private final boolean sharedMinecraftSocket;

	public AmmhGateHandler(NettyServer server, boolean sharedMinecraftSocket) {
		this.server = server;
		this.sharedMinecraftSocket = sharedMinecraftSocket;
	}

	@Override
	protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
		int readable = in.readableBytes();
		int start = in.readerIndex();
		for (int i = 0; i < MAGIC_AMMH_ARRAY.length; i++) {
			if (readable <= i) return;
			if (in.getByte(start + i) != MAGIC_AMMH_ARRAY[i]) {
				onMismatch(ctx, in, out);
				return;
			}
		}
		// [4: Magic] [2: Len] [Len: Hostname]
		if (readable < 6) return;
		int len = in.getUnsignedShort(start + 4);
		int totalLen = 6 + len;
		if (readable < totalLen) return;
		byte[] bytes = new byte[len];
		in.getBytes(start + 6, bytes);
		String hostname = new String(bytes, StandardCharsets.UTF_8);

		in.skipBytes(totalLen);
		LOGGER.debug("AMMH Handshake: {}", hostname);
		ctx.writeAndFlush(ctx.alloc().buffer(4).writeInt(MAGIC_AMOK));
		// The post-magic bytes ride the decoder's output list, so they replay into the contract stack the removal installs.
		out.add(in.readRetainedSlice(in.readableBytes()));
		swapToContract(ctx);
	}

	@Override
	public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
		// A dedicated port's silent connection would otherwise hold a public FD forever; the shared socket owns its idle.
		if (!sharedMinecraftSocket && evt instanceof IdleStateEvent) {
			ctx.close();
			return;
		}
		super.userEventTriggered(ctx, evt);
	}

	private void onMismatch(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
		if (!sharedMinecraftSocket) {
			ctx.close();
			return;
		}
		out.add(in.readRetainedSlice(in.readableBytes()));
		ctx.pipeline().remove(this);
	}

	private void swapToContract(ChannelHandlerContext ctx) {
		ChannelPipeline pipeline = ctx.pipeline();
		if (sharedMinecraftSocket) {
			pipeline.toMap().forEach((name, handler) -> {
				if (handler != this) pipeline.remove(handler);
			});
			pipeline.addLast(IdleStateHandler.class.getSimpleName(), new IdleStateHandler(0, 0, HTTP_IDLE_REAP_SECONDS));
			pipeline.addLast("traffic-shaper", server.trafficHandler());
		}
		server.installContractHandlers(pipeline, false);
		pipeline.remove(this);
	}
}
