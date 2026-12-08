package pl.skidam.automodpack.client.ui.versioned;

import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack_core.screen.ScreenManager;

/**
 * The screen-scoped background runner and the deferred busy indicator: the task counter, the closed
 * guard that drops deliveries after removal, and the pause before the busy line appears.
 */
final class ScreenTasks {
	private static final long BUSY_DEFER_MILLIS = 500L;

	/** True from {@link #close()} until the next {@link #reopen()}; task deliveries are dropped while it is set. */
	private boolean closed;
	private int tasksInFlight;

	private boolean busyPending;
	private boolean busyShown;
	private long busyStartedAt;

	/** A screen can come back after a temporary replacement, so init reopens a lifecycle the close hook had closed. */
	void reopen() {
		closed = false;
	}

	void close() {
		closed = true;
	}

	boolean isClosed() {
		return closed;
	}

	boolean busy() {
		return tasksInFlight > 0;
	}

	/**
	 * Runs {@code work} off the player thread and delivers its result on the client thread, only while the screen is
	 * still open. The background work itself always finishes, so a write started just before closing is never lost.
	 */
	<T> Future<?> task(Callable<T> work, Consumer<T> onResult, Consumer<Throwable> onError) {
		tasksInFlight++;
		try {
			return ScreenManager.background(() -> {
				T result;
				try {
					result = work.call();
				} catch (Throwable failure) {
					deliver(() -> onError.accept(failure));
					return;
				}
				deliver(() -> onResult.accept(result));
			});
		} catch (RuntimeException rejected) {
			// The executor refused the work, so nothing will ever deliver and clear the counter.
			tasksInFlight--;
			throw rejected;
		}
	}

	/**
	 * Runs work off the player thread for a controller or helper that has no screen lifecycle of its own. Unlike
	 * {@link #task}, nobody is waiting on a result: the block owns its own client-thread delivery, and an escaped
	 * failure is logged instead of disappearing into the executor.
	 */
	static Future<?> background(Runnable work, Consumer<Throwable> onFailure) {
		return ScreenManager.background(() -> {
			try {
				work.run();
			} catch (Throwable failure) {
				onFailure.accept(failure);
			}
		});
	}

	private void deliver(Runnable delivery) {
		ScreenManager.clientThread(() -> {
			if (tasksInFlight > 0) tasksInFlight--;
			if (closed) return;
			delivery.run();
		});
	}

	void beginBusy() {
		busyPending = true;
		busyShown = false;
		busyStartedAt = System.currentTimeMillis();
	}

	void endBusy() {
		busyPending = false;
		busyShown = false;
	}

	boolean isBusy() {
		return busyPending;
	}

	boolean isBusyVisible() {
		return busyShown;
	}

	/** Advances the deferred busy timer; calls {@code onVisible} once when the indicator crosses 500ms. */
	void tickBusy(Runnable onVisible) {
		if (!busyPending || busyShown || System.currentTimeMillis() - busyStartedAt < BUSY_DEFER_MILLIS) return;
		busyShown = true;
		if (onVisible != null) onVisible.run();
	}

	/** Draws a calm, fixed-position animated busy indicator without shifting any widgets or scroll content. */
	void drawBusyStatus(VersionedMatrices matrices, Font font, int width, int y) {
		if (!busyShown) return;
		int dots = (int) (((System.currentTimeMillis() - busyStartedAt) / 350L) % 3L) + 1;
		// Frame-rate path: strip the catalog's trailing dots without compiling a regex every frame.
		String base = VersionedText.str("automodpack.packDetails.working");
		int end = base.length();
		while (end > 0 && base.charAt(end - 1) == '.') end--;
		if (end != base.length()) base = base.substring(0, end);
		String text = base + ".".repeat(dots);
		VersionedScreen.drawCenteredTextWithShadow(
				matrices, font, VersionedText.literal(text).withStyle(ChatFormatting.YELLOW), width / 2, y,
				TextColors.WHITE);
	}
}
