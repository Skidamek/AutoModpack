package pl.skidam.automodpack.client;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;

import pl.skidam.automodpack.client.ui.screen.LeavingScreen;
import pl.skidam.automodpack_core.client.PackVisits;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.update.ClientStorage;

/** Unloads a visited pack when the connection to its server closes, and shows the wait once it is long enough to notice. */
public final class VisitedPackUnload {
	// An unload of 12 small mods takes about 2 seconds; one that is over sooner never flashes a screen.
	private static final long NOTICEABLE_MILLIS = 1000;
	private static final long RETRY_MILLIS = 250;
	private static final long WORLD_POLL_MILLIS = 50;

	private VisitedPackUnload() {}

	/** Runs on the network thread, for every way a joined connection ends. */
	public static void connectionClosed() {
		Minecraft minecraft = Minecraft.getInstance();
		// A closing game has no frames left to unload mods in; its next launch ends the visit.
		if (!minecraft.isRunning()) return;
		CompletableFuture<Void> worldLeft = worldLeft(minecraft);
		PackVisits.left(
				worldLeft, ClientStorage::current, LoaderServices.modpackLoader(),
				() -> minecraft.execute(SessionNoticeToasts::announcePending));
		worldLeft.thenRun(() -> showAfter(NOTICEABLE_MILLIS));
	}

	/** Leaving a world drops every task queued on the game thread, so no unload may queue one before the world is gone. */
	private static CompletableFuture<Void> worldLeft(Minecraft minecraft) {
		if (minecraft.level == null) return CompletableFuture.completedFuture(null);
		return CompletableFuture
				.runAsync(() -> {}, CompletableFuture.delayedExecutor(WORLD_POLL_MILLIS, TimeUnit.MILLISECONDS))
				.thenCompose(waited -> worldLeft(minecraft));
	}

	/** Only a menu the player waits in makes room: a kick reason stays until they click on, and a new join has its own screen. */
	private static void showAfter(long millis) {
		CompletableFuture.delayedExecutor(millis, TimeUnit.MILLISECONDS, Minecraft.getInstance()).execute(() -> {
			Optional<String> pack = PackVisits.unloading();
			if (pack.isEmpty()) return;
			Screen screen = ScreenImpl.currentScreen();
			if (screen instanceof TitleScreen || screen instanceof JoinMultiplayerScreen) {
				ScreenImpl.setScreen(new LeavingScreen(screen, pack.get(), () -> PackVisits.unloading().isPresent()));
			} else {
				showAfter(RETRY_MILLIS);
			}
		});
	}
}
