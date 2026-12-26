package pl.skidam.automodpack.networking.server;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.mixin.core.ConnectionAccessor;
import pl.skidam.automodpack.mixin.core.ServerLoginNetworkHandlerAccessor;
import pl.skidam.automodpack.networking.LoginChannel;
import pl.skidam.automodpack.networking.packet.ConnectS2CPacket;

/*? if >=1.20.2 {*/
import pl.skidam.automodpack.networking.content.LoginRequestPayload;
import pl.skidam.automodpack.networking.content.LoginResponsePayload;
/*?}*/


// credits to fabric api
public class ServerLoginNetworkAddon {
	private static final Logger LOGGER = LogManager.getLogger(ServerLoginNetworkAddon.class);

	// Tripwire, not a UX limit: 10 minutes at 20 TPS is far past any real human reading an
	// offer/fingerprint/group prompt, but caps dead or malicious clients holding a login slot.
	private static final int QUERY_TIMEOUT_TICKS = 12_000;
	/** Vanilla's own login timeout, for the states before queries. */
	private static final int EARLY_TIMEOUT_TICKS = 600;

	private final ServerLoginPacketListenerImpl handler;
	private final Connection connection;
	private final MinecraftServer server;
	private final Collection<Future<?>> synchronizers = new ConcurrentLinkedQueue<>();
	private final Map<Integer, LoginChannel> channels = new ConcurrentHashMap<>();
	private boolean firstTick = true;
	private int earlyTicks;
	private int waitingTicks;
	private boolean timedOut;
	// Fail closed: once a failed check or the tripwire disconnects this login, no later tick may finalize it.
	private volatile boolean disconnected;

	public ServerLoginNetworkAddon(ServerLoginPacketListenerImpl serverLoginNetworkHandler) {
		this.handler = serverLoginNetworkHandler;
		this.connection = ((ServerLoginNetworkHandlerAccessor) handler).getConnection();
		this.server = ((ServerLoginNetworkHandlerAccessor) handler).getServer();
	}

	/** One tick before the player is authenticated, when vanilla would only count towards its timeout. */
	public void earlyTick() {
		if (this.disconnected || ++this.earlyTicks < EARLY_TIMEOUT_TICKS) return;
		LOGGER.info("Disconnecting {}: it took too long to log in", this.connection.getRemoteAddress());
		disconnect(VersionedText.translatable("multiplayer.disconnect.slow_login"));
	}

	// Returns true if we should move to another login stage
	public boolean queryTick() {
		// A disconnected login never advances, even after the failed future has left the queue below.
		if (this.disconnected) return false;

		// Don't send automodpack packets on singleplayer world connect.
		if (this.connection.isMemoryConnection()) return true;

		if (this.firstTick) {

			// Fire onReady event
			ConnectS2CPacket.sendOnReady(this.handler, this.server, this);

			this.firstTick = false;
		}

		this.synchronizers.removeIf(future -> {
			if (!future.isDone()) {
				return false;
			}

			try {
				future.get();
			} catch (Exception e) {
				// Fail closed: a failed synchronizer means the modpack check never produced its verdict,
				// so this login must not finalize without it.
				LOGGER.error("A login synchronizer failed; disconnecting instead of proceeding without its result", e);
				disconnect(VersionedText.literal("[AutoModpack] The modpack login check failed on the server. Ask the administrator to check the server log."));
			}

			return true;
		});

		if (this.disconnected) return false;

		// In this order: an answer queues its work before it leaves the channels.
		boolean waiting = !this.channels.isEmpty() || !this.synchronizers.isEmpty();
		if (!waiting) return true;

		if (!this.timedOut && ++this.waitingTicks >= QUERY_TIMEOUT_TICKS) {
			this.timedOut = true;
			LOGGER.warn("A client left AutoModpack login queries unanswered for {} ticks; disconnecting it to free the login slot", QUERY_TIMEOUT_TICKS);
			disconnect(VersionedText.translatable("multiplayer.disconnect.slow_login"));
		}

		return false;
	}

	/** The one disconnect path: the flag lands first so the same tick cannot fall through to the login finalizer. */
	public void disconnect(Component reason) {
		this.disconnected = true;
		this.connection.send(new ClientboundLoginDisconnectPacket(reason));
		this.connection.disconnect(reason);
	}

	public void waitFor(Future<?> future) {
		this.synchronizers.add(future);
	}

	/**
	 * Handles an incoming query response during login.
	 *
	 * @param packet the packet to handle
	 * @return true if the packet was handled
	 */
	public boolean handle(ServerboundCustomQueryAnswerPacket packet) {
		if (this.disconnected) return true;
		/*? if <1.20.2 {*/
		/*return handle(packet.getTransactionId(), packet.getData());
		*//*?} else {*/
		return handle(packet.transactionId(), packet.payload() instanceof LoginResponsePayload response ? response.data() : null);
		/*?}*/
	}

	private boolean handle(int queryId, @Nullable FriendlyByteBuf originalBuf) {

		LoginChannel channel = this.channels.get(queryId);

		if (channel == null) {
			// Not an AutoModpack packet.
			return false;
		}

		boolean understood = originalBuf != null;
		// Copy on the Netty IO thread: the packet releases its buffer when this handler returns, but the connect
		// response is decoded later on the server thread and must not touch freed pooled memory.
		FriendlyByteBuf buf;
		if (understood) {
			byte[] data = new byte[originalBuf.readableBytes()];
			originalBuf.readBytes(data);
			buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
		} else {
			buf = new FriendlyByteBuf(Unpooled.EMPTY_BUFFER);
		}

		try {
			switch (channel) {
				case CONNECT -> ConnectS2CPacket.receive(this.server, this.handler, understood, buf, this);
				case HANDSHAKE -> ConnectS2CPacket.receiveLegacyHandshake(this.server, this.handler, understood, buf, this);
			}
		} catch (Throwable e) {
			LOGGER.error("Encountered exception while handling in channel \"{}\"", channel, e);
			throw e;
		} finally {
			this.channels.remove(queryId);
		}

		return true;
	}

	public void sendQuery(LoginChannel channel, FriendlyByteBuf buf) {
		Objects.requireNonNull(channel, "Channel cannot be null");
		Objects.requireNonNull(buf, "Payload cannot be null");

		ClientboundCustomQueryPacket packet = new ClientboundCustomQueryPacket(channel.queryId(), /*? if <1.20.2 {*/ /*channel.id(), buf *//*?} else {*/ new LoginRequestPayload(channel.id(), buf) /*?}*/);
		this.channels.put(channel.queryId(), channel);
		// Not through the connection: Fabric API would hold the login until it sees an answer, and only we see ours.
		((ConnectionAccessor) this.connection).getChannel().writeAndFlush(packet).addListener(ChannelFutureListener.FIRE_EXCEPTION_ON_FAILURE);
	}
}
