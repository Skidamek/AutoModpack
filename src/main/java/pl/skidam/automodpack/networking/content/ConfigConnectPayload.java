package pl.skidam.automodpack.networking.content;

/*? if >=1.20.2 {*/
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import pl.skidam.automodpack.networking.LoginChannel;
import pl.skidam.automodpack.networking.PayloadHelper;

public record ConfigConnectPayload(FriendlyByteBuf data) implements CustomPacketPayload {
	public static final Type<ConfigConnectPayload> TYPE = new Type<>(LoginChannel.CONNECT.id());

	public static TypeAndCodec<FriendlyByteBuf, ConfigConnectPayload> codec(int maxSize) {
		return new TypeAndCodec<>(
				TYPE, CustomPacketPayload.codec(
						(payload, buf) -> PayloadHelper.write(buf, payload.data()),
						buf -> new ConfigConnectPayload(PayloadHelper.read(buf, maxSize))));
	}

	@Override
	public Type<ConfigConnectPayload> type() {
		return TYPE;
	}
}
/*?}*/
