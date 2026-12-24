package pl.skidam.automodpack.client.ui.versioned;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.network.chat.Component;

/** The one toast entry point; the toast manager accessor is renamed on every other version. */
public final class VersionedToasts {
	/** Receives every toast title and description; the test bridge installs its recorder. */
	public interface ShownListener {
		void shown(String title, String description);
	}

	private static volatile ShownListener shownListener;

	private VersionedToasts() {}

	public static void listenShown(ShownListener listener) {
		shownListener = listener;
	}

	/** Whether the game still draws its loading screen over everything, toasts included. */
	public static boolean loadingScreenVisible() {
		/*? if >=26.2 {*/
		return Minecraft.getInstance().gui.overlay() != null;
		/*?} else {*/
		/*return Minecraft.getInstance().getOverlay() != null;
		*//*?}*/
	}

	/** The mod's one failure toast shape. */
	public static void add(Component title, Component description) {
		ShownListener listener = shownListener;
		if (listener != null) {
			listener.shown(title == null ? "" : title.getString(), description == null ? "" : description.getString());
		}
		add(new SystemToast(SystemToast.SystemToastId.PACK_LOAD_FAILURE, title, description));
	}

	private static void add(Toast toast) {
		/*? if <1.21.3 {*/
		/*Minecraft.getInstance().getToasts().addToast(toast);
		*//*?} elif <26.2 {*/
		/*Minecraft.getInstance().getToastManager().addToast(toast);
		*//*?} else {*/
		Minecraft.getInstance().gui.toastManager().addToast(toast);
		/*?}*/
	}
}
