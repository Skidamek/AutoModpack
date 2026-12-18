package pl.skidam.automodpack.mixin.core;

import java.util.concurrent.CompletableFuture;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack.client.ClientOptionsReload;

/** Keeps an option callback from triggering a resource reload while AutoModpack reloads options from options.txt. */
@Mixin(Minecraft.class)
public abstract class MinecraftOptionsMixin {
	@WrapMethod(method = "reloadResourcePacks()Ljava/util/concurrent/CompletableFuture;")
	private CompletableFuture<Void> automodpack$skipReloadWhileReloadingOptions(
			Operation<CompletableFuture<Void>> original) {
		if (ClientOptionsReload.isReloading()) return CompletableFuture.completedFuture(null);
		return original.call();
	}
}
