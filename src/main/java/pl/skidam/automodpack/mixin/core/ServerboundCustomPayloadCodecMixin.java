package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

/*? if >=1.20.2 {*/
import net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket;
/*?} else {*/
/*import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
*//*?}*/
/*? if >=1.20.2 {*/
import java.util.ArrayList;
import java.util.List;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
/*? if neoforge {*/
/*import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.protocol.PacketFlow;
*//*?}*/

import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.content.ReconfigureRequestPayload;
import pl.skidam.automodpack.networking.content.ServerScreenPayload;
/*?}*/

@Mixin(ServerboundCustomPayloadPacket.class)
public class ServerboundCustomPayloadCodecMixin {
	/*? if >=1.20.2 {*/
	/*? if neoforge {*/
	/*private static final String CODEC = "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;codec(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;Lnet/minecraft/network/ConnectionProtocol;Lnet/minecraft/network/protocol/PacketFlow;)Lnet/minecraft/network/codec/StreamCodec;";
	*//*?} else {*/
	private static final String CODEC = "Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;codec(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload$FallbackProvider;Ljava/util/List;)Lnet/minecraft/network/codec/StreamCodec;";
	/*?}*/

	@Shadow @Final private static int MAX_PAYLOAD_SIZE;

	@WrapOperation(method = "<clinit>", at = @At(value = "INVOKE", target = CODEC))
	private static StreamCodec<?, ?> automodpack$addConnect(CustomPacketPayload.FallbackProvider<?> fallback,
			List<CustomPacketPayload.TypeAndCodec<?, ?>> codecs,
			/*? if neoforge {*/ /*ConnectionProtocol protocol, PacketFlow flow, *//*?}*/
			Operation<StreamCodec<?, ?>> original) {
		List<CustomPacketPayload.TypeAndCodec<?, ?>> all = new ArrayList<>(codecs);
		all.add(ConfigConnectPayload.codec(MAX_PAYLOAD_SIZE));
		all.add(ReconfigureRequestPayload.codec());
		all.add(ServerScreenPayload.codec(MAX_PAYLOAD_SIZE));
		return original.call(fallback, all /*? if neoforge {*/ /*, protocol, flow *//*?}*/);
	}
	/*?}*/
}
