package pl.skidam.automodpack.networking.server;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Future;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import pl.skidam.automodpack.networking.PacketSender;

// The login-query stack copied from Fabric API, because Forge and NeoForge cannot depend on it.
public class ServerLoginNetworking {
	private static final Map<Identifier, LoginQueryResponseHandler> handlers = new HashMap<>();

	public static void registerGlobalReceiver(Identifier channelName, LoginQueryResponseHandler handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");
		handlers.put(channelName, handler);
	}

	public static LoginQueryResponseHandler getHandler(Identifier channelName) {
		return handlers.get(channelName);
	}

	@FunctionalInterface
	public interface LoginQueryResponseHandler {
		/** Runs on netty's event loop; anything touching the game must be scheduled on the server thread. Check {@code understood} before reading the payload. */
		void receive(MinecraftServer server, ServerLoginPacketListenerImpl handler, boolean understood, FriendlyByteBuf buf, LoginSynchronizer synchronizer,
				PacketSender responseSender);
	}

	@FunctionalInterface
	public interface LoginSynchronizer {
		/** Blocks login until the future is done, so a login handler can prepare its answer on the server thread. */
		void waitFor(Future<?> future);
	}
}
