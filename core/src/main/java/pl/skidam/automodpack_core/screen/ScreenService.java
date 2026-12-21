package pl.skidam.automodpack_core.screen;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;

public interface ScreenService {

	default void download(DownloadView download, String modpackName, Runnable onCancel) {}

	default void manualDownload(ManualDownloadView session, String modpackName, Runnable onCancel) {}

	default void changelog(Changelogs changelogs) {}

	default void restart(UpdateType updateType, Changelogs changelogs) {}

	default void restart(UpdateType updateType, Changelogs changelogs, LiveLoadStatus liveLoad, Runnable onContinue) {
		restart(updateType, changelogs);
	}

	default void completeWithoutRestart() {}

	default void welcome(ReviewPayload payload) {}

	default boolean preview(PreviewPayload payload) {
		return false;
	}

	default void history(HistoryViewRequest request) {}

	/**
	 * Shows a standard prompt built by {@link Prompts} and answers with the selected action id. The future completes
	 * with {@link Prompt#closeAnswer()} when the player leaves the prompt with Esc.
	 */
	default CompletableFuture<String> show(Prompt prompt) {
		return CompletableFuture.completedFuture(prompt.closeAnswer());
	}

	/** Runs a task on the client thread; headless adapters run it inline. */
	default void clientThread(Runnable task) {
		task.run();
	}

	/**
	 * Runs a task off the player thread and answers with its handle, so storage and network work never block the client
	 * thread and screens can cancel abandoned work. The headless adapter runs the task inline, keeping core tests
	 * deterministic.
	 */
	default Future<?> background(Runnable task) {
		task.run();
		return CompletableFuture.completedFuture(null);
	}

	/** Shows the preparing screen; {@code onCancel} runs when the player backs out with Esc. */
	default void waiting(Runnable onCancel) {}

	/**
	 * Ends the current wait/download episode and returns to the remembered parent. No-op when a successor already
	 * claimed the episode (restart, welcome, preview, failure) or no wait is showing - including when that successor
	 * is still waiting on the loading dwell. A wait cannot outlive the engine: {@code ModpackUpdater.close()} always
	 * calls this.
	 */
	default void restore() {}

	/**
	 * The screens the player interacted with in this flow are gone, e.g. a login torn down before its modpack sync;
	 * the remembered return target is dropped and later returns land on the neutral fallback until a new interactive
	 * screen shows.
	 */
	default void discardReturnTarget() {}

	/** Simple class name of the current screen, for logs. */
	default Optional<String> getScreenKind() {
		return Optional.empty();
	}
}
