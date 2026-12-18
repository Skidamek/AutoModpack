package pl.skidam.automodpack.networking.content;

/*? if >=1.20.2 {*/
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import pl.skidam.automodpack.networking.LiveSyncChannels;

/** Empty C2S play payload asking the server to transition this client to Configuration stage for AutoModpack sync. */
public record ReconfigureRequestPayload() implements CustomPacketPayload {
	public static final Type<ReconfigureRequestPayload> TYPE = new Type<>(LiveSyncChannels.RECONFIGURE);
	public static final ReconfigureRequestPayload INSTANCE = new ReconfigureRequestPayload();

	public static TypeAndCodec<FriendlyByteBuf, ReconfigureRequestPayload> codec() {
		return new TypeAndCodec<>(
				TYPE, CustomPacketPayload.codec((payload, buf) -> {}, buf -> {
					buf.skipBytes(buf.readableBytes());
					return INSTANCE;
				}));
	}

	@Override
	public Type<ReconfigureRequestPayload> type() {
		return TYPE;
	}
}
/*?}*/
