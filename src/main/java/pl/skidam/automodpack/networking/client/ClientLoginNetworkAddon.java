package pl.skidam.automodpack.networking.client;

import java.util.concurrent.CompletableFuture;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.resources.Identifier;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.mixin.core.ClientLoginNetworkHandlerAccessor;
import pl.skidam.automodpack.networking.LoginChannel;
import pl.skidam.automodpack.networking.packet.ConnectC2SPacket;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.screen.ScreenManager;

/*? if >=1.20.2 {*/
import pl.skidam.automodpack.networking.content.LoginRequestPayload;
import pl.skidam.automodpack.networking.content.LoginResponsePayload;
/*?}*/


// credits to fabric api
public class ClientLoginNetworkAddon {
	private static final Logger LOGGER = LogManager.getLogger(ClientLoginNetworkAddon.class);

	private final ClientHandshakePacketListenerImpl handler;
	private final Minecraft client;

	public ClientLoginNetworkAddon(ClientHandshakePacketListenerImpl clientLoginNetworkHandler, Minecraft client) {
		this.handler = clientLoginNetworkHandler;
		this.client = client;
	}

	/**
	 * Handles an incoming query request during login.
	 *
	 * @param packet the packet to handle
	 * @return true if the packet was handled
	 */
	public boolean handlePacket(ClientboundCustomQueryPacket packet) {
		/*? if <1.20.2 {*/
		/*return handlePacket(packet.getTransactionId(), packet.getIdentifier(), packet.getData());
		*//*?} else {*/
		if (packet.payload() instanceof LoginRequestPayload query) return handlePacket(packet.transactionId(), query.id(), query.data());
		return false;
		/*?}*/
	}

	private boolean handlePacket(int queryId, Identifier channelName, FriendlyByteBuf payload) {
		LoginChannel channel = LoginChannel.byId(channelName);
		if (channel == null) return false;
		if (channel == LoginChannel.HANDSHAKE) {
			ConnectC2SPacket.declineLegacyHandshake(new FriendlyByteBuf(payload.slice()));
			return false;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(payload.slice());
		try {
			CompletableFuture<FriendlyByteBuf> future = ConnectC2SPacket.receive(this.client, (JoinListener) this.handler, buf);
			future.whenComplete((resultBuf, throwable) -> {
				if (throwable != null) LOGGER.error("Failed to handle login query in channel \"{}\"", channel, throwable);
				var connection = ((ClientLoginNetworkHandlerAccessor) this.handler).getConnection();
				JoinOutcome outcome = throwable != null || resultBuf == null || !resultBuf.isReadable() ? null
						: JoinOutcome.fromCode(resultBuf.getByte(resultBuf.readerIndex()));
				if (outcome == JoinOutcome.CONTINUE && !connection.isConnected()) {
					ScreenManager.completeWithoutRestart();
					return;
				}
				if (outcome == null || outcome.leavesJoinToServer()) ScreenImpl.resumeConnecting();
				if (!connection.isConnected()) return;
				sendResponse(queryId, channel, resultBuf == null || throwable != null ? new FriendlyByteBuf(Unpooled.buffer()) : resultBuf);
			});
		} catch (Throwable e) {
			LOGGER.error("Encountered exception while handling in channel with name \"{}\"", channel, e);
			sendResponse(queryId, channel, new FriendlyByteBuf(Unpooled.buffer()));
			throw e;
		}

		return true;
	}

	private void sendResponse(int queryId, LoginChannel channel, FriendlyByteBuf resultBuf) {
		ServerboundCustomQueryAnswerPacket packet = new ServerboundCustomQueryAnswerPacket(queryId, /*? if <1.20.2 {*/ /*resultBuf *//*?} else {*/ new LoginResponsePayload(channel.id(), resultBuf) /*?}*/);
		((ClientLoginNetworkHandlerAccessor) this.handler).getConnection().send(packet);
	}
}
