package pl.skidam.automodpack.networking.server;

import java.util.UUID;

/*? if <1.20.2 {*/
/*import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
*//*?} else {*/
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
/*?}*/
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack.modpack.Commands;
import pl.skidam.automodpack.modpack.GameHelpers;
/*? if <1.20.2 {*/
/*import pl.skidam.automodpack.networking.LiveSyncChannels;
*//*?} else {*/
import pl.skidam.automodpack.networking.content.ServerScreenPayload;
/*?}*/
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.host.HostCommands;
import pl.skidam.automodpack_core.host.ServerScreenHost;
import pl.skidam.automodpack_core.host.ServerScreenJsons;
import pl.skidam.automodpack_core.host.SharingControl;
import pl.skidam.automodpack_core.host.WorldSharing;
import pl.skidam.automodpack_core.storage.GameDirectory;

/** Connects {@link ServerScreenHost} to the players in this world. */
public final class ServerScreens {
	private static final ServerScreenHost HOST = new ServerScreenHost(
			GameDirectory.current(), Util.backgroundExecutor(),
			Environment.current().isClient() ? new WorldSharing(GameDirectory.current(), Common::refreshClientHost)
					: SharingControl.NONE);

	private ServerScreens() {}

	/** Opens the screen in the player's game; false when they may not have it or their client does not know it. */
	public static boolean open(ServerPlayer player) {
		Connection connection = ServerLiveSync.connectionOf(player);
		// The world's owner runs this very mod, and their in-memory connection skips the login exchange.
		if (connection == null || !connection.isMemoryConnection()
				&& ((ModdedClientFlag) connection).automodpack$serverScreenVersion() != ServerScreenJsons.VERSION) {
			return false;
		}
		return HOST.open(new Viewer(player));
	}

	public static void receive(ServerPlayer player, byte[] payload) {
		HOST.receive(new Viewer(player), payload);
	}

	/** A respawn replaces the player object and a disconnect drops it, so every question looks the player up again. */
	private static final class Viewer implements ServerScreenHost.Player {
		private final UUID id;
		private final MinecraftServer server;
		private final Connection connection;

		private Viewer(ServerPlayer player) {
			this.id = player.getUUID();
			this.server = player.createCommandSourceStack().getServer();
			this.connection = ServerLiveSync.connectionOf(player);
		}

		private ServerPlayer player() {
			ServerPlayer player = server.getPlayerList().getPlayer(id);
			return player == null || ServerLiveSync.connectionOf(player) != connection ? null : player;
		}

		@Override
		public UUID id() {
			return id;
		}

		@Override
		public boolean mayManage() {
			ServerPlayer player = player();
			return player != null && Commands.mayManage(player);
		}

		@Override
		public boolean ownsWorld() {
			ServerPlayer player = player();
			return player != null && GameHelpers.ownsWorld(player);
		}

		@Override
		public HostCommands commands() {
			return Commands.forScreen(player());
		}

		@Override
		public void onServerThread(Runnable task) {
			server.execute(task);
		}

		@Override
		public void send(byte[] reply) {
			if (connection == null || !connection.isConnected()) return;
			/*? if >=1.20.2 {*/
			connection.send(new ClientboundCustomPayloadPacket(new ServerScreenPayload(reply)));
			/*?} else {*/
			/*connection.send(new ClientboundCustomPayloadPacket(LiveSyncChannels.SERVER_SCREEN, new FriendlyByteBuf(Unpooled.wrappedBuffer(reply))));
			*//*?}*/
		}
	}
}
