package pl.skidam.automodpack.mixin.core;

import net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import pl.skidam.automodpack.networking.server.ServerLoginNetworkAddon;

@Mixin(value = ServerLoginPacketListenerImpl.class, priority = 300)
public abstract class ServerLoginNetworkHandlerMixin {

	/*
	 * tick() by state (names differ by target):
	 *   1.18.2-1.20.1: HELLO, KEY, AUTHENTICATING, NEGOTIATING, READY_TO_ACCEPT, DELAY_ACCEPT, ACCEPTED
	 *   1.21.1+:       HELLO, KEY, AUTHENTICATING, NEGOTIATING, VERIFYING, WAITING_FOR_DUPE_DISCONNECT, PROTOCOL_SWITCHING, ACCEPTED
	 * NEGOTIATING starts our queries; READY_TO_ACCEPT and VERIFYING call the login finaliser and must wait for them.
	 * Cancelling those two is what delays the finaliser; a late response against a compression- or protocol-swapped
	 * pipeline would fail. A server without a proxy goes straight to READY_TO_ACCEPT / VERIFYING, so NEGOTIATING alone
	 * would miss it.
	 * HELLO, KEY and AUTHENTICATING run before custom queries are possible and are not intercepted.
	 */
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

	@WrapMethod(method = "tick")
	private void sendOurPackets(Operation<Void> original) {
		if (this.automodpack$addon == null) {
			original.call();
			return;
		}

		/*? if <= 1.20.1 {*/
		/*if (this.state != ServerLoginPacketListenerImpl.State.NEGOTIATING && this.state != ServerLoginPacketListenerImpl.State.READY_TO_ACCEPT) {
			original.call();
			return;
		}
		*//*?} else {*/
		if (this.state != ServerLoginPacketListenerImpl.State.NEGOTIATING && this.state != ServerLoginPacketListenerImpl.State.VERIFYING) {
			original.call();
			return;
		}
		/*?}*/

		if (!this.automodpack$addon.queryTick()) {
			return;
		}

		this.automodpack$addon = null;
		original.call();
	}
}
