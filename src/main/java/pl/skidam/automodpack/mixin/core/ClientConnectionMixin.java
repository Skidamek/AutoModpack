package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;

import pl.skidam.automodpack.client.VisitedPackUnload;
import pl.skidam.automodpack.networking.client.JoinedConnection;

/** The one end every join has: leaving, a kick, a failed login and a lost connection all close the channel. */
@Mixin(Connection.class)
public abstract class ClientConnectionMixin implements JoinedConnection {
	@Unique
	private volatile boolean automodpack$joined;

	@Override
	public void automodpack$joining() {
		automodpack$joined = true;
	}

	@Inject(method = "channelInactive", at = @At("RETURN"))
	private void automodpack$connectionClosed(ChannelHandlerContext context, CallbackInfo ci) {
		if (automodpack$joined) VisitedPackUnload.connectionClosed();
	}
}
