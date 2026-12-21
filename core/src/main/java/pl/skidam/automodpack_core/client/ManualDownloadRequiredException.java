package pl.skidam.automodpack_core.client;

import java.io.IOException;

/** Everything else is acquired, but these files only download in a browser and no screen is open to ask the player. */
final class ManualDownloadRequiredException extends IOException {
	private static final long serialVersionUID = 1L;

	ManualDownloadRequiredException(int files) {
		super(files + " files must be downloaded in a browser from CurseForge");
	}
}
