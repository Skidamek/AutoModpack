package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

/*? if >=1.20.2 {*/
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.network.Connection;
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.server.ServerConfigSyncReceiver;
/*?} else {*/
/*import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import pl.skidam.automodpack.networking.server.ServerConfigSyncReceiver;
*//*?}*/

/*? if >=1.20.2 {*/
@Mixin(value = ServerCommonPacketListenerImpl.class, priority = 300)
public abstract class ServerCommonPacketListenerMixin implements ServerConfigSyncReceiver {
	@Shadow
	@Final
	protected Connection connection;

	@WrapMethod(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/ServerboundCustomPayloadPacket;)V")
	private void automodpack$handleLiveAndConfigPayloads(
			ServerboundCustomPayloadPacket packet,
			Operation<Void> original) {
		if ((Object) this instanceof ServerConfigurationPacketListenerImpl
				&& packet.payload() instanceof ConfigConnectPayload connect) {
			automodpack$handleConfigConnect(connect);
			return;
		}
		original.call(packet);
	}

	@Override
	public Connection automodpack$connection() {
		return connection;
	}
}
/*?} else {*/
/*@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerCommonPacketListenerMixin implements ServerConfigSyncReceiver {
	@Shadow
	@Final
	private Connection connection;

	@Override
	public Connection automodpack$connection() {
		return connection;
	}
}
*//*?}*/
