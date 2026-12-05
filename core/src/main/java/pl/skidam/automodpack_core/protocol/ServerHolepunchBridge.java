package pl.skidam.automodpack_core.protocol;

import static pl.skidam.automodpack_core.protocol.NetUtils.*;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.timeout.IdleStateHandler;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.mcholepunch.HolepunchConnection;
import pl.skidam.mcholepunch.server.netty.NettyChannelRegistry;

/** Bridges holepunch takeovers into the HTTP contract, wrapped in the transport-era camouflage handlers. */
public final class ServerHolepunchBridge {
	private static final Logger LOGGER = LogManager.getLogger(ServerHolepunchBridge.class);

	private static final Set<Channel> channels = ConcurrentHashMap.newKeySet();
	private static NettyChannelRegistry.Registration registration;

	private ServerHolepunchBridge() {}

	/** AutoModpack's 80-bit mcholepunch routing constant, isolating its login claims from other deployments. */
	public static byte[] markerConstant() {
		return NetUtils.holepunchMarkerConstant();
	}

	/** Registers the takeover application; when {@code advertiseOnly} is true, the game-port channel serves only GET /advertise. */
	public static synchronized boolean register(NettyServer server, boolean advertiseOnly) {
		if (!ServerConfigStore.current().modpackHost || registration != null) return false;
		if (!advertiseOnly && ServerConfigStore.current().connectionMode != ModpackConnectionMode.HOLEPUNCH) return false;
		registration = NettyChannelRegistry.register(maxPendingWriteBytes(), (channel, connection) -> install(server, channel, connection, advertiseOnly));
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

	private static void install(NettyServer server, Channel channel, HolepunchConnection connection, boolean advertiseOnly) throws Exception {
		SocketAddress remoteAddress = channel.remoteAddress();
		channels.add(channel);
		channel.closeFuture().addListener(future -> channels.remove(channel));
		ChannelPipeline pipeline = channel.pipeline();
		TlsRecordCamouflage.Pair camouflage = TlsRecordCamouflage.create(connection.transportSecret(), false);
		// Wire-side of TLS: inbound records decamouflage before decrypt, outbound camouflage after encrypt.
		pipeline.addLast("holepunch-camouflage-encoder", new CamouflageEncoder(connection, camouflage.outbound()));
		pipeline.addLast("holepunch-camouflage-decoder", new CamouflageDecoder(connection, camouflage.inbound()));
		pipeline.addLast(IdleStateHandler.class.getSimpleName(), new IdleStateHandler(0, 0, HTTP_IDLE_REAP_SECONDS));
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

	static final class CamouflageDecoder extends ByteToMessageDecoder {
		private final HolepunchConnection connection;
		private final TlsRecordCamouflage inbound;

		CamouflageDecoder(HolepunchConnection connection, TlsRecordCamouflage inbound) {
			this.connection = connection;
			this.inbound = inbound;
		}

		@Override
		protected void decode(ChannelHandlerContext context, ByteBuf input, List<Object> output) throws IOException {
			if (!connection.isRaw()) {
				output.add(input.readRetainedSlice(input.readableBytes()));
				return;
			}
			ByteBuf decoded = context.alloc().ioBuffer(input.readableBytes() + inbound.pendingHeaderBytes());
			ByteBuffer view = decoded.nioBuffer(0, decoded.capacity());
			try {
				inbound.decode(readableView(input), view);
			} catch (IOException exception) {
				// The pipeline error path cannot release this method's local, so release it before throwing.
				decoded.release();
				throw exception;
			}
			if (view.position() == 0) {
				decoded.release();
				return;
			}
			decoded.writerIndex(view.position());
			output.add(decoded);
		}
	}

	static final class CamouflageEncoder extends MessageToMessageEncoder<ByteBuf> {
		private final HolepunchConnection connection;
		private final TlsRecordCamouflage outbound;

		CamouflageEncoder(HolepunchConnection connection, TlsRecordCamouflage outbound) {
			this.connection = connection;
			this.outbound = outbound;
		}

		@Override
		protected void encode(ChannelHandlerContext context, ByteBuf message, List<Object> output) throws IOException {
			if (!connection.isRaw()) {
				output.add(message.retain());
				return;
			}
			ByteBuf encoded = context.alloc().ioBuffer(message.readableBytes() + outbound.pendingHeaderBytes());
			ByteBuffer view = encoded.nioBuffer(0, encoded.capacity());
			try {
				outbound.encode(readableView(message), view);
			} catch (IOException exception) {
				encoded.release();
				throw exception;
			}
			if (view.position() == 0) {
				encoded.release();
				return;
			}
			encoded.writerIndex(view.position());
			output.add(encoded);
		}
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

	/** One 512 KiB stream write plus a record's framing expansion fits inside this 4 MiB tripwire. */
	private static long maxPendingWriteBytes() {
		return WIRE_CHUNK_BYTES + (long) TlsRecordCamouflage.MAX_RECORD_LENGTH;
	}
}
