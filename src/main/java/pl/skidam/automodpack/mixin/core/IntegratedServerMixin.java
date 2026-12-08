package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.server.IntegratedServer;
import net.minecraft.world.level.storage.LevelResource;

import pl.skidam.automodpack.client.WorldLoadGuard;

/**
 * Stamps a singleplayer world with the active modpack once its integrated server has started, which covers opened,
 * newly created, and recreated worlds alike.
 */
@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMixin {
	@WrapMethod(method = "initServer")
	private boolean automodpack$stampWorld(Operation<Boolean> original) {
		boolean started = original.call();
		if (started) {
			WorldLoadGuard.recordIntegratedWorld(((IntegratedServer) (Object) this).getWorldPath(LevelResource.ROOT));
		}
		return started;
	}
}
