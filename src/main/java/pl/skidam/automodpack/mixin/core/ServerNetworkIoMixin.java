package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import io.netty.channel.Channel;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.AutoModpack;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.protocol.netty.AmmhGateHandler;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.mcholepunch.server.netty.NettyLoginClaimHandler;

@Mixin(targets = "net/minecraft/server/network/ServerConnectionListener$1", priority = 2137)
public abstract class ServerNetworkIoMixin {

	@WrapMethod(method = "initChannel")
	private void injectAutoModpackHost(Channel channel, Operation<Void> original) {
		original.call(channel);
		NettyServer hostServer = Hosting.serverOrNull();
		if (hostServer != null && hostServer.isSharedMagicEnabled()) {
			channel.pipeline().addFirst(AutoModpack.ID + "-magic-gate", new AmmhGateHandler(hostServer, true));
		}
		if (Common.server != null && ServerHolepunchBridge.isRegistered()) {
			NettyLoginClaimHandler.install(
					channel.pipeline(), Common.server.getKeyPair(), ServerHolepunchBridge.markerConstant(),
					Common.server.usesAuthentication());
		}
	}
}
