package pl.skidam.automodpack_core.client;

import java.awt.*;
import java.awt.GraphicsEnvironment;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.client.compat.crashassistant.ProcessSignalIO;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.screen.UpdateType;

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

		boolean isClient = Environment.current().isClient();
		boolean isHeadless = GraphicsEnvironment.isHeadless();

		if (isClient) {
			handleClientRestart(isHeadless);
		} else {
			handleServerRestart();
		}
	}

	private void handleClientRestart(boolean isHeadless) {
		if (updateType != null && ScreenManager.hasScreen()) {
			ScreenManager.restart(updateType, changelogs);
		} else if (Environment.isPrelaunching()) {
			ProcessSignalIO.post("normal_stop"); // let crash assistant know
			if (isHeadless) LOGGER.info("Please restart the game to apply updates!");
			else if (!GraphicsEnvironment.isHeadless()) new Gui().open(PreloadText.withErrors(text != null ? text : PreloadText.restart(updateType), PreloadErrors.recorded()));
			System.exit(0);
		}
	}

	private void handleServerRestart() {
		LOGGER.info("Please restart the server to apply updates!");
		System.exit(0);
	}
}
