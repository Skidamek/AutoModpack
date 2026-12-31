package pl.skidam.automodpack_core.client;

import java.io.IOException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.WorkStatus;

/** The in-game screens of a run the player waits for, with the pack's waiting music. */
final class GameAcquisitionView implements AcquisitionView {
	private static final Logger LOGGER = LogManager.getLogger(GameAcquisitionView.class);

	private final ClientStorage storage;
	private final PackConnection connection;
	private final String modpackName;
	private final String waitingMusicSha1;
	private final String waitingMusicSha512;

	GameAcquisitionView(ClientStorage storage, PackConnection connection, SelectedModpackTarget target) {
		this.storage = storage;
		this.connection = connection;
		this.modpackName = target.flatTarget().modpackName;
		this.waitingMusicSha1 = target.document().waitingMusicSha1();
		this.waitingMusicSha512 = target.document().expectedSha512(this.waitingMusicSha1);
	}

	@Override
	public boolean facesPlayer() {
		return true;
	}

	@Override
	public void checking() {
		WorkStatus.phase(WorkStatus.Phase.CHECKING);
	}

	@Override
	public void downloading(DownloadView run, Runnable cancel) {
		try {
			WaitingMusic.start(connection.transport(), storage, waitingMusicSha1, waitingMusicSha512);
		} catch (IOException e) {
			LOGGER.debug("No transport for the waiting music", e);
		}
		WorkStatus.phase(WorkStatus.Phase.DOWNLOADING);
		ScreenManager.download(run, modpackName, cancel);
	}

	@Override
	public boolean canAskForFiles() {
		return ScreenManager.hasScreen();
	}

	@Override
	public void manualDownload(ManualDownloadView files, Runnable cancel) {
		ScreenManager.manualDownload(files, modpackName, cancel);
	}

	@Override
	public void manualDownloadDone(Runnable cancel) {
		ScreenManager.waiting(cancel);
	}

	@Override
	public void acquired(boolean downloaded) {
		WorkStatus.phase(WorkStatus.Phase.PREPARING);
	}
}
