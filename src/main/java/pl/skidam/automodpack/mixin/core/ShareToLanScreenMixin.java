package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
/*? if >=26.2 {*/
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.llamalad7.mixinextras.sugar.Local;
/*?} else {*/
/*import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
*//*?}*/

import net.minecraft.client.gui.components.Button;
/*? if >=26.3 {*/
import net.minecraft.client.gui.layouts.GridLayout;
/*?} elif >=26.2 {*/
/*import net.minecraft.client.gui.layouts.LinearLayout;
*//*?}*/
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

/** Adds Modpack sharing to the multiplayer options of Minecraft's Open to LAN screen, the one place players host or relay a pack. */
/*? if >=26.3 {*/
@Mixin(WorldOptionsScreen.class)
/*?} elif >=26.2 {*/
/*@Mixin(MultiplayerOptionsScreen.class)
*//*?} else {*/
/*@Mixin(ShareToLanScreen.class)
*//*?}*/
public abstract class ShareToLanScreenMixin extends Screen {
	/** Vanilla's option button width on this screen. */
	@Unique
	private static final int AUTOMODPACK$BUTTON_WIDTH = 150;

	protected ShareToLanScreenMixin(Component title) {
		super(title);
	}

	@Unique
	private Button automodpack$sharingButton(int x, int y, int width) {
		return VersionedScreen.buttonWidget(x, y, width, 20, VersionedText.text("automodpack.hosting.button"), press -> ScreenImpl.setScreen(new HostingScreen(this)));
	}

	/*? if >=26.3 {*/
	// Right after vanilla adds the LAN and port row: at the end of this scrolling list it would start out of sight.
	@Inject(method = "multiplayerOptions", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/WorldOptionsScreen;updatePortControlsState()V"))
	private void automodpack$addSharingButton(CallbackInfo ci, @Local GridLayout.RowHelper rows) {
		rows.addChild(automodpack$sharingButton(0, 0, 308), 2);
	}
	/*?} elif >=26.2 {*/
	/*// The footer is built right after the last option, and the first layout in the method is the options column.
	@Inject(method = "init", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/layouts/HeaderAndFooterLayout;addToFooter(Lnet/minecraft/client/gui/layouts/LayoutElement;)Lnet/minecraft/client/gui/layouts/LayoutElement;"))
	private void automodpack$addSharingButton(CallbackInfo ci, @Local(ordinal = 0) LinearLayout options) {
		options.addChild(automodpack$sharingButton(0, 0, AUTOMODPACK$BUTTON_WIDTH));
	}
	*//*?} else {*/
	/*@WrapMethod(method = "init")
	private void automodpack$addSharingButton(Operation<Void> original) {
		original.call();
		addRenderableWidget(automodpack$sharingButton((width - AUTOMODPACK$BUTTON_WIDTH) / 2, automodpack$sharingButtonY(), AUTOMODPACK$BUTTON_WIDTH));
	}

	/^* Under the last vanilla option, and on the shortest window (240) still clear of the footer buttons at height - 28. ^/
	@Unique
	private int automodpack$sharingButtonY() {
		/^? if >=1.20.1 {^/
		return Math.min(192, height - 52);
		/^?} else {^/
		/^return 124;
		^//^?}^/
	}
	*//*?}*/
}
