package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.Locale;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.client.audio.AudioManager;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.client.WaitingMusic;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.WorkStatus;

public class DownloadScreen extends VersionedScreen {
	private static final Logger LOGGER = LogManager.getLogger(DownloadScreen.class);

	private static final Identifier PROGRESS_BAR_EMPTY_TEXTURE = Common
			.id("textures/gui/sprites/progress_background.png");
	private static final Identifier PROGRESS_BAR_FULL_TEXTURE = Common.id("textures/gui/sprites/green_progress.png");
	/** Centered over Cancel and reaching the music button's far edge on both sides: 200 + 2 * (4 + 20) = 248, the width of the textures. */
	private static final int PROGRESS_BAR_WIDTH = ActionAreaLayout.LONE_BUTTON
			+ 2 * (ActionAreaLayout.SEAM + ActionAreaLayout.BUTTON_HEIGHT);
	private static final int PROGRESS_BAR_HEIGHT = 5;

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
	private Dialog downloadDialog;
	private Dialog statusDialog;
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

	@Override
	protected void init() {
		super.init();
		initWidgets();
	}

	/** Hands the still-visible wait screen the live download, so the staged view and the waiting music never restart. */
	public void attach(DownloadView download, String header, Runnable onCancel) {
		this.download = download;
		this.header = header;
		this.onCancel = onCancel;
		if (cancelButton != null) cancelButton.active = true;
	}

	private void initWidgets() {
		ActionRow cancelRow = actionRow(
				ActionAreaLayout.RowKind.FOOTER, secondaryAction(VersionedText.text("automodpack.cancel"), button -> {
					cancelButton.active = false;
					cancelDownload();
					AudioManager.stopMusic();
				}));
		downloadDialog = layoutDialog(0, DOWNLOAD_BLOCK, 0, cancelRow);
		statusDialog = layoutDialog(0, STATUS_BLOCK, 0, cancelRow);
		cancelButton = addActionAreaAt(downloadDialog.actionsTop(), cancelRow).get(0);

		// The music toggle is one square icon button 4px right of Cancel, the vanilla icon-button idiom.
		// No label on the button: the icon speaks and the tooltip names it - a text label inside a 20px button scissor-clips mid-word.
		musicButton = addRenderableWidget(
				VersionedScreen.iconButtonWidget(
						0, 0, ActionAreaLayout.BUTTON_HEIGHT, 16, button -> toggleMusic(), "music-note",
						VersionedText.text("automodpack.music.play")));
		placeButtons(downloadDialog);
	}

	/** The running download and the work status are different blocks, so the buttons follow whichever one shows. */
	private void placeButtons(Dialog dialog) {
		positionWidget(cancelButton, widgetX(cancelButton), dialog.actionsTop());
		positionWidget(
				musicButton, widgetX(cancelButton) + cancelButton.getWidth() + ActionAreaLayout.SEAM,
				dialog.actionsTop());
	}

	/** Unlike the details screen's preview, this choice is the player's real one and is remembered for the next download. */
	private void toggleMusic() {
		if (AudioManager.isMusicPlaying()) {
			AudioManager.stopMusic();
			controller.workspace().setMusicEnabled(false);
		} else {
			AudioManager.playMusic();
			controller.workspace().setMusicEnabled(true);
		}
	}

	private void updateUIState() {
		if (download == null || !download.isRunning()) return;

		long now = System.currentTimeMillis();
		if (now - lastTextUpdate >= TEXT_UPDATE_INTERVAL) {
			lastTextUpdate = now;

			cachedStage = download.getStage();
			cachedPercentage = download.getPrecisePercentage();
			cachedSpeed = ByteFormat.formatSpeed(download.getDownloadSpeed());
			cachedETA = ByteFormat.formatETA(download.getETA());
		}
	}

	private boolean downloadsInProgress() {
		return download != null && !download.downloadingNames().isEmpty();
	}

	private void drawDownloadingFiles(VersionedMatrices matrices, int top) {
		int y = top + 16;
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.text("automodpack.download.downloading").withStyle(ChatFormatting.BOLD), this.width / 2,
				y, TextColors.WHITE);
		List<String> names = download.downloadingNames();
		int shown = Math.min(3, names.size());
		int currentY = y + 14;
		for (int index = 0; index < shown; index++) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, names.get(index), Math.max(1, dialogWidth() - 20)))
							.withStyle(ChatFormatting.GRAY),
					this.width / 2, currentY, TextColors.WHITE);
			currentY += 10;
		}
		if (names.size() > shown) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.download.moreFiles", names.size() - shown)
							.withStyle(ChatFormatting.GRAY),
					this.width / 2, currentY, TextColors.WHITE);
		}
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		updateUIState();
		AudioManager.updateVolume();

		if (download != null && download.isRunning()) {
			placeButtons(downloadDialog);
			int top = downloadDialog.bodyTop();
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.literal(truncateToWidth(this.font, header, dialogWidth()))
							.withStyle(ChatFormatting.BOLD),
					this.width / 2, top, TextColors.WHITE);
			if (downloadsInProgress()) drawDownloadingFiles(matrices, top);
			boolean complete = cachedPercentage >= 99.9;
			if (complete) {
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.text("automodpack.download.saving").withStyle(ChatFormatting.GRAY),
						this.width / 2, top + 76, TextColors.WHITE);
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.text("automodpack.download.savingDetail").withStyle(ChatFormatting.GRAY),
						this.width / 2, top + 92, TextColors.WHITE);
			} else {
				drawCenteredTextWithShadow(
						matrices, this.font,
						VersionedText.text("automodpack.download.files", cachedStage)
								.append(" · " + (int) cachedPercentage + "%"),
						this.width / 2, top + 76, TextColors.WHITE);
				Component eta = "-1".equals(cachedETA) ? null
						: VersionedText.text("automodpack.download.eta", cachedETA);
				if (eta != null) {
					drawCenteredTextWithShadow(matrices, this.font, eta, this.width / 2, top + 92, TextColors.WHITE);
				}
			}

			// The same bar as the work status below, so the screen keeps one bar size through every phase.
			int barFilledWidth = (int) (PROGRESS_BAR_WIDTH * Math.max(0.0, Math.min(100.0, cachedPercentage)) * 0.01);
			int barX = this.width / 2 - PROGRESS_BAR_WIDTH / 2;
			int barY = top + 104;
			drawTexture(
					PROGRESS_BAR_EMPTY_TEXTURE, matrices, barX, barY, 0, 0, PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT,
					PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT);
			drawTexture(
					PROGRESS_BAR_FULL_TEXTURE, matrices, barX, barY, 0, 0, Math.min(barFilledWidth, PROGRESS_BAR_WIDTH),
					PROGRESS_BAR_HEIGHT, PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT);

			if (!complete) {
				drawCenteredTextWithShadow(
						matrices, this.font,
						"-1".equals(cachedSpeed) ? VersionedText.text("automodpack.download.calculating")
								: VersionedText.literal(cachedSpeed),
						this.width / 2, top + 120, TextColors.WHITE);
			}
			Component failed = download.failed() > 0
					? VersionedText.text("automodpack.download.failedCount", download.failed())
					: null;
			if (failed != null) {
				drawCenteredTextWithShadow(matrices, this.font, failed, this.width / 2, top + 132, TextColors.GRAY);
			}
			cancelButton.active = !complete && !download.isCancelled();
		} else {
			placeButtons(statusDialog);
			drawWorkStatus(matrices);
			cancelButton.active = cancellablePhase() && (download == null || !download.isCancelled());
		}

		checkAndStartMusic();
		updateMusicButton();
	}

	private void drawWorkStatus(VersionedMatrices matrices) {
		updateVisiblePhase();
		int center = this.width / 2;
		int titleY = statusDialog.bodyTop() + 14;
		if (!header.isBlank()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.literal(truncateToWidth(this.font, header, dialogWidth()))
							.withStyle(ChatFormatting.BOLD),
					center, titleY - 14, TextColors.WHITE);
		}
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.text("automodpack.progress.title").withStyle(ChatFormatting.BOLD),
				center, titleY, TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font, phaseLabel(visiblePhase).withStyle(ChatFormatting.GRAY), center, titleY + 16,
				TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.text("automodpack.progress.detail." + visiblePhase.name().toLowerCase(Locale.ROOT))
						.withStyle(ChatFormatting.GRAY),
				center, titleY + 27, TextColors.WHITE);
		long total = WorkStatus.total();
		long completed = WorkStatus.completed();
		int barX = center - PROGRESS_BAR_WIDTH / 2;
		int barY = titleY + 54;
		drawTexture(
				PROGRESS_BAR_EMPTY_TEXTURE, matrices, barX, barY, 0, 0, PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT,
				PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT);
		if (total > 0) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.text("automodpack.progress.count", Math.min(completed, total), total)
							.withStyle(ChatFormatting.GRAY),
					center, titleY + 40, TextColors.WHITE);
			int filled = (int) Math.min(PROGRESS_BAR_WIDTH, Math.max(0, PROGRESS_BAR_WIDTH * completed / total));
			drawTexture(
					PROGRESS_BAR_FULL_TEXTURE, matrices, barX, barY, 0, 0, filled, PROGRESS_BAR_HEIGHT,
					PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT);
		} else {
			// Indeterminate work gets a slow moving segment, never a made-up percentage.
			int segment = 46;
			int travel = Math.max(0, PROGRESS_BAR_WIDTH - segment);
			long cycle = Math.max(1, travel * 2L);
			long position = (System.currentTimeMillis() / 8) % cycle;
			int segmentX = barX + (int) (position <= travel ? position : cycle - position);
			drawTexture(
					PROGRESS_BAR_FULL_TEXTURE, matrices, segmentX, barY, 0, 0, segment, PROGRESS_BAR_HEIGHT,
					PROGRESS_BAR_WIDTH, PROGRESS_BAR_HEIGHT);
		}
	}

	private MutableComponent phaseLabel(WorkStatus.Phase phase) {
		return VersionedText.text("automodpack.progress." + phase.name().toLowerCase(Locale.ROOT));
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
		return phase == WorkStatus.Phase.APPLYING || phase == WorkStatus.Phase.FINISHING;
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
		if (cancelButton != null && cancelButton.active && VersionedControl.isVisible(cancelButton)) {
			cancelButton.active = false;
			cancelDownload();
			AudioManager.stopMusic();
		}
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
