package pl.skidam.automodpack.networking.server;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.authlib.GameProfile;

import io.netty.buffer.Unpooled;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
/*? if >=1.20.2 {*/
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
/*?} else {*/
/*import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
*//*?}*/
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import pl.skidam.automodpack.modpack.GameHelpers;
/*? if >=1.20.2 {*/
import pl.skidam.automodpack.networking.content.LiveSyncPayload;
/*?} else {*/
/*import pl.skidam.automodpack.networking.LiveSyncChannels;
*//*?}*/
import pl.skidam.automodpack.networking.packet.ConnectS2CPacket;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.protocol.WireJsons;

/**
 * Tells online AutoModpack clients that a new generation is published. A forced notice also asks every client that is
 * behind to update now; the client enters the update stage itself, through the configuration phase on 1.20.2+ unless
 * {@code force-update-by-rejoin} is set, or by rejoining.
 */
public final class ServerLiveSync {
	private static final Logger LOGGER = LogManager.getLogger(ServerLiveSync.class);

	private ServerLiveSync() {}

	/** Whether clients enter the update stage through the configuration phase rather than by rejoining. */
	private static boolean reconfigures() {
		/*? if >=1.20.2 {*/
		return !ServerConfigStore.current().forceUpdateByRejoin;
		/*?} else {*/
		/*return false;
		*//*?}*/
	}

	/** After a publish, revert or forced no-change publish: notifies every online AutoModpack client. */
	public static void onPublished(MinecraftServer server, String contentToken, boolean force) {
		if (server == null) return;
		server.execute(() -> {
			int sent = notifyPlayers(server.getPlayerList().getPlayers(), contentToken, force);
			if (sent > 0) LOGGER.info("Notified {} online AutoModpack client(s) of the modpack generation", sent);
		});
	}

	public static String currentContentToken() {
		var role = Hosting.roleOrNull();
		if (role == null) return null;
		try {
			Optional<PackDocument> current = role.currentDocument();
			return current.map(PackDocument::contentToken).orElse(null);
		} catch (Exception e) {
			LOGGER.debug("Could not read current modpack content token for live sync", e);
			return null;
		}
	}

	/** Sends the notice to the remote AutoModpack clients among {@code players}; returns how many got it. */
	public static int notifyPlayers(Collection<ServerPlayer> players, String contentToken, boolean force) {
		int sent = 0;
		for (ServerPlayer player : List.copyOf(players)) {
			Connection connection = connectionOf(player);
			if (connection == null || !connection.isConnected() || connection.isMemoryConnection()) continue;
			if (!Boolean.TRUE.equals(((ModdedClientFlag) connection).automodpack$hasAutoModpack())) continue;
			GameProfile profile = player.getGameProfile();
			String playerName = GameHelpers.getPlayerName(profile);
			ConnectS2CPacket.loginExecutor()
					.execute(() -> sendLiveSync(connection, profile, playerName, contentToken, force));
			sent++;
		}
		return sent;
	}

	/** A client behind the published generation asked to enter the configuration phase to update. */
	public static void requestReconfigure(ServerPlayer player) {
		/*? if >=1.20.2 {*/
		if (player == null || !reconfigures()) return;
		Connection connection = connectionOf(player);
		if (connection == null || !connection.isConnected()) return;
		((ModdedClientFlag) connection).automodpack$setPendingConfigSync(true);
		LOGGER.info("Switching {} to the configuration phase to update its modpack", GameHelpers.getPlayerName(player.getGameProfile()));
		player.connection.switchToConfig();
		/*?}*/
	}

	private static void sendLiveSync(
			Connection connection,
			GameProfile profile,
			String playerName,
			String contentToken,
			boolean force) {
		if (!connection.isConnected()) return;
		try {
			ConnectS2CPacket.PreparedConnect prepared = ConnectS2CPacket.prepareConnect(connection, profile, playerName);
			if (prepared.fields() == null) return;
			WireJsons.LiveSyncFields live = new WireJsons.LiveSyncFields();
			live.contentToken = contentToken;
			live.force = force;
			live.reconfigure = reconfigures();
			live.connect = prepared.fields();

			FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
			buf.writeUtf(live.toJson(), Short.MAX_VALUE);
			/*? if >=1.20.2 {*/
			connection.send(new ClientboundCustomPayloadPacket(new LiveSyncPayload(buf)));
			/*?} else {*/
			/*connection.send(new ClientboundCustomPayloadPacket(LiveSyncChannels.LIVE_SYNC, buf));
			*//*?}*/
		} catch (Exception e) {
			LOGGER.warn("Failed to send AutoModpack live sync notification to {}", playerName, e);
		}
	}

	static Connection connectionOf(ServerPlayer player) {
		if (player == null || player.connection == null) return null;
		return ((ServerConfigSyncReceiver) player.connection).automodpack$connection();
	}
}
