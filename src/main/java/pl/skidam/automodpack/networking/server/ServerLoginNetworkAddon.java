package pl.skidam.automodpack.networking.server;

import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;
import io.netty.buffer.Unpooled;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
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


	private final ServerLoginPacketListenerImpl handler;
	private final Connection connection;
	private final MinecraftServer server;
	private final Collection<Future<?>> synchronizers = new ConcurrentLinkedQueue<>();
	private final Map<Integer, LoginChannel> channels = new ConcurrentHashMap<>();
	private final AtomicInteger processingCount = new AtomicInteger(0);
	private boolean firstTick = true;

	public ServerLoginNetworkAddon(ServerLoginPacketListenerImpl serverLoginNetworkHandler) {
		this.handler = serverLoginNetworkHandler;
		this.connection = ((ServerLoginNetworkHandlerAccessor) handler).getConnection();
		this.server = ((ServerLoginNetworkHandlerAccessor) handler).getServer();
	}

	// Returns true if we should move to another login stage
	public boolean queryTick() {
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
				Component reason = VersionedText.literal("[AutoModpack] The modpack login check failed on the server. Ask the administrator to check the server log.");
				this.connection.send(new ClientboundLoginDisconnectPacket(reason));
				this.connection.disconnect(reason);
			}

			return true;
		});

		return this.processingCount.get() == 0 && this.channels.isEmpty() && this.synchronizers.isEmpty();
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
		this.processingCount.incrementAndGet();
		try {
			/*? if <1.20.2 {*/
			/*return handle(packet.getTransactionId(), packet.getData());
			*//*?} else {*/
			return handle(packet.transactionId(), packet.payload() instanceof LoginResponsePayload response ? response.data() : null);
			/*?}*/
		} finally {
			this.processingCount.decrementAndGet();
		}
	}

	private boolean handle(int queryId, @Nullable FriendlyByteBuf originalBuf) {

		LoginChannel channel = this.channels.remove(queryId);

		if (channel == null) {
			// Not an AutoModpack packet.
			return false;
		}

		boolean understood = originalBuf != null;
		FriendlyByteBuf buf = understood ? new FriendlyByteBuf(originalBuf.slice()) : new FriendlyByteBuf(Unpooled.EMPTY_BUFFER);

		try {
			switch (channel) {
				case CONNECT -> ConnectS2CPacket.receive(this.server, this.handler, understood, buf, this);
				case HANDSHAKE -> ConnectS2CPacket.receiveLegacyHandshake(this.server, this.handler, understood, buf, this);
			}
		} catch (Throwable e) {
			LOGGER.error("Encountered exception while handling in channel \"{}\"", channel, e);
			throw e;
		}

		return true;
	}

	public void sendQuery(LoginChannel channel, FriendlyByteBuf buf) {
		Objects.requireNonNull(channel, "Channel cannot be null");
		Objects.requireNonNull(buf, "Payload cannot be null");

		ClientboundCustomQueryPacket packet = new ClientboundCustomQueryPacket(channel.queryId(), /*? if <1.20.2 {*/ /*channel.id(), buf *//*?} else {*/ new LoginRequestPayload(channel.id(), buf) /*?}*/);
		this.channels.put(channel.queryId(), channel);
		this.connection.send(packet);
	}
}
