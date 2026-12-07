package pl.skidam.automodpack.networking;

/*? if >=1.20.2 {*/
import net.minecraft.network.FriendlyByteBuf;

// credits to fabric api
public class PayloadHelper {

	public static void write(FriendlyByteBuf byteBuf, FriendlyByteBuf data) {
		byteBuf.writeBytes(data, data.readerIndex(), data.readableBytes());
	}

	public static FriendlyByteBuf read(FriendlyByteBuf byteBuf, int maxSize) {
		assertSize(byteBuf, maxSize);

		return new FriendlyByteBuf(byteBuf.readBytes(byteBuf.readableBytes()));
	}

	private static void assertSize(FriendlyByteBuf buf, int maxSize) {
		int size = buf.readableBytes();

		if (size < 0 || size > maxSize) {
			throw new IllegalArgumentException("Payload may not be larger than " + maxSize + " bytes");
		}
	}
}
/*?}*/
