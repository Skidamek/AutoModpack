package pl.skidam.automodpack_core.protocol.netty;

import static pl.skidam.automodpack_core.protocol.NetUtils.*;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.MessageToMessageCodec;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateHandler;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.TlsRecordCamouflage;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.Marker;
import pl.skidam.mcholepunch.server.netty.NettyChannelRegistry;

/** Bridges holepunch takeovers into the HTTP contract, wrapped in the transport-era camouflage handlers. */
public final class ServerHolepunchBridge {
	private static final Logger LOGGER = LogManager.getLogger(ServerHolepunchBridge.class);

	private static final Set<Channel> channels = ConcurrentHashMap.newKeySet();
	private static NettyChannelRegistry.Registration registration;

	private ServerHolepunchBridge() {}

	/** AutoModpack's mcholepunch marker, isolating its login claims from other deployments. */
	public static Marker marker() {
		return NetUtils.HOLEPUNCH_MARKER;
	}

	/**
	 * The RSA key claimed logins negotiate with on servers that have none of their own: Minecraft 26.4 replaced the
	 * RSA login, while the holepunch wire keeps it. 1024 bits mirrors the last vanilla server key.
	 */
	public static KeyPair loginKeyPair() {
		return LoginKey.PAIR;
	}

	private static final class LoginKey {
		private static final KeyPair PAIR = generate();

		private static KeyPair generate() {
			try {
				KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
				generator.initialize(1024);
				return generator.generateKeyPair();
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException("RSA is unavailable for holepunch logins", e);
			}
		}
	}

	/** Registers the takeover application; when {@code advertiseOnly} is true, the game-port channel serves only the unauthenticated advertisement and signature routes. */
	public static synchronized boolean register(NettyServer server, boolean advertiseOnly) {
		if (!ServerConfigStore.current().modpackHost || registration != null) return false;
		if (!advertiseOnly && ServerConfigStore.current().connectionMode != ModpackConnectionMode.HOLEPUNCH) {
			return false;
		}
		// One 512 KiB stream write plus a record's framing expansion fits inside this 4 MiB tripwire.
		registration = NettyChannelRegistry.register(
				WIRE_CHUNK_BYTES + (long) TlsRecordCamouflage.MAX_RECORD_LENGTH,
				(channel, connection) -> install(server, channel, connection, advertiseOnly));
		return true;
	}

	public static synchronized boolean isRegistered() {
		return registration != null;
	}

	public static synchronized void close() {
		if (registration != null) {
			registration.close();
			registration = null;
		}
		channels.forEach(Channel::close);
		channels.clear();
	}

	private static void install(
			NettyServer server,
			Channel channel,
			HolepunchConnection connection,
			boolean advertiseOnly) throws Exception {
		SocketAddress remoteAddress = channel.remoteAddress();
		channels.add(channel);
		channel.closeFuture().addListener(future -> channels.remove(channel));
		ChannelPipeline pipeline = channel.pipeline();
		LongSupplier backlog = channel.attr(BacklogPacer.BACKLOG).get();
		if (backlog != null) pipeline.addFirst("backlog-pacer", new BacklogPacer(backlog));
		TlsRecordCamouflage.Pair camouflage = TlsRecordCamouflage.create(connection.transportSecret(), false);
		// Wire-side of TLS: inbound records decamouflage before decrypt, outbound camouflage after encrypt.
		pipeline.addLast("holepunch-camouflage", new CamouflageHandler(connection, camouflage));
		pipeline.addLast(
				IdleStateHandler.class.getSimpleName(),
				new IdleStateHandler(0, 0, NetworkTimings.HTTP_IDLE_REAP_SECONDS));
		pipeline.addLast("traffic-shaper", server.trafficHandler());
		server.installContractHandlers(pipeline, advertiseOnly);
		SslHandler sslHandler = pipeline.get(SslHandler.class);
		if (sslHandler != null) {
			sslHandler.handshakeFuture().addListener(future -> {
				if (future.isSuccess()) {
					connection.commitTransportUpgrade().exceptionally(error -> {
						LOGGER.debug("TLS record camouflage setup failed via holepunch: {}", remoteAddress, error);
						channel.close();
						return null;
					});
				} else {
					LOGGER.debug("TLS handshake failed via holepunch: {}", remoteAddress, future.cause());
				}
			});
		}
		LOGGER.debug("AutoModpack connection handed over: {}", remoteAddress);
	}

	public static final class CamouflageHandler extends MessageToMessageCodec<ByteBuf, ByteBuf> {
		private final HolepunchConnection connection;
		private final TlsRecordCamouflage.Pair camouflage;

		public CamouflageHandler(HolepunchConnection connection, TlsRecordCamouflage.Pair camouflage) {
			this.connection = connection;
			this.camouflage = camouflage;
		}

		@Override
		protected void decode(ChannelHandlerContext context, ByteBuf input, List<Object> output) throws IOException {
			ByteBuf decoded = transform(context, input, connection, camouflage.inbound(), false);
			if (decoded != null) output.add(decoded);
		}

		@Override
		protected void encode(ChannelHandlerContext context, ByteBuf message, List<Object> output) throws IOException {
			ByteBuf encoded = transform(context, message, connection, camouflage.outbound(), true);
			if (encoded != null) output.add(encoded);
		}
	}

	/** Passes the transport era through untouched and masks the TLS record headers of the raw era. */
	private static ByteBuf transform(
			ChannelHandlerContext context,
			ByteBuf message,
			HolepunchConnection connection,
			TlsRecordCamouflage codec,
			boolean encode) throws IOException {
		if (!connection.isRaw()) return encode ? message.retain() : message.readRetainedSlice(message.readableBytes());
		ByteBuf out = context.alloc().ioBuffer(message.readableBytes() + codec.pendingHeaderBytes());
		ByteBuffer view = out.nioBuffer(0, out.capacity());
		try {
			if (encode) codec.transform(readableView(message), view, true);
			else codec.transform(readableView(message), view, false);
		} catch (IOException exception) {
			// The pipeline error path cannot release this method's local, so release it before throwing.
			out.release();
			throw exception;
		}
		if (view.position() == 0) {
			out.release();
			return null;
		}
		out.writerIndex(view.position());
		return out;
	}

	private static ByteBuffer readableView(ByteBuf buffer) {
		if (buffer.nioBufferCount() == 1) {
			ByteBuffer view = buffer.nioBuffer();
			buffer.skipBytes(buffer.readableBytes());
			return view;
		}
		byte[] bytes = new byte[buffer.readableBytes()];
		buffer.readBytes(bytes);
		return ByteBuffer.wrap(bytes);
	}
}
