package pl.skidam.automodpack.mixin.core;

import org.spongepowered.asm.mixin.Mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.SessionNoticeToasts;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;

/**
 * The first place preload notices, such as a pack updated or skipped while starting, reach the player as toasts. Up to
 * 1.20.1 this screen opens under the loading screen, before the language is there, so they wait until that is gone.
 */
@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {

	protected TitleScreenMixin(Component title) {
		super(title);
	}

	@WrapMethod(method = "tick")
	private void automodpack$announcePending(Operation<Void> original) {
		original.call();
		if (!VersionedToasts.loadingScreenVisible()) SessionNoticeToasts.announcePending();
	}
}
