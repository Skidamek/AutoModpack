package pl.skidam.automodpack_core.protocol;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFactory;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.net.AddressHelpers;
import pl.skidam.automodpack_core.utils.Threads;

/**
 * Lanes to a host the game reached through another mod's peer-to-peer link, which has no address a socket can dial.
 * Such a host is named {@code <id>.p2p-link}: a stable identity for trust, secrets and saved connections. While the
 * link is live, a loopback listener stands in for the host and carries every accepted socket over a link of its own.
 */
public final class PeerLinks {
	private static final Logger LOGGER = LogManager.getLogger(PeerLinks.class);
	private static final String HOST_SUFFIX = ".p2p-link";
	private static final int PORT = 25565;
	// Tripwire: a client never has more than PIPELINE_WINDOW_BYTES requested on a lane, and a link cannot be told to pause.
	private static final long MAX_PENDING_BYTES = 4 * NetUtils.PIPELINE_WINDOW_BYTES;

	/** How to reach one host: an unregistered client channel and the fresh address it dials. */
	public record Link(Supplier<? extends Channel> channel, Supplier<? extends SocketAddress> target) {}

	private static final class Loops {
		private static final NioEventLoopGroup GROUP = new NioEventLoopGroup(
				1, Threads.daemon("AutoModpack Peer Link #%d"));
	}

	private static String linkedHost;
	private static volatile Link link;
	private static Channel listener;

	private PeerLinks() {}

	/** The origin of the peer {@code id}, which must be a valid DNS label. */
	public static InetSocketAddress origin(String id) {
		return AddressHelpers.format(id + HOST_SUFFIX, PORT);
	}

	public static boolean isPeer(InetSocketAddress address) {
		return address != null && isPeerHost(address.getHostString());
	}

	public static boolean isPeerHost(String host) {
		return host != null && host.toLowerCase(Locale.ROOT).endsWith(HOST_SUFFIX);
	}

	/** Makes {@code origin} reachable until another peer replaces it or {@link #close()}. */
	public static synchronized void open(InetSocketAddress origin, Link newLink) {
		if (!origin.getHostString().equals(linkedHost)) close();
		linkedHost = origin.getHostString();
		link = newLink;
	}

	/** Stops new lanes; the ones already open run on. */
	public static synchronized void close() {
		linkedHost = null;
		link = null;
		if (listener != null) listener.close();
		listener = null;
	}

	/** The loopback address that stands in for {@code host}; blocks for the bind, so never call it on a channel's loop. */
	static synchronized InetSocketAddress transportAddress(String host) throws IOException {
		if (link == null || !host.equals(linkedHost)) {
			throw new IOException("Not connected to " + host + "; join the world again to reach it");
		}
		if (listener == null) listener = listen();
		return (InetSocketAddress) listener.localAddress();
	}

	private static Channel listen() throws IOException {
		ChannelFuture bound = new ServerBootstrap().group(Loops.GROUP)
				.channel(NioServerSocketChannel.class)
				.childOption(ChannelOption.AUTO_READ, false)
				.childHandler(new ChannelInitializer<Channel>() {
					@Override
					protected void initChannel(Channel local) {
						Link current = link;
						if (current == null) local.close();
						else dial(local, current);
					}
				})
				.bind(InetAddress.getLoopbackAddress(), 0)
				.awaitUninterruptibly();
		if (!bound.isSuccess()) throw new IOException("Could not open the peer link's local port", bound.cause());
		return bound.channel();
	}

	private static void dial(Channel local, Link link) {
		ChannelFuture dialed;
		try {
			dialed = new Bootstrap().group(local.eventLoop())
					.channelFactory((ChannelFactory<Channel>) link.channel()::get)
					.handler(new Relay(local))
					.connect(link.target().get());
		} catch (RuntimeException e) {
			LOGGER.warn("Could not dial the peer link", e);
			local.close();
			return;
		}
		local.pipeline().addLast(new Relay(dialed.channel()));
		dialed.addListener(future -> {
			if (future.isSuccess()) {
				local.config().setAutoRead(true);
				return;
			}
			LOGGER.warn("Could not open a lane over the peer link", future.cause());
			local.close();
		});
	}

	/** Hands everything its channel reads to the other side, whose loop it shares. */
	private static final class Relay extends ChannelInboundHandlerAdapter {
		private final Channel other;

		private Relay(Channel other) {
			this.other = other;
		}

		@Override
		public void channelRead(ChannelHandlerContext ctx, Object msg) {
			var pending = other.unsafe().outboundBuffer();
			if (pending == null) {
				ReferenceCountUtil.release(msg);
				ctx.close();
				return;
			}
			if (pending.totalPendingWriteBytes() > MAX_PENDING_BYTES) {
				LOGGER.warn("A peer link lane fell {} bytes behind; closing it", pending.totalPendingWriteBytes());
				ReferenceCountUtil.release(msg);
				ctx.close();
				return;
			}
			other.writeAndFlush(msg).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
		}

		@Override
		public void channelWritabilityChanged(ChannelHandlerContext ctx) {
			other.config().setAutoRead(ctx.channel().isWritable());
		}

		@Override
		public void channelInactive(ChannelHandlerContext ctx) {
			if (other.isActive()) {
				other.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
			} else {
				other.close();
			}
		}

		@Override
		public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
			LOGGER.debug("Peer link lane failed", cause);
			ctx.close();
		}
	}
}
