package pl.skidam.automodpack.networking.content;

/*? if >=1.20.2 {*/
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import pl.skidam.automodpack.networking.LiveSyncChannels;
import pl.skidam.automodpack.networking.PayloadHelper;

public record LiveSyncPayload(FriendlyByteBuf data) implements CustomPacketPayload {
	public static final Type<LiveSyncPayload> TYPE = new Type<>(LiveSyncChannels.LIVE_SYNC);

	public static TypeAndCodec<FriendlyByteBuf, LiveSyncPayload> codec(int maxSize) {
		return new TypeAndCodec<>(
				TYPE, CustomPacketPayload.codec(
						(payload, buf) -> PayloadHelper.write(buf, payload.data()),
						buf -> new LiveSyncPayload(PayloadHelper.read(buf, maxSize))));
	}

	@Override
	public Type<LiveSyncPayload> type() {
		return TYPE;
	}
}
/*?}*/
