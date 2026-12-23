package pl.skidam.automodpack.networking;

import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.init.Common;

/** Play-state channels for live modpack notifications, player-triggered reconfiguration and the Server screen. */
public final class LiveSyncChannels {
	public static final Identifier LIVE_SYNC = Common.id("live_sync");
	public static final Identifier RECONFIGURE = Common.id("reconfigure");

	/** Both ways: the screen's requests to the server and the answers to them. */
	public static final Identifier SERVER_SCREEN = Common.id("server_screen");

	private LiveSyncChannels() {}
}
