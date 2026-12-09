package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
/*? if >=26.3 {*/
import net.minecraft.client.gui.screens.WorldOptionsScreen;
/*?} elif >=26.2 {*/
/*import net.minecraft.client.gui.screens.MultiplayerOptionsScreen;
*//*?} else {*/
/*import net.minecraft.client.gui.screens.ShareToLanScreen;
*//*?}*/
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.screen.HostingScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** Adds a quiet Modpack hosting entry point to Minecraft's Open to LAN screen, the one place players host or relay a pack. */
/*? if >=26.3 {*/
@Mixin(WorldOptionsScreen.class)
/*?} elif >=26.2 {*/
/*@Mixin(MultiplayerOptionsScreen.class)
*//*?} else {*/
/*@Mixin(ShareToLanScreen.class)
*//*?}*/
public abstract class ShareToLanScreenMixin extends Screen {

	protected ShareToLanScreenMixin(Component title) {
		super(title);
	}

	@Unique
	private Button automodpack$hostingButton;

	@WrapMethod(method = "init")
	private void automodpack$addHostingButton(Operation<Void> original) {
		original.call();
		Component label = VersionedText.text("automodpack.hosting.button");
		automodpack$hostingButton = VersionedScreen.buttonWidget(0, 8, 20, 20, label, press -> ScreenImpl.setScreen(new HostingScreen(this)));
		automodpack$placeHostingButton();
		addRenderableWidget(automodpack$hostingButton);
	}

	/*? if >=26.2 {*/
	// These option screens resize by repositioning their layout instead of running init again.
	@WrapMethod(method = "repositionElements")
	private void automodpack$repositionHostingButton(Operation<Void> original) {
		original.call();
		automodpack$placeHostingButton();
	}
	/*?}*/

	/**
	 * The button is the only way into hosting, so it never hides: it widens into the space beside the title when there
	 * is room and otherwise keeps just its label's width, always 4px from the right edge.
	 */
	@Unique
	private void automodpack$placeHostingButton() {
		if (automodpack$hostingButton == null) return;
		int titleRight = (width + this.font.width(this.title)) / 2;
		int besideTitle = width - titleRight - 8;
		int buttonWidth = Math.max(this.font.width(automodpack$hostingButton.getMessage()) + 16, Math.min(114, besideTitle));
		automodpack$hostingButton.setWidth(buttonWidth);
		VersionedScreen.positionWidget(automodpack$hostingButton, width - buttonWidth - 4, 8);
	}
}
