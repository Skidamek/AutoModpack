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

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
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

	@ModifyArg(method = "<clinit>", at = @At(value = "INVOKE", target = CODEC), index = 1)
	private static List<CustomPacketPayload.TypeAndCodec<?, ?>> automodpack$addConnect(List<CustomPacketPayload.TypeAndCodec<?, ?>> codecs) {
		List<CustomPacketPayload.TypeAndCodec<?, ?>> all = new ArrayList<>(codecs);
		all.add(ConfigConnectPayload.codec(MAX_PAYLOAD_SIZE));
		return all;
	}
	/*?}*/
}
