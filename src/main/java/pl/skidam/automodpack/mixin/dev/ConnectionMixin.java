package pl.skidam.automodpack.mixin.dev;

import org.spongepowered.asm.mixin.Mixin;
/*? if <1.20.2 {*/
/*import org.spongepowered.asm.mixin.Shadow;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import io.netty.channel.Channel;
import net.minecraft.network.ConnectionProtocol;
*//*?}*/

import net.minecraft.network.Connection;

/** Minecraft race before 1.20.2: a client on Windows or macOS can stop reading during login. Hangs about 1 in 3 joins on Forge 1.20.1. */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
	/*? if <1.20.2 {*/
	/*@Shadow
	private Channel channel;

	@WrapMethod(method = "setProtocol")
	private void resumeReading(ConnectionProtocol protocol, Operation<Void> original) {
		original.call(protocol);
		// Queued, because Forge 1.20.1 queues its own auto-read task.
		Channel current = this.channel;
		current.eventLoop().execute(() -> {
			if (current.config().isAutoRead()) current.read();
		});
	}
	*//*?}*/
}
