package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

/*? if >=1.20.2 {*/
import java.util.concurrent.atomic.AtomicBoolean;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.client.multiplayer.ClientConfigurationPacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.networking.client.ClientConfigConnect;
import pl.skidam.automodpack.networking.client.JoinListener;
import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
/*?} else {*/
/*import net.minecraft.client.Minecraft;
*//*?}*/

/*? if >=1.20.2 {*/
@Mixin(value = ClientCommonPacketListenerImpl.class, priority = 300)
public abstract class ClientCommonPacketListenerMixin implements JoinListener {
	@Shadow
	@Final
	protected Minecraft minecraft;
	@Shadow
	@Final
	protected Connection connection;
	@Unique
	private final AtomicBoolean automodpack$intentionalDisconnect = new AtomicBoolean();

	@WrapMethod(method = "handleCustomPayload(Lnet/minecraft/network/protocol/common/ClientboundCustomPayloadPacket;)V")
	private void automodpack$configConnect(ClientboundCustomPayloadPacket packet, Operation<Void> original) {
		if ((Object) this instanceof ClientConfigurationPacketListenerImpl && packet.payload() instanceof ConfigConnectPayload connect) {
			ClientConfigConnect.receive(this, minecraft, connect);
			return;
		}
		original.call(packet);
	}

	@WrapOperation(method = "onDisconnect", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientCommonPacketListenerImpl;createDisconnectScreen(Lnet/minecraft/network/DisconnectionDetails;)Lnet/minecraft/client/gui/screens/Screen;"))
	private Screen automodpack$keepScreen(ClientCommonPacketListenerImpl listener, DisconnectionDetails details, Operation<Screen> original) {
		Screen current = ScreenImpl.currentScreen();
		if (automodpack$intentionalDisconnect.getAndSet(false) && current != null) return current;
		return original.call(listener, details);
	}

	@Override
	public Connection automodpack$connection() {
		return connection;
	}

	@Override
	public void automodpack$markIntentionalDisconnect() {
		automodpack$intentionalDisconnect.set(true);
	}
}
/*?} else {*/
/*// No configuration phase before 1.20.2: an intentional no-op mixin.
@Mixin(Minecraft.class)
public abstract class ClientCommonPacketListenerMixin {}
*//*?}*/
