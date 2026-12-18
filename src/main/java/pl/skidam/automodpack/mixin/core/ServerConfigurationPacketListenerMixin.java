package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

/*? if >=1.20.2 {*/
import java.util.Queue;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.authlib.GameProfile;

import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;

import pl.skidam.automodpack.networking.content.ConfigConnectPayload;
import pl.skidam.automodpack.networking.server.ModdedClientFlag;
import pl.skidam.automodpack.networking.server.ServerConfigSyncReceiver;
import pl.skidam.automodpack.networking.server.ServerConfigSyncTask;
/*?} else {*/
/*import net.minecraft.server.MinecraftServer;
*//*?}*/

/*? if >=1.20.2 {*/
@Mixin(value = ServerConfigurationPacketListenerImpl.class, priority = 300)
public abstract class ServerConfigurationPacketListenerMixin extends ServerCommonPacketListenerImpl
		implements ServerConfigSyncReceiver {
	@Shadow
	@Final
	private Queue<ConfigurationTask> configurationTasks;
	@Shadow
	private ConfigurationTask currentTask;

	protected ServerConfigurationPacketListenerMixin() {
		super(null, null, null);
	}

	@Shadow
	protected abstract GameProfile playerProfile();

	@Shadow
	public abstract void returnToWorld();

	@Shadow
	protected abstract void startNextTask();

	@Shadow
	protected abstract void finishCurrentTask(ConfigurationTask.Type type);

	@Inject(method = "<init>", at = @At("RETURN"))
	private void automodpack$startPendingSync(CallbackInfo ci) {
		if (!((ModdedClientFlag) this.connection).automodpack$consumePendingConfigSync()) return;
		this.configurationTasks.add(
				new ServerConfigSyncTask(
						this.server, this.connection, this.playerProfile(), this::disconnect, () -> {
							this.finishCurrentTask(ServerConfigSyncTask.TYPE);
							this.returnToWorld();
						}));
		// Defer until after handleConfigurationAcknowledged finishes setupInboundProtocol for this listener.
		this.server.execute(() -> {
			if (this.connection.isConnected()) this.startNextTask();
		});
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void automodpack$tickSyncTimeout(CallbackInfo ci) {
		if (this.currentTask instanceof ServerConfigSyncTask syncTask) {
			syncTask.tickTimeout();
		}
	}

	@Override
	public void automodpack$handleConfigConnect(ConfigConnectPayload payload) {
		if (this.currentTask instanceof ServerConfigSyncTask syncTask) {
			syncTask.handleResponse(payload);
		}
	}
}
/*?} else {*/
/*// No ServerConfigurationPacketListenerImpl before 1.20.2: an intentional no-op mixin.
@Mixin(MinecraftServer.class)
public abstract class ServerConfigurationPacketListenerMixin {}
*//*?}*/
