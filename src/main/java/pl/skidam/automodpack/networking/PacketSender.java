package pl.skidam.automodpack.networking;

import java.util.Objects;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
import net.minecraft.resources.Identifier;

// The login-query stack copied from Fabric API, because Forge and NeoForge cannot depend on it.
public interface PacketSender {
	ClientboundCustomQueryPacket createPacket(Identifier channelName, FriendlyByteBuf buf);

	void sendPacket(ClientboundCustomQueryPacket packet);

	default void sendPacket(Identifier channel, FriendlyByteBuf buf) {
		Objects.requireNonNull(channel, "Channel cannot be null");
		Objects.requireNonNull(buf, "Payload cannot be null");
		this.sendPacket(this.createPacket(channel, buf));
	}
}
