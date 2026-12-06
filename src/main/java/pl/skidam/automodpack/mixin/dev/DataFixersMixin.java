package pl.skidam.automodpack.mixin.dev;

import org.spongepowered.asm.mixin.Mixin;

import net.minecraft.util.datafix.DataFixers;

/*? if <1.20 {*/
/*import java.util.concurrent.Executor;

import org.spongepowered.asm.mixin.injection.At;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DataFixer;
import com.mojang.datafixers.DataFixerBuilder;
*//*?}*/

/**
 * Before 1.20 every JVM optimizes all DataFixerUpper rules at boot on every core: 1.18.2 smoke and gate on both loaders
 * burned 32 CPU-minutes with it and 2.5 without. Test worlds never need an upgrade, so the tasks are dropped.
 */
@Mixin(DataFixers.class)
public class DataFixersMixin {
	/*? if <1.19 {*/
	/*@WrapOperation(method = "createFixerUpper", at = @At(value = "INVOKE", target = "Lcom/mojang/datafixers/DataFixerBuilder;build(Ljava/util/concurrent/Executor;)Lcom/mojang/datafixers/DataFixer;", remap = false))
	private static DataFixer skipEagerOptimization(DataFixerBuilder builder, Executor executor, Operation<DataFixer> original) {
		return original.call(builder, (Executor) task -> {});
	}
	*//*?} elif <1.20 {*/
	/*@WrapOperation(method = "createFixerUpper", at = @At(value = "INVOKE", target = "Lcom/mojang/datafixers/DataFixerBuilder;buildOptimized(Ljava/util/concurrent/Executor;)Lcom/mojang/datafixers/DataFixer;", remap = false))
	private static DataFixer skipEagerOptimization(DataFixerBuilder builder, Executor executor, Operation<DataFixer> original) {
		return original.call(builder, (Executor) task -> {});
	}
	*//*?}*/
}
