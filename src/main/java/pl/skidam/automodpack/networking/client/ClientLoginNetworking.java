package pl.skidam.automodpack.networking.client;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;

// The login-query stack copied from Fabric API, because Forge and NeoForge cannot depend on it.
public class ClientLoginNetworking {
	private static final Map<Identifier, LoginQueryRequestHandler> handlers = new HashMap<>();

	public static void registerGlobalReceiver(Identifier channelName, LoginQueryRequestHandler handler) {
		Objects.requireNonNull(channelName, "Channel name cannot be null");
		Objects.requireNonNull(handler, "Channel handler cannot be null");
		handlers.put(channelName, handler);
	}

	public static LoginQueryRequestHandler getHandler(Identifier channelName) {
		return handlers.get(channelName);
	}

	@FunctionalInterface
	public interface LoginQueryRequestHandler {
		/** Runs on netty's event loop; the returned future delays login and must complete promptly. A null result means the client did not understand the query. */
		CompletableFuture<FriendlyByteBuf> receive(Minecraft client, ClientHandshakePacketListenerImpl handler, FriendlyByteBuf buf);
	}
}
