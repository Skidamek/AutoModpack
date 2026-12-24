package pl.skidam.automodpack.client;

import java.net.SocketAddress;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
/*? if >=1.21.6 {*/
import net.minecraft.client.gui.screens.GenericMessageScreen;
/*?}*/
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
/*? if >= 1.20.5 {*/
import net.minecraft.client.multiplayer.TransferState;
/*?}*/

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.networking.OneClientLink;

/** Leaving the world and joining a server, the one way on every version. */
public final class ClientConnections {
	private ClientConnections() {}

	/** Leaves the current world for {@code next}; does nothing outside a world. */
	public static void leaveWorld(Screen next) {
		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft.level == null) {
			ScreenImpl.setScreen(next);
			return;
		}
		/*? if >=1.21.6 {*/
		minecraft.level.disconnect(VersionedText.translatable("multiplayer.status.quitting"));
		minecraft.clearClientLevel(new GenericMessageScreen(VersionedText.translatable("multiplayer.disconnect.generic")));
		ScreenImpl.setScreen(next);
		/*?} else if >=1.21.1 {*/
		/*minecraft.level.disconnect();
		minecraft.disconnect(next);
		*//*?} else {*/
		/*minecraft.level.disconnect();
		minecraft.clearLevel(next);
		*//*?}*/
	}

	public static void connect(ServerData server, Screen parent) {
		Minecraft minecraft = Minecraft.getInstance();
		ServerAddress address = ServerAddress.parseString(server.ip);
		/*? if >= 1.20.5 {*/
		ConnectScreen.startConnecting(parent, minecraft, address, server, false, (TransferState) null);
		/*?} else if >= 1.20.1 {*/
		/*ConnectScreen.startConnecting(parent, minecraft, address, server, false);
		*//*?} else {*/
		/*ConnectScreen.startConnecting(parent, minecraft, address, server);
		*//*?}*/
	}

	/** Leaves the server and joins it again, so the join's own update flow runs; false outside a multiplayer server. */
	public static boolean rejoin() {
		Minecraft minecraft = Minecraft.getInstance();
		ServerData server = minecraft.getCurrentServer();
		if (server == null || minecraft.level == null) return false;
		Screen parent = new JoinMultiplayerScreen(new TitleScreen());
		SocketAddress remote = minecraft.getConnection() == null ? null
				: minecraft.getConnection().getConnection().getRemoteAddress();
		leaveWorld(parent);
		if (OneClientLink.isLink(remote)) return OneClientLink.rejoin(remote);
		connect(server, parent);
		return true;
	}
}
