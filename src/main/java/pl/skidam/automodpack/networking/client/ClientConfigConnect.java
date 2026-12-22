package pl.skidam.automodpack.networking.client;

/*? if >=1.20.2 {*/
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.packet.ConnectC2SPacket;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.screen.ScreenManager;

// No server judges this reply: it only tells the proxy the client joins, and a client that does not join leaves by itself.
public final class ClientConfigConnect {
	private static final Logger LOGGER = LogManager.getLogger(ClientConfigConnect.class);

	private ClientConfigConnect() {}

	public static void receive(JoinListener listener, Minecraft client, ConfigConnectPayload payload) {
		WireJsons.ConnectHeader header;
		try {
			header = WireJsons.ConnectHeader.read(new FriendlyByteBuf(payload.data().slice()).readUtf(Short.MAX_VALUE));
		} catch (Exception e) {
			header = null;
		}
		boolean required = header == null || header.required();
		String version = header == null ? null : header.version();
		ConnectC2SPacket.receive(client, listener, new FriendlyByteBuf(payload.data().slice()))
				.whenComplete((result, error) -> {
					if (error != null) LOGGER.error("Failed to handle the configuration-phase AutoModpack connect", error);
					JoinOutcome outcome = error != null || result == null || !result.isReadable() ? null
							: JoinOutcome.fromCode(result.getByte(result.readerIndex()));
					if (outcome == JoinOutcome.CONTINUE
							|| !required && (outcome == null || outcome == JoinOutcome.CONTRACT_MISMATCH)) {
						if (!listener.automodpack$connection().isConnected()) {
							ScreenManager.completeWithoutRestart();
							return;
						}
						ScreenImpl.resumeConnecting();
						FriendlyByteBuf reply = outcome == null ? new FriendlyByteBuf(Unpooled.buffer()) : result;
						// Straight to the connection: NeoForge's listener send refuses channels the server never negotiated.
						listener.automodpack$connection().send(new ServerboundCustomPayloadPacket(new ConfigConnectPayload(reply)));
						return;
					}
					// The requireAutoModpack and loader gates a server applies at login, here applied by the client itself.
					if (outcome == null) {
						ClientLoginDisconnect.disconnect(listener, VersionedText.literal("[AutoModpack] Your client could not check this server's modpack."));
					} else if (outcome == JoinOutcome.CONTRACT_MISMATCH) {
						ClientLoginDisconnect.disconnect(listener, VersionedText.literal("AutoModpack version mismatch. This server runs "
								+ (version == null ? "another version" : version) + ", so install that version of AutoModpack to join."));
					} else if (outcome == JoinOutcome.LOADER_MISMATCH) {
						ClientLoginDisconnect.disconnect(listener, VersionedText.literal("This server does not accept your mod loader."));
					}
				});
	}
}
/*?}*/
