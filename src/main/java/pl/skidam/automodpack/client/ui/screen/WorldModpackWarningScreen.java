package pl.skidam.automodpack.client.ui.screen;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * Warns before a singleplayer world opens under a different modpack or an older pack generation.
 * The screen is dumb: the caller hands it a {@link Model} and the four outcomes, and it never reads pack storage.
 */
public final class WorldModpackWarningScreen extends DialogScreen {
	/** Why the world and the active modpack disagree; picks the body paragraph and the primary action label. */
	public enum Reason {
		DIFFERENT_PACK, NO_ACTIVE_PACK, OLDER_GENERATION
	}

	/** Everything the screen shows; {@code switchAvailable} says whether the expected pack can be applied offline. */
	public record Model(
			String worldName,
			String expectedPackName,
			String lastOpenedAt,
			String currentPackName,
			Reason reason,
			boolean switchAvailable) {}

	/** The world backup; it runs off the client thread and a thrown failure keeps the player on this screen. */
	@FunctionalInterface
	public interface BackupTask {
		void run() throws Exception;
	}

	private final Model model;
	private final Runnable onBack;
	private final Runnable onContinue;
	private final BackupTask onBackup;
	private final Runnable onSwitch;
	// Fields, not widget state, so a resize (init runs again) keeps the player's choice and the last failure.
	private boolean backupChecked = true;
	private boolean backingUp;
	private boolean finished;
	private String backupError;
	private List<MutableComponent> statusLines = List.of();
	private int statusTop;
	private AbstractWidget switchButton;

	public WorldModpackWarningScreen(Screen parent, Model model, Runnable onBack, Runnable onContinue,
			BackupTask onBackup, Runnable onSwitch) {
		super(parent, reasonText(model, "title"));
		this.model = model;
		this.onBack = onBack;
		this.onContinue = onContinue;
		this.onBackup = onBackup;
		this.onSwitch = onSwitch;
	}

	public Screen parent() {
		return parent;
	}

	@Override
	protected void init() {
		super.init();
		paragraph(reasonText(model, "body", model.expectedPackName(), model.currentPackName()), ChatFormatting.WHITE);
		paragraph(VersionedText.text("automodpack.worldGuard.body.disclaimer"), ChatFormatting.GRAY);
		statusLines = statusLines(dialogWidth());

		ActionDefinition back = action("automodpack.worldGuard.action.back", this::back);
		ActionDefinition proceed = action(proceedLabel(), this::proceed);
		ActionDefinition switchPack = action(
				model.reason() == Reason.OLDER_GENERATION ? "automodpack.worldGuard.action.switchVersion"
						: "automodpack.worldGuard.action.switchPack",
				this::switchPack);
		CheckboxWidget backup = new CheckboxWidget(
				this.font, 0, 0, checkboxWidth(), VersionedText.text("automodpack.worldGuard.backupCheckbox"),
				backupChecked, value -> {
					backupChecked = value;
					proceed.widget().setMessage(proceedLabel());
				});
		// The stack under the body: the backup status, when there is one, then the backup checkbox.
		int statusHeight = statusLines.isEmpty() ? 0 : statusLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM;
		show(statusHeight + backup.boxHeight(), top -> {
			statusTop = top;
			addCheckboxStack(List.of(backup), top + statusHeight);
		}, row(back, proceed, switchPack));

		switchButton = switchPack.widget();
		for (AbstractWidget widget : List.of(backup, back.widget(), proceed.widget())) widget.active = !backingUp;
		switchButton.active = model.switchAvailable() && !backingUp;
		setFocused(back.widget());
	}

	@Override
	protected List<Component> subtitles() {
		String expected = model.expectedPackName() == null ? "" : model.expectedPackName();
		if (!blank(model.lastOpenedAt())) expected = expected + " (" + model.lastOpenedAt() + ")";
		String current = blank(model.currentPackName()) ? VersionedText.str("automodpack.worldGuard.header.noPack")
				: model.currentPackName();
		return List.of(header("world", model.worldName()), header("expected", expected), header("current", current));
	}

	private Component header(String key, String value) {
		String line = VersionedText.str("automodpack.worldGuard.header." + key, value == null ? "" : value);
		return VersionedText.literal(UiText.truncateToWidth(this.font, line, dialogWidth()));
	}

	private static MutableComponent reasonText(Model model, String part, Object... args) {
		return VersionedText.text("automodpack.worldGuard." + part + switch (model.reason()) {
			case DIFFERENT_PACK -> ".differentPack";
			case NO_ACTIVE_PACK -> ".noActivePack";
			case OLDER_GENERATION -> ".olderGeneration";
		}, args);
	}

	private List<MutableComponent> statusLines(int wrapWidth) {
		if (backingUp) {
			return UiText.wrapParagraph(
					this.font, VersionedText.str("automodpack.worldGuard.backingUp"), wrapWidth, ChatFormatting.GRAY);
		}
		if (backupError != null) {
			return UiText.wrapParagraph(
					this.font, VersionedText.str("automodpack.worldGuard.backupFailed", backupError), wrapWidth,
					ChatFormatting.RED);
		}
		return List.of();
	}

	private Component proceedLabel() {
		return VersionedText.text(
				backupChecked ? "automodpack.worldGuard.action.backupAndContinue"
						: "automodpack.worldGuard.action.continueAnyway");
	}

	private void back() {
		if (backingUp || finished) return;
		finished = true;
		onBack.run();
	}

	private void proceed() {
		if (backingUp || finished) return;
		if (!backupChecked) {
			finished = true;
			onContinue.run();
			return;
		}
		backingUp = true;
		backupError = null;
		rebuild();
		task(() -> {
			onBackup.run();
			return Boolean.TRUE;
		}, done -> {
			backingUp = false;
			finished = true;
			onContinue.run();
		}, failure -> {
			// A failed backup never opens the world; the player reads why and picks again.
			backingUp = false;
			backupError = failureMessage(failure);
			rebuild();
		});
	}

	private void switchPack() {
		if (backingUp || finished || !model.switchAvailable()) return;
		finished = true;
		onSwitch.run();
	}

	private static String failureMessage(Throwable failure) {
		String message = failure.getMessage();
		return blank(message) ? failure.getClass().getSimpleName() : message;
	}

	private static boolean blank(String value) {
		return value == null || value.isBlank();
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		super.versionedRender(matrices, mouseX, mouseY, delta);
		drawCenteredLines(matrices, statusLines, statusTop);
		// Vanilla skips hover on inactive widgets, so the unavailable reason is claimed by bounds instead.
		if (switchButton != null && hovered(switchButton, mouseX, mouseY)) {
			showComponentTooltip(
					VersionedText.text(
							model.switchAvailable() ? "automodpack.worldGuard.switchDetachedHint"
									: "automodpack.worldGuard.switchUnavailable"),
					mouseX, mouseY);
		}
	}

	private static boolean hovered(AbstractWidget widget, int mouseX, int mouseY) {
		int x = widgetX(widget);
		int y = widgetY(widget);
		return mouseX >= x && mouseX < x + widget.getWidth() && mouseY >= y && mouseY < y + widget.getHeight();
	}

	@Override
	public void onClose() {
		// Esc waits out an active backup so the zip is never abandoned mid-write.
		back();
	}
}
