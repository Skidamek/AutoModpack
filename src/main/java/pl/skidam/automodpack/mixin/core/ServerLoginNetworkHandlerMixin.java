package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

import pl.skidam.automodpack.networking.server.ServerLoginNetworkAddon;

@Mixin(value = ServerLoginPacketListenerImpl.class, priority = 2137)
public abstract class ServerLoginNetworkHandlerMixin {

	@Shadow
	private ServerLoginPacketListenerImpl.State state;
	@Unique
	private ServerLoginNetworkAddon automodpack$addon;

	@Inject(method = "<init>", at = @At("RETURN"))
	private void initAddon(CallbackInfo ci) {
		this.automodpack$addon = new ServerLoginNetworkAddon((ServerLoginPacketListenerImpl) (Object) this);
	}

	@WrapMethod(method = "handleCustomQueryPacket")
	private void handleCustomPayload(ServerboundCustomQueryAnswerPacket packet, Operation<Void> original) {
		if (this.automodpack$addon == null || !this.automodpack$addon.handle(packet)) original.call(packet);
	}

	/** Vanilla only ticks once our queries are done: the network thread can make the login ready at any moment. */
	@WrapMethod(method = "tick")
	private void queryBeforeLoginFinishes(Operation<Void> original) {
		if (this.automodpack$addon != null) {
			// Every state before NEGOTIATING is too early for queries, and vanilla has nothing to do in them either.
			boolean tooEarly = this.state.compareTo(ServerLoginPacketListenerImpl.State.NEGOTIATING) < 0;
			if (tooEarly || !this.automodpack$addon.queryTick()) return;
			this.automodpack$addon = null;
		}
		original.call();
	}
}
