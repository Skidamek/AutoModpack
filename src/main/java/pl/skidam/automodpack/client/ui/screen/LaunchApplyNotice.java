package pl.skidam.automodpack.client.ui.screen;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.gui.screens.Screen;

/**
 * The title-screen door to the changelog of a launch apply the player has not been shown. The launch-apply state owns the
 * receipt; this class only remembers whether it already asked and opens the history the player clicked.
 */
public final class LaunchApplyNotice {
	private static final Logger LOGGER = LogManager.getLogger(LaunchApplyNotice.class);

	private static volatile String noticeModpackId;
	private static volatile boolean read;

	private LaunchApplyNotice() {}

	/** True while this session has a receipt to announce; reading it consumes nothing. */
	public static boolean pending() {
		return noticeModpackId() != null;
	}

	public static void open(Screen parent) {
		String pending = noticeModpackId();
		if (pending == null) return;
		noticeModpackId = null;
		new InstalledModpackController().openLaunchApplyHistory(parent, pending);
	}

	private static String noticeModpackId() {
		if (!read) {
			synchronized (LaunchApplyNotice.class) {
				if (!read) {
					try {
						noticeModpackId = new InstalledModpackController().workspace().unseenLaunchApplyModpackId();
					} catch (Exception e) {
						LOGGER.debug("Launch-apply notice is unavailable", e);
					}
					read = true;
				}
			}
		}
		return noticeModpackId;
	}

}
