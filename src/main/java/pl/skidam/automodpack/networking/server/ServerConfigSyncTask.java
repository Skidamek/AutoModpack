package pl.skidam.automodpack.networking.server;

/*? if >=1.20.2 {*/
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.authlib.GameProfile;

import io.netty.buffer.Unpooled;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConfigurationTask;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.modpack.GameHelpers;
import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.packet.ConnectS2CPacket;
import pl.skidam.automodpack_core.client.JoinOutcome;

/**
 * The update stage for a player already in the world: the client asked to update, so the server moved it from play
 * back to configuration and runs the same modpack sync a join does.
 */
public final class ServerConfigSyncTask implements ConfigurationTask {
	private static final Logger LOGGER = LogManager.getLogger(ServerConfigSyncTask.class);
	public static final Type TYPE = new Type("automodpack:sync");

	// Same 10-minute tripwire as ServerLoginNetworkAddon so a stalled client cannot hold a configuration slot forever.
	private static final int TIMEOUT_TICKS = 12_000;

	private final MinecraftServer server;
	private final Connection connection;
	private final GameProfile profile;
	private final Consumer<Component> disconnect;
	private final Runnable finishTask;
	private final AtomicBoolean settled = new AtomicBoolean();
	private int waitingTicks;

	public ServerConfigSyncTask(
			MinecraftServer server,
			Connection connection,
			GameProfile profile,
			Consumer<Component> disconnect,
			Runnable finishTask) {
		this.server = server;
		this.connection = connection;
		this.profile = profile;
		this.disconnect = disconnect;
		this.finishTask = finishTask;
	}

	@Override
	public void start(Consumer<Packet<?>> sender) {
		String playerName = GameHelpers.getPlayerName(profile);
		ConnectS2CPacket.loginExecutor().execute(() -> {
			if (settled.get() || !connection.isConnected()) return;
			try {
				ConnectS2CPacket.PreparedConnect prepared = ConnectS2CPacket.prepareConnect(connection, profile, playerName);
				if (prepared.rejectReason() != null) {
					fail(prepared.rejectReason());
					return;
				}
				FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
				buf.writeUtf(prepared.fields().toJson(), Short.MAX_VALUE);
				// Straight to the connection: NeoForge's listener send refuses channels the client never negotiated.
				connection.send(new ClientboundCustomPayloadPacket(new ConfigConnectPayload(buf)));
			} catch (Exception e) {
				LOGGER.error("Failed to build configuration-stage AutoModpack connect packet for {}", playerName, e);
				fail(VersionedText.literal(
						"[AutoModpack] The server failed to process your handshake. Ask the server administrator to check the server log."));
			}
		});
	}

	public void tickTimeout() {
		if (settled.get()) return;
		if (++waitingTicks >= TIMEOUT_TICKS) {
			LOGGER.warn("A client left AutoModpack configuration sync unanswered for {} ticks; disconnecting it",
					TIMEOUT_TICKS);
			fail(VersionedText.translatable("multiplayer.disconnect.slow_login"));
		}
	}

	public void handleResponse(ConfigConnectPayload payload) {
		if (!settled.compareAndSet(false, true)) return;
		FriendlyByteBuf original = payload.data();
		byte[] bytes = new byte[original.readableBytes()];
		original.getBytes(original.readerIndex(), bytes);
		server.execute(() -> {
			String playerName = GameHelpers.getPlayerName(profile);
			try {
				if (bytes.length == 0) {
					LOGGER.warn("{} answered AutoModpack configuration sync with an empty payload", playerName);
					finishTask.run();
					return;
				}
				JoinOutcome outcome = JoinOutcome.fromCode(bytes[0]);
				Component reason = ConnectS2CPacket.evaluateOutcome(playerName, outcome);
				if (reason != null) {
					disconnect.accept(reason);
					return;
				}
				finishTask.run();
			} catch (Exception e) {
				LOGGER.error("Error handling AutoModpack configuration sync response from {}", playerName, e);
				disconnect.accept(VersionedText.literal(
						"[AutoModpack] Your modpack verification response was unreadable. Reconnect, and if it repeats ask the server administrator to check the server log."));
			}
		});
	}

	private void fail(Component reason) {
		if (!settled.compareAndSet(false, true)) return;
		server.execute(() -> disconnect.accept(reason));
	}

	@Override
	public Type type() {
		return TYPE;
	}
}
/*?}*/
