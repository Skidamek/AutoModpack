package pl.skidam.automodpack.mixin.core;

import java.security.KeyPair;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import io.netty.channel.Channel;

import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack.networking.OneClientLink;
import pl.skidam.automodpack_core.AutoModpack;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.protocol.netty.AmmhGateHandler;
import pl.skidam.automodpack_core.protocol.netty.BacklogPacer;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.protocol.netty.ServerHolepunchBridge;
import pl.skidam.automodpack_core.protocol.netty.SharedBacklog;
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
		SharedBacklog backlog = OneClientLink.backlog(channel);
		if (backlog != null) channel.attr(BacklogPacer.BACKLOG).set(backlog);
		if (Common.server != null && ServerHolepunchBridge.isRegistered()) {
			/*? if >=26.4 {*/
			KeyPair loginKey = ServerHolepunchBridge.loginKeyPair();
			/*?} else {*/
			/*KeyPair loginKey = Common.server.getKeyPair();
			*//*?}*/
			NettyLoginClaimHandler.install(channel.pipeline(), loginKey, ServerHolepunchBridge.marker(), Common.server.usesAuthentication());
		}
	}
}
