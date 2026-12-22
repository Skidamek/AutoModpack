package pl.skidam.automodpack.mixin.core;

import java.util.concurrent.atomic.AtomicBoolean;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;

import net.minecraft.client.Minecraft;
/*? if >=26.2 {*/
import net.minecraft.client.gui.Gui;
/*?}*/
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientHandshakePacketListenerImpl;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.login.ClientboundCustomQueryPacket;
/*? if >=26.4 {*/
import net.minecraft.network.protocol.login.ClientboundSetupCompressionPacket;
/*?} else {*/
/*import net.minecraft.network.protocol.login.ClientboundLoginCompressionPacket;
*//*?}*/
/*? if >=1.21.4 {*/
import net.minecraft.network.protocol.login.ClientboundLoginFinishedPacket;
/*?} else {*/
/*import net.minecraft.network.protocol.login.ClientboundGameProfilePacket;
*//*?}*/

import pl.skidam.automodpack.client.ClientOptionsReload;
import pl.skidam.automodpack.networking.ModPackets;
import pl.skidam.automodpack.networking.client.ClientLoginNetworkAddon;
import pl.skidam.automodpack.networking.client.JoinListener;
import pl.skidam.automodpack.networking.client.JoinedConnection;
import pl.skidam.automodpack.networking.packet.CrossVersionProbe;
import pl.skidam.automodpack.networking.packet.JoinAdapter;

@Mixin(value = ClientHandshakePacketListenerImpl.class, priority = 300)
public class ClientLoginNetworkHandlerMixin implements JoinListener {
	@Shadow
	@Final
	private Minecraft minecraft;
	@Shadow
	@Final
	private Connection connection;
	@Unique
	private ClientLoginNetworkAddon autoModpack$addon;
	@Unique
	private final AtomicBoolean autoModpack$intentionalDisconnect = new AtomicBoolean();
	@Unique
	private final AtomicBoolean autoModpack$selfCheckFired = new AtomicBoolean();

	@Inject(method = "<init>", at = @At("RETURN"))
	private void initAddon(CallbackInfo ci) {
		ClientOptionsReload.loginStarted();
		((JoinedConnection) this.connection).automodpack$joining();
		this.autoModpack$addon = new ClientLoginNetworkAddon((ClientHandshakePacketListenerImpl) (Object) this, this.minecraft);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void autoModpack$optionsConnectionClosed(CallbackInfo ci) {
		ClientOptionsReload.connectionClosed();
	}

	@WrapMethod(method = "handleCustomQuery")
	private void handleQueryRequest(ClientboundCustomQueryPacket packet, Operation<Void> original) {
		if (this.autoModpack$addon == null || !this.autoModpack$addon.handlePacket(packet)) original.call(packet);
	}

	/*? if >=26.4 {*/
	@WrapMethod(method = "handleCompression")
	private void autoModpack$selfCheckOnCompression(ClientboundSetupCompressionPacket packet, Operation<Void> original) {
		autoModpack$selfCheck();
		original.call(packet);
	}
	/*?} else {*/
	/*@WrapMethod(method = "handleCompression")
	private void autoModpack$selfCheckOnCompression(ClientboundLoginCompressionPacket packet, Operation<Void> original) {
		autoModpack$selfCheck();
		original.call(packet);
	}
	*//*?}*/

	/*? if >=1.21.4 {*/
	@WrapMethod(method = "handleLoginFinished")
	private void autoModpack$selfCheckOnLoginSuccess(ClientboundLoginFinishedPacket packet, Operation<Void> original) {
		autoModpack$selfCheck();
		original.call(packet);
	}
	/*?} else {*/
	/*@WrapMethod(method = "handleGameProfile")
	private void autoModpack$selfCheckOnLoginSuccess(ClientboundGameProfilePacket packet, Operation<Void> original) {
		autoModpack$selfCheck();
		original.call(packet);
	}
	*//*?}*/

	/*
	 * Compression is the verdict point of the join: our addon holds the server's login and exchanges every query
	 * before the login finaliser sends compression (see ServerLoginNetworkHandlerMixin), so a compression packet
	 * means our queries either all arrived or all got swallowed. Login finished covers servers that never send one.
	 */
	@Unique
	private void autoModpack$selfCheck() {
		if (ModPackets.loginQueryArrived() || !autoModpack$selfCheckFired.compareAndSet(false, true)) return;
		JoinAdapter.selfCheck(this);
	}

	@Override
	public Connection automodpack$connection() {
		return connection;
	}

	@Override
	public void automodpack$markIntentionalDisconnect() {
		autoModpack$intentionalDisconnect.set(true);
	}

	/*? if >=26.2 {*/
	@WrapWithCondition(method = "onDisconnect", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Gui;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
	private boolean autoModpack$suppressIntentionalDisconnectScreen(Gui gui, Screen screen) {
		if (autoModpack$intentionalDisconnect.getAndSet(false)) return false;
		CrossVersionProbe.onDisconnectScreen(screen);
		return true;
	}
	/*?} else {*/
	/*@WrapWithCondition(method = "onDisconnect", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
	private boolean autoModpack$suppressIntentionalDisconnectScreen(Minecraft minecraft, Screen screen) {
		if (autoModpack$intentionalDisconnect.getAndSet(false)) return false;
		CrossVersionProbe.onDisconnectScreen(screen);
		return true;
	}
	*//*?}*/
}
