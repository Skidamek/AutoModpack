package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

/*? if >=1.19.2 {*/
import net.minecraft.client.gui.screens.worldselection.WorldOpenFlows;
/*?} else {*/
/*import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
*//*?}*/
/*? if <1.20.5 {*/
/*import net.minecraft.client.gui.screens.Screen;
*//*?}*/

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.WorldLoadGuard;

/**
 * Holds a singleplayer world open behind the world modpack warning before vanilla locks the world, reads its level
 * data, or shows its own backup prompts. 1.18.2 opens worlds straight from {@code Minecraft}; later versions route
 * every open through {@code WorldOpenFlows}.
 */
/*? if >=1.19.2 {*/
@Mixin(WorldOpenFlows.class)
/*?} else {*/
/*@Mixin(Minecraft.class)
*//*?}*/
public abstract class WorldOpenMixin {
	/*? if >=1.20.5 {*/
	@WrapMethod(method = "openWorld")
	private void automodpack$guardWorldOpen(String levelId, Runnable onCancel, Operation<Void> original) {
		if (WorldLoadGuard.interceptOpen(levelId, ScreenImpl.getScreen(), onCancel,
				() -> original.call(levelId, onCancel))) {
			return;
		}
		original.call(levelId, onCancel);
	}
	/*?} elif >=1.19.2 {*/
	/*@WrapMethod(method = "loadLevel")
	private void automodpack$guardWorldOpen(Screen lastScreen, String levelId, Operation<Void> original) {
		if (WorldLoadGuard.interceptOpen(levelId, lastScreen, () -> ScreenImpl.setScreen(lastScreen),
				() -> original.call(lastScreen, levelId))) {
			return;
		}
		original.call(lastScreen, levelId);
	}
	*//*?} else {*/
	/*@WrapMethod(method = "loadLevel")
	private void automodpack$guardWorldOpen(String levelId, Operation<Void> original) {
		Screen worlds = new SelectWorldScreen(new TitleScreen());
		if (WorldLoadGuard.interceptOpen(levelId, worlds, () -> ScreenImpl.setScreen(worlds),
				() -> original.call(levelId))) {
			return;
		}
		original.call(levelId);
	}
	*//*?}*/
}
