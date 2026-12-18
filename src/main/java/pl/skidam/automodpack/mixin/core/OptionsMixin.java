package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.Options;

import pl.skidam.automodpack.client.ClientOptionsReload;

/** Keeps option callbacks fired while AutoModpack reloads options from saving the partially loaded options back to disk. */
@Mixin(Options.class)
public abstract class OptionsMixin {
	@WrapMethod(method = "save")
	private void automodpack$skipSaveWhileReloading(Operation<Void> original) {
		if (!ClientOptionsReload.isReloading()) original.call();
	}
}
