package pl.skidam.automodpack.client.autotest;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.gui.screens.TitleScreen;

import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack.client.ui.widget.Countdown;

/** Wiring for the autotest bridge: lifecycle signals, shared state and delegation to transport, capture and UI driver. */
public final class AutoTestBridge {
	static final Logger LOGGER = LogManager.getLogger(AutoTestBridge.class);

	private static final AtomicBoolean STARTED = new AtomicBoolean(false);
	private static volatile Path bridgeDir;
	private static final AtomicInteger SERVER_PORT = new AtomicInteger(0);
	private static final AtomicBoolean CLIENT_READY = new AtomicBoolean(false);
	private static final AtomicBoolean RELOAD_FINISHED = new AtomicBoolean(false);
	private static final AtomicInteger RELOAD_COUNT = new AtomicInteger();

	public static void markReloadFinished() {
		RELOAD_FINISHED.set(true);
		RELOAD_COUNT.incrementAndGet();
		onClientReady();
	}

	public static void start() {
		if (!STARTED.compareAndSet(false, true)) return;
		if (Boolean.getBoolean("automodpack.autotest.fastTimers")) Countdown.enableFastTimers();
		String token = System.getProperty("automodpack.autotest.token", "");
		String gameDir = System.getProperty("automodpack.autotest.gamedir", "");
		if (token.isBlank() || gameDir.isBlank()) {
			LOGGER.warn("AutoModpack bridge disabled: token is '{}', gamedir is '{}'", token, gameDir);
			return;
		}

		VersionedToasts.listenShown(AutoTestCapture::recordToast);
		VersionedScreen.listenHeaderCuts(AutoTestCapture::recordHeaderCut);

		int requestedPort = Integer.getInteger("automodpack.autotest.port", 0);
		Thread socketThread = new Thread(
				() -> AutoTestTransport.runSocketServer(Path.of(gameDir), token, requestedPort),
				"AutoModpackBridgeSocket");
		socketThread.setDaemon(true);
		socketThread.start();

		Thread fileThread = new Thread(
				() -> AutoTestTransport.runFileFallback(Path.of(gameDir), token), "AutoModpackBridge");
		fileThread.setDaemon(true);
		fileThread.start();

		// Fallback in case the reload-finished mixin fires before the title screen is shown.
		Thread waiter = new Thread(() -> {
			while (!CLIENT_READY.get()) {
				try {
					Thread.sleep(50);
					if (AutoTestUiDriver.currentScreen() instanceof TitleScreen && RELOAD_FINISHED.get()) {
						onClientReady();
						return;
					}
				} catch (Exception ignored) {
					// Keep polling until the client is ready.
				}
			}
		}, "AutoModpackReadyWaiter");
		waiter.setDaemon(true);
		waiter.start();
	}

	public static void onClientReady() {
		CLIENT_READY.set(true);
		AutoTestTransport.publishReadyState();
	}

	public static void onFrameRendered() {
		AutoTestCapture.onFrameRendered();
	}

	static Path bridgeDir() {
		return bridgeDir;
	}

	static void bridgeDir(Path dir) {
		bridgeDir = dir;
	}

	static int serverPort() {
		return SERVER_PORT.get();
	}

	static void serverPort(int port) {
		SERVER_PORT.set(port);
	}

	static boolean clientReady() {
		return CLIENT_READY.get();
	}

	static boolean reloadFinished() {
		return RELOAD_FINISHED.get();
	}

	static int reloadCount() {
		return RELOAD_COUNT.get();
	}
}
