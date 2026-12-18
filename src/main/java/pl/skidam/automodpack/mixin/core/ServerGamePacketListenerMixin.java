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
import pl.skidam.automodpack.networking.server.ServerLiveSync;
/*?} else {*/
/*import net.minecraft.server.MinecraftServer;
*//*?}*/

/*? if >=1.20.2 {*/
/**
 * Intercepts AutoModpack's C2S reconfigure request directly on {@link ServerGamePacketListenerImpl}, because 1.20.2-1.21.x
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
	private void automodpack$handleReconfigureRequest(
			ServerboundCustomPayloadPacket packet,
			Operation<Void> original) {
		if (packet.payload() instanceof ReconfigureRequestPayload) {
			this.server.execute(() -> ServerLiveSync.requestReconfigure(this.player));
			return;
		}
		original.call(packet);
	}
}
/*?} else {*/
/*@Mixin(MinecraftServer.class)
public abstract class ServerGamePacketListenerMixin {}
*//*?}*/
