package pl.skidam.automodpack.networking.content;

/*? if >=1.20.2 {*/
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

import pl.skidam.automodpack.networking.LiveSyncChannels;

/** One Server screen request or answer as JSON bytes. */
public record ServerScreenPayload(byte[] data) implements CustomPacketPayload {
	public static final Type<ServerScreenPayload> TYPE = new Type<>(LiveSyncChannels.SERVER_SCREEN);

	public static TypeAndCodec<FriendlyByteBuf, ServerScreenPayload> codec(int maxSize) {
		return new TypeAndCodec<>(
				TYPE, CustomPacketPayload.codec((payload, buf) -> buf.writeBytes(payload.data()), buf -> {
					int size = buf.readableBytes();
					if (size > maxSize) {
						throw new IllegalArgumentException("Payload may not be larger than " + maxSize + " bytes");
					}
					byte[] data = new byte[size];
					buf.readBytes(data);
					return new ServerScreenPayload(data);
				}));
	}

	@Override
	public Type<ServerScreenPayload> type() {
		return TYPE;
	}
}
/*?}*/
