package pl.skidam.automodpack.networking.client;

import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.mixin.core.ClientLoginNetworkHandlerAccessor;
import pl.skidam.automodpack_core.screen.ScreenManager;

public final class ClientLoginDisconnect {
	private ClientLoginDisconnect() {}

	public static void disconnect(ClientHandshakePacketListenerImpl handler) {
		((IntentionalDisconnectControl) handler).automodpack$markIntentionalDisconnect();
		((ClientLoginNetworkHandlerAccessor) handler).getConnection().disconnect(VersionedText.literal("AutoModpack"));
		// The connect screen and any login prompt above it died with the login; nothing may return to them.
		ScreenManager.discardReturnTarget();
	}

	/** The server is about to end this login; its disconnect screen must leave the screen AutoModpack shows instead. */
	public static void expectServerDisconnect(ClientHandshakePacketListenerImpl handler) {
		((IntentionalDisconnectControl) handler).automodpack$markIntentionalDisconnect();
	}

	/** A failure disconnect that shows its reason on the disconnect screen: the standard protocol path, without the intentional-disconnect screen suppression. */
	public static void disconnect(ClientHandshakePacketListenerImpl handler, Component reason) {
		((ClientLoginNetworkHandlerAccessor) handler).getConnection().disconnect(reason);
	}
}
