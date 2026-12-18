package pl.skidam.automodpack.networking;

import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.init.Common;

/** Play-state channels for live modpack notifications and player-triggered reconfiguration. */
public final class LiveSyncChannels {
	public static final Identifier LIVE_SYNC = Common.id("live_sync");
	public static final Identifier RECONFIGURE = Common.id("reconfigure");

	private LiveSyncChannels() {}
}
