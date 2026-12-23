package pl.skidam.automodpack.networking.client;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/*? if <1.20.2 {*/
/*import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
*//*?} else {*/
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
/*?}*/
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.screen.ServerScreen;
/*? if <1.20.2 {*/
/*import pl.skidam.automodpack.networking.LiveSyncChannels;
*//*?} else {*/
import pl.skidam.automodpack.networking.content.ServerScreenPayload;
/*?}*/
import pl.skidam.automodpack_core.host.ServerScreenJsons;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.json.ConfigTools;

/** The Server screen's line to the server the player is on: requests, and the answer that belongs to each. */
public final class ServerScreenClient {
	private static final Logger LOGGER = LogManager.getLogger(ServerScreenClient.class);

	private static final Map<Integer, Consumer<Reply>> PENDING = new ConcurrentHashMap<>();
	private static int lastId = ServerScreenJsons.OPEN;

	private ServerScreenClient() {}

	/** Sends one request from the client thread; {@code answered} runs there too, or never when the player leaves first. */
	public static void request(Request request, Consumer<Reply> answered) {
		ClientPacketListener listener = Minecraft.getInstance().getConnection();
		if (listener == null) return;
		request.id = ++lastId;
		PENDING.put(request.id, answered);
		byte[] data = ConfigTools.COMPACT.toJson(request).getBytes(StandardCharsets.UTF_8);
		/*? if >=1.20.2 {*/
		listener.getConnection().send(new ServerboundCustomPayloadPacket(new ServerScreenPayload(data)));
		/*?} else {*/
		/*listener.getConnection().send(new ServerboundCustomPayloadPacket(LiveSyncChannels.SERVER_SCREEN, new FriendlyByteBuf(Unpooled.wrappedBuffer(data))));
		*//*?}*/
	}

	public static void receive(byte[] data) {
		Reply reply;
		try {
			reply = checked(ConfigTools.parse(new String(data, StandardCharsets.UTF_8), Reply.class));
		} catch (RuntimeException e) {
			LOGGER.warn("Ignoring an unreadable Server screen answer", e);
			return;
		}
		Minecraft.getInstance().execute(() -> {
			if (reply.id == ServerScreenJsons.OPEN) {
				// Opened by a command, so a screen the player went to meanwhile stays.
				if (ScreenImpl.currentScreen() == null) ScreenImpl.setScreen(new ServerScreen(reply));
				return;
			}
			Consumer<Reply> answered = PENDING.remove(reply.id);
			if (answered != null) answered.accept(reply);
		});
	}

	/** The server's file lists are validated like any other before a screen draws them. */
	private static Reply checked(Reply reply) {
		if (reply == null || reply.result == null) throw new IllegalArgumentException("incomplete answer");
		if (reply.preview != null) reply.preview.changes = reply.preview.changes.validated();
		if (reply.version != null) {
			reply.version.changes = reply.version.changes.validated();
			if (reply.version.restore != null) reply.version.restore = reply.version.restore.validated();
		}
		return reply;
	}

	/** Forgets the open requests of a connection that ended. */
	public static void clear() {
		PENDING.clear();
	}
}
