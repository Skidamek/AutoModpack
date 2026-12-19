package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
/*? if <1.19.2 {*/
/*import org.spongepowered.asm.mixin.gen.Invoker;
*//*?}*/

import net.minecraft.client.Minecraft;

/** Calls the pre-1.19.2 main-font switch when AutoModpack reloads a changed options.txt. */
@Mixin(Minecraft.class)
public interface MinecraftFontAccessor {
	/*? if <1.19.2 {*/
	/*@Invoker("selectMainFont")
	void automodpack$selectMainFont(boolean uniform);
	*//*?}*/
}
