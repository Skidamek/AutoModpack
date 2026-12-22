package pl.skidam.automodpack.networking.client;

import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ScreenManager;

public final class ClientLoginDisconnect {
	private ClientLoginDisconnect() {}

	public static void disconnect(JoinListener handler) {
		handler.automodpack$markIntentionalDisconnect();
		handler.automodpack$connection().disconnect(VersionedText.literal("AutoModpack"));
		// The connect screen and any login prompt above it died with the login; nothing may return to them.
		ScreenManager.discardReturnTarget();
	}

	/** Ends the join under a screen AutoModpack already shows; unlike {@link #disconnect(JoinListener)}, a later screen may still return to it. */
	public static void closeKeepingScreen(JoinListener handler) {
		handler.automodpack$markIntentionalDisconnect();
		handler.automodpack$connection().disconnect(VersionedText.literal("AutoModpack"));
	}

	/** A failure disconnect that shows its reason on the disconnect screen: the standard protocol path, without the intentional-disconnect screen suppression. */
	public static void disconnect(JoinListener handler, Component reason) {
		handler.automodpack$connection().disconnect(reason);
		ScreenImpl.resumeConnecting();
	}
}
