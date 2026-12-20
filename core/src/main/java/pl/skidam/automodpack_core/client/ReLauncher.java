package pl.skidam.automodpack_core.client;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.utils.PlatformUtils;

public class ReLauncher {
	private static final Logger LOGGER = LogManager.getLogger(ReLauncher.class);

	private final RestartWindowText text;
	private final UpdateType updateType;
	private final Changelogs changelogs;

	public ReLauncher(UpdateType updateType) {
		this(updateType, null, null);
	}

	public ReLauncher(UpdateType updateType, Changelogs changelogs) {
		this(updateType, changelogs, null);
	}

	/** {@code text}: the preload window's own text; without it the window names the update type. */
	public ReLauncher(UpdateType updateType, Changelogs changelogs, RestartWindowText text) {
		this.updateType = updateType;
		this.changelogs = changelogs;
		this.text = text;
	}

	public final void restart(boolean shutdownInPreload) {
		if (Environment.isPrelaunching() && !shutdownInPreload) return;

		if (Environment.current().isClient()) {
			handleClientRestart();
		} else {
			handleServerRestart();
		}
	}

	private void handleClientRestart() {
		if (updateType != null && ScreenManager.hasScreen()) {
			ScreenManager.restart(updateType, changelogs);
		} else if (Environment.isPrelaunching()) {
			ProcessSignalIO.post("normal_stop"); // let crash assistant know
			if (canShowPreloadWindow()) {
				new Gui().open(
						PreloadText.withErrors(
								text != null ? text : PreloadText.restart(updateType), PreloadErrors.recorded()));
			} else {
				LOGGER.info("Please restart the game to apply updates!");
			}
			System.exit(0);
		}
	}

	private static boolean canShowPreloadWindow() {
		return shouldOpenPreloadWindow(
				PlatformUtils.operatingSystem(), System.getenv("DISPLAY"), System.getenv("WAYLAND_DISPLAY"),
				System.getProperty("automodpack.autotest.token"));
	}

	/**
	 * Forge and NeoForge early displays set {@code java.awt.headless=true} in the game JVM so AWT does not clash with
	 * GLFW, but {@link Gui#open} forks a fresh JVM that does not inherit that flag. Suppress the window only under
	 * autotests or on Linux sessions that genuinely have no display server.
	 */
	static boolean shouldOpenPreloadWindow(
			PlatformUtils.OperatingSystem os,
			String display,
			String waylandDisplay,
			String autotestToken) {
		if (autotestToken != null && !autotestToken.isBlank()) return false;
		if (os == PlatformUtils.OperatingSystem.WINDOWS || os == PlatformUtils.OperatingSystem.MACOS) return true;
		return (display != null && !display.isBlank()) || (waylandDisplay != null && !waylandDisplay.isBlank());
	}

	private void handleServerRestart() {
		LOGGER.info("Please restart the server to apply updates!");
		System.exit(0);
	}
}
