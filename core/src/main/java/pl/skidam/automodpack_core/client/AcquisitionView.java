package pl.skidam.automodpack_core.client;

import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.ManualDownloadView;

/** Where one {@link Acquisition} run shows its work: nowhere, on the launch's loading screen, or on the game's screens. */
interface AcquisitionView {
	AcquisitionView SILENT = new AcquisitionView() {
	};

	/**
	 * Whether a player waits for this run. Their plan waits for the platforms' final answer, because a review must not
	 * change its verdict while it is read.
	 */
	default boolean facesPlayer() {
		return false;
	}

	default void checking() {}

	/** The run started, or a background one the player now waits for; {@code cancel} is their way out. */
	default void downloading(DownloadView run, Runnable cancel) {}

	default void progress(int done, int total) {}

	/** Whether somebody is there to download a file in a browser. */
	default boolean canAskForFiles() {
		return false;
	}

	/** Files only a browser can get; the run waits for them. */
	default void manualDownload(ManualDownloadView files, Runnable cancel) {}

	default void manualDownloadDone(Runnable cancel) {}

	/** Every object is in the store; {@code downloaded} is false when nothing had to be fetched. */
	default void acquired(boolean downloaded) {}

	/** The loading screen of the launch, which shows progress but takes no answers. */
	static AcquisitionView launch(PreloadProgress screen) {
		return new AcquisitionView() {
			@Override
			public void progress(int done, int total) {
				screen.progress("Downloading " + done + " / " + total, done, total);
			}

			@Override
			public void acquired(boolean downloaded) {
				if (downloaded) screen.stage("Applying updates...");
			}
		};
	}
}
