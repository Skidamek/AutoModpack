package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.audio.AudioManager;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.client.WaitingMusic;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.DialogLayout;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.WorkStatus;

public class DownloadScreen extends VersionedScreen {
	private static final Logger LOGGER = LogManager.getLogger(DownloadScreen.class);

	private final InstalledModpackController controller = new InstalledModpackController();
	private DownloadView download;
	private String header;
	private Runnable onCancel;

	private boolean musicStarted = false;
	/** Null until the first frame, which shows the phase the work is in by then. */
	private WorkStatus.Phase visiblePhase;
	private long visibleSince;
	private long lastPhasePoll;
	private AbstractWidget cancelButton;
	// Title line to failed count of a running download, and header line to progress bar of the work status.
	private static final int DOWNLOAD_BLOCK = 141;
	private static final int STATUS_BLOCK = 73;
	private DialogLayout downloadDialog;
	private DialogLayout statusDialog;
	private VersionedIconButton musicButton;

	private String cachedStage = "0/0";
	private double cachedPercentage = 0.0;
	private String cachedSpeed = "0 B/s";
	private String cachedETA = "Calculating...";

	private long lastTextUpdate = 0;
	private static final long TEXT_UPDATE_INTERVAL = 100; // Update strings 10x per second

	public DownloadScreen(DownloadView download, String header, Runnable onCancel) {
		super(VersionedText.text("automodpack.download.title"));
		this.download = download;
		this.header = header;
		this.onCancel = onCancel;
	}

	/** Hands the still-visible wait screen the live download, so the staged view and the waiting music never restart. */
	public void attach(DownloadView download, String header, Runnable onCancel) {
		this.download = download;
		this.header = header;
		this.onCancel = onCancel;
		if (cancelButton != null) cancelButton.active = true;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow cancelRow = row(action("automodpack.cancel", this::onClose));
		downloadDialog = layoutDialog(0, DOWNLOAD_BLOCK, 0, cancelRow);
		statusDialog = layoutDialog(0, STATUS_BLOCK, 0, cancelRow);
		cancelButton = addActionAreaAt(downloadDialog.actionsTop(), cancelRow).get(0);

		// The music toggle is one square icon button 4px right of Cancel, the vanilla icon-button idiom.
		// No label on the button: the icon speaks and the tooltip names it - a text label inside a 20px button scissor-clips mid-word.
		musicButton = addRenderableWidget(
				iconButtonWidget(
						0, 0, ActionAreaLayout.BUTTON_HEIGHT, 16, button -> toggleMusic(), "music-note",
						VersionedText.text("automodpack.music.play")));
		placeButtons(downloadDialog);
	}

	/** The running download and the work status are different blocks, so the buttons follow whichever one shows. */
	private void placeButtons(DialogLayout dialog) {
		positionWidget(cancelButton, widgetX(cancelButton), dialog.actionsTop());
		positionWidget(
				musicButton, widgetX(cancelButton) + cancelButton.getWidth() + ActionAreaLayout.SEAM,
				dialog.actionsTop());
	}

	/** Unlike the details screen's preview, this choice is the player's real one and is remembered for the next download. */
	private void toggleMusic() {
		boolean play = !AudioManager.isMusicPlaying();
		if (play) AudioManager.playMusic();
		else AudioManager.stopMusic();
		controller.workspace().setMusicEnabled(play);
	}

	private void updateDownloadTexts() {
		long now = System.currentTimeMillis();
		if (now - lastTextUpdate < TEXT_UPDATE_INTERVAL) return;
		lastTextUpdate = now;
		cachedStage = download.getStage();
		cachedPercentage = download.getPrecisePercentage();
		cachedSpeed = ByteFormat.formatSpeed(download.getDownloadSpeed());
		cachedETA = ByteFormat.formatETA(download.getETA());
	}

	private void line(VersionedMatrices matrices, Component text, int y, ChatFormatting style) {
		matrices.centeredText(text.copy().withStyle(style), this.width / 2, y);
	}

	private void drawHeader(VersionedMatrices matrices, int y) {
		line(
				matrices, VersionedText.literal(UiText.truncateToWidth(this.font, header, dialogWidth())), y,
				ChatFormatting.BOLD);
	}

	private void drawDownloadingFiles(VersionedMatrices matrices, int top) {
		List<String> names = download.downloadingNames();
		if (names.isEmpty()) return;
		line(matrices, VersionedText.text("automodpack.download.downloading"), top + 16, ChatFormatting.BOLD);
		int shown = Math.min(3, names.size());
		int y = top + 30;
		for (String name : names.subList(0, shown)) {
			String cut = UiText.truncateToWidth(this.font, name, Math.max(1, dialogWidth() - 20));
			line(matrices, VersionedText.literal(cut), y, ChatFormatting.GRAY);
			y += 10;
		}
		if (names.size() > shown) {
			Component more = VersionedText.text("automodpack.download.moreFiles", names.size() - shown);
			line(matrices, more, y, ChatFormatting.GRAY);
		}
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		AudioManager.updateVolume();
		if (download != null && download.isRunning()) {
			placeButtons(downloadDialog);
			drawDownload(matrices, downloadDialog.bodyTop());
		} else {
			placeButtons(statusDialog);
			drawWorkStatus(matrices);
			cancelButton.active = cancellablePhase() && (download == null || !download.isCancelled());
		}
		checkAndStartMusic();
		updateMusicButton();
	}

	private void drawDownload(VersionedMatrices matrices, int top) {
		updateDownloadTexts();
		drawHeader(matrices, top);
		drawDownloadingFiles(matrices, top);
		boolean complete = cachedPercentage >= 99.9;
		if (complete) {
			line(matrices, VersionedText.text("automodpack.download.saving"), top + 76, ChatFormatting.GRAY);
			line(matrices, VersionedText.text("automodpack.download.savingDetail"), top + 92, ChatFormatting.GRAY);
		} else {
			MutableComponent files = VersionedText.text("automodpack.download.files", cachedStage);
			line(matrices, files.append(" · " + (int) cachedPercentage + "%"), top + 76, ChatFormatting.WHITE);
			if (!"-1".equals(cachedETA)) {
				line(
						matrices, VersionedText.text("automodpack.download.eta", cachedETA), top + 92,
						ChatFormatting.WHITE);
			}
		}
		// The same bar as the work status below, so the screen keeps one bar size through every phase.
		ProgressBar.draw(matrices, this.width / 2, top + 104, cachedPercentage * 0.01);
		if (!complete) {
			Component speed = "-1".equals(cachedSpeed) ? VersionedText.text("automodpack.download.calculating")
					: VersionedText.literal(cachedSpeed);
			line(matrices, speed, top + 120, ChatFormatting.WHITE);
		}
		if (download.failed() > 0) {
			Component failed = VersionedText.text("automodpack.download.failedCount", download.failed());
			matrices.centeredText(failed, this.width / 2, top + 132, TextColors.GRAY);
		}
		cancelButton.active = !complete && !download.isCancelled();
	}

	private void drawWorkStatus(VersionedMatrices matrices) {
		updateVisiblePhase();
		int center = this.width / 2;
		int titleY = statusDialog.bodyTop() + 14;
		String phase = visiblePhase.name().toLowerCase(Locale.ROOT);
		if (!header.isBlank()) drawHeader(matrices, titleY - 14);
		line(matrices, VersionedText.text("automodpack.progress.title"), titleY, ChatFormatting.BOLD);
		line(matrices, VersionedText.text("automodpack.progress." + phase), titleY + 16, ChatFormatting.GRAY);
		line(matrices, VersionedText.text("automodpack.progress.detail." + phase), titleY + 27, ChatFormatting.GRAY);
		long total = WorkStatus.total();
		long completed = WorkStatus.completed();
		if (total <= 0) {
			ProgressBar.drawMoving(matrices, center, titleY + 54);
			return;
		}
		Component count = VersionedText.text("automodpack.progress.count", Math.min(completed, total), total);
		line(matrices, count, titleY + 40, ChatFormatting.GRAY);
		ProgressBar.draw(matrices, center, titleY + 54, (double) completed / total);
	}

	/** The engine's phase can change faster than a player reads it; hold each label long enough to be seen. */
	private void updateVisiblePhase() {
		long now = System.currentTimeMillis();
		if (now - lastPhasePoll < 250) return;
		lastPhasePoll = now;
		WorkStatus.Phase next = WorkStatus.phase();
		if (next == visiblePhase || visiblePhase != null && now - visibleSince < 350) return;
		visiblePhase = next;
		visibleSince = now;
	}

	private boolean cancellablePhase() {
		if (download != null && download.isRunning()) return true;
		// The shown label may lag the work, so both must still allow it.
		return !commits(visiblePhase) && !commits(WorkStatus.phase());
	}

	private static boolean commits(WorkStatus.Phase phase) {
		return switch (phase) {
			case READING, CHECKING, DOWNLOADING, PREPARING -> false;
			case APPLYING, LOADING_MODS, UNLOADING_MODS, FINISHING -> true;
		};
	}

	/** The icon shows the action, so a download that autoplayed music rests on the red X and one that did not rests on the note. */
	private void updateMusicButton() {
		boolean playing = AudioManager.isMusicPlaying();
		Component action = VersionedText.text(playing ? "automodpack.music.stop" : "automodpack.music.play");
		musicButton.setSprite(playing ? "mute-music-note" : "music-note");
		musicButton.setNarration(action);
		setTooltip(musicButton, action);
	}

	private void checkAndStartMusic() {
		musicButton.active = true;
		// The pre-transfer wait screen and the transfer screen are the same class; only the screen that owns a
		// running download starts the track, so handing over between them never tears the audio device down.
		if (musicStarted || download == null) return;
		musicStarted = true;
		task(
				controller.workspace()::preferences,
				preferences -> { if (preferences.playMusic()) AudioManager.playMusic(); });
	}

	@Override
	public void removed() {
		AudioManager.stopMusic();
		WaitingMusic.endRun();
		super.removed();
	}

	@Override
	public boolean shouldCloseOnEsc() {
		return cancelButton != null && cancelButton.active && VersionedControl.isVisible(cancelButton);
	}

	@Override
	public void onClose() {
		if (!shouldCloseOnEsc()) return;
		cancelButton.active = false;
		cancelDownload();
		AudioManager.stopMusic();
	}

	public void cancelDownload() {
		try {
			if (onCancel != null) onCancel.run();
			if (download != null && !download.isCancelled()) download.cancelAllAndShutdown();
		} catch (Exception e) {
			LOGGER.error("Failed to cancel the download run", e);
		}
	}
}
