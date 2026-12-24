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
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;

import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import pl.skidam.automodpack.client.ClientOptionsReload;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.networking.client.ClientConfigConnect;
import pl.skidam.automodpack.networking.client.ClientLiveSync;
import pl.skidam.automodpack.networking.client.JoinListener;
import pl.skidam.automodpack.networking.client.ServerScreenClient;
import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.content.LiveSyncPayload;
import pl.skidam.automodpack.networking.content.ServerScreenPayload;
import pl.skidam.automodpack_core.protocol.PeerLinks;
/*?} else {*/
/*import net.minecraft.network.FriendlyByteBuf;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import pl.skidam.automodpack.client.ClientOptionsReload;
import pl.skidam.automodpack.networking.LiveSyncChannels;
import pl.skidam.automodpack.networking.client.ClientLiveSync;
import pl.skidam.automodpack.networking.client.ServerScreenClient;
import pl.skidam.automodpack_core.protocol.PeerLinks;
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
		if ((Object) this instanceof ClientPacketListener && packet.payload() instanceof LiveSyncPayload live) {
			ClientLiveSync.receive(connection, live.data());
			return;
		}
		if ((Object) this instanceof ClientPacketListener && packet.payload() instanceof ServerScreenPayload screen) {
			ServerScreenClient.receive(screen.data());
			return;
		}
		original.call(packet);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void automodpack$optionsConnectionClosed(CallbackInfo ci) {
		ClientOptionsReload.connectionClosed();
		if ((Object) this instanceof ClientPacketListener) PeerLinks.close();
	}

	@WrapOperation(method = "onDisconnect", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientCommonPacketListenerImpl;createDisconnectScreen(Lnet/minecraft/network/DisconnectionDetails;)Lnet/minecraft/client/gui/screens/Screen;"))
	private Screen automodpack$keepScreen(ClientCommonPacketListenerImpl listener, DisconnectionDetails details, Operation<Screen> original) {
		ClientLiveSync.clear();
		ServerScreenClient.clear();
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
/*@Mixin(value = ClientPacketListener.class, priority = 300)
public abstract class ClientCommonPacketListenerMixin {
	@Shadow
	@Final
	private Connection connection;

	@WrapMethod(method = "handleCustomPayload")
	private void automodpack$liveSync(ClientboundCustomPayloadPacket packet, Operation<Void> original) {
		if (LiveSyncChannels.LIVE_SYNC.equals(packet.getIdentifier())) {
			ClientLiveSync.receive(connection, packet.getData());
			return;
		}
		if (LiveSyncChannels.SERVER_SCREEN.equals(packet.getIdentifier())) {
			FriendlyByteBuf data = packet.getData();
			byte[] bytes = new byte[data.readableBytes()];
			data.getBytes(data.readerIndex(), bytes);
			ServerScreenClient.receive(bytes);
			return;
		}
		original.call(packet);
	}

	@Inject(method = "onDisconnect", at = @At("HEAD"))
	private void automodpack$optionsConnectionClosed(CallbackInfo ci) {
		ClientOptionsReload.connectionClosed();
		PeerLinks.close();
	}

	@WrapMethod(method = "onDisconnect")
	private void automodpack$clearLiveSync(Component reason, Operation<Void> original) {
		ClientLiveSync.clear();
		ServerScreenClient.clear();
		original.call(reason);
	}
}
*//*?}*/
