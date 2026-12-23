package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

/*? if >=1.20.2 {*/
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import pl.skidam.automodpack.networking.content.ReconfigureRequestPayload;
import pl.skidam.automodpack.networking.content.ServerScreenPayload;
import pl.skidam.automodpack.networking.server.ServerLiveSync;
import pl.skidam.automodpack.networking.server.ServerScreens;
/*?} else {*/
/*import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import pl.skidam.automodpack.networking.LiveSyncChannels;
import pl.skidam.automodpack.networking.server.ServerScreens;
*//*?}*/

/*? if >=1.20.2 {*/
/**
 * Intercepts AutoModpack's C2S play requests directly on {@link ServerGamePacketListenerImpl}, because 1.20.2-1.21.x
 * override {@code handleCustomPayload} with a bare {@code return} without calling {@code super}.
 */
@Mixin(value = ServerGamePacketListenerImpl.class, priority = 300)
public abstract class ServerGamePacketListenerMixin extends ServerCommonPacketListenerImpl {
	@Shadow
	public ServerPlayer player;

	protected ServerGamePacketListenerMixin() {
		super(null, null, null);
	}

	@WrapMethod(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/ServerboundCustomPayloadPacket;)V")
	private void automodpack$handlePlayRequests(
			ServerboundCustomPayloadPacket packet,
			Operation<Void> original) {
		if (packet.payload() instanceof ReconfigureRequestPayload) {
			this.server.execute(() -> ServerLiveSync.requestReconfigure(this.player));
			return;
		}
		if (packet.payload() instanceof ServerScreenPayload screen) {
			this.server.execute(() -> ServerScreens.receive(this.player, screen.data()));
			return;
		}
		original.call(packet);
	}
}
/*?} else {*/
/*@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerMixin {
	@Shadow
	public ServerPlayer player;

	@Shadow
	@Final
	private MinecraftServer server;

	@WrapMethod(method = "handleCustomPayload")
	private void automodpack$handlePlayRequests(ServerboundCustomPayloadPacket packet, Operation<Void> original) {
		if (!LiveSyncChannels.SERVER_SCREEN.equals(packet.getIdentifier())) {
			original.call(packet);
			return;
		}
		// The packet frees its buffer once it is handled, so the bytes are copied before the server thread takes over.
		FriendlyByteBuf data = packet.getData();
		byte[] bytes = new byte[data.readableBytes()];
		data.getBytes(data.readerIndex(), bytes);
		this.server.execute(() -> ServerScreens.receive(this.player, bytes));
	}
}
*//*?}*/
