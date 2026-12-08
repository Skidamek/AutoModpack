package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * Warns before a singleplayer world opens under a different modpack, an older pack generation or with groups now off.
 * The screen is dumb: the caller hands it a {@link Model} and the four outcomes, and it never reads pack storage.
 */
public final class WorldModpackWarningScreen extends VersionedScreen {
	private static final int BODY = 420;

	/** Why the world and the active modpack disagree; picks the body paragraph and the primary action label. */
	public enum Reason {
		DIFFERENT_PACK, NO_ACTIVE_PACK, OLDER_GENERATION, MISSING_GROUPS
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

	private final Screen parent;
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
	private Component titleComponent;
	private List<Component> headerComponents = List.of();
	private List<MutableComponent> statusLines = List.of();
	private int titleTop;
	private int statusTop;
	private CheckboxWidget backupCheckbox;
	private AbstractWidget middleButton;
	private AbstractWidget switchButton;

	public WorldModpackWarningScreen(Screen parent, Model model, Runnable onBack, Runnable onContinue,
			BackupTask onBackup, Runnable onSwitch) {
		super(VersionedText.text("automodpack.worldGuard.title"));
		this.parent = parent;
		this.model = Objects.requireNonNull(model, "model");
		this.onBack = Objects.requireNonNull(onBack, "onBack");
		this.onContinue = Objects.requireNonNull(onContinue, "onContinue");
		this.onBackup = Objects.requireNonNull(onBackup, "onBackup");
		this.onSwitch = Objects.requireNonNull(onSwitch, "onSwitch");
	}

	public Screen parent() {
		return parent;
	}

	@Override
	protected void init() {
		super.init();
		int panelLeft = panelLeft(BODY);
		int panelWidth = panelWidth(BODY);
		int wrapWidth = Math.max(1, panelWidth - 8);

		titleComponent = VersionedText.text("automodpack.worldGuard.title").withStyle(ChatFormatting.BOLD);
		headerComponents = headers(panelWidth);
		List<MutableComponent> bodyLines = new ArrayList<>(
				wrapParagraph(this.font, reasonText(), wrapWidth, ChatFormatting.WHITE));
		bodyLines.add(blankLine());
		bodyLines.addAll(
				wrapParagraph(
						this.font, VersionedText.str("automodpack.worldGuard.body.disclaimer"), wrapWidth,
						ChatFormatting.GRAY));
		statusLines = statusLines(wrapWidth);

		backupCheckbox = new CheckboxWidget(
				this.font, panelLeft, 0, panelWidth, VersionedText.text("automodpack.worldGuard.backupCheckbox"),
				backupChecked, value -> {
					backupChecked = value;
					if (middleButton != null) middleButton.setMessage(middleLabel());
				});
		backupCheckbox.active = !backingUp;
		this.addRenderableWidget(backupCheckbox);

		ActionDefinition backAction = secondaryAction(
				VersionedText.text("automodpack.worldGuard.action.back"), button -> back());
		ActionDefinition middleAction = optionalAction(middleLabel(), button -> proceed());
		ActionDefinition switchAction = primaryAction(switchLabel(), button -> switchPack());
		ActionRow footer = actionRow(ActionAreaLayout.RowKind.FOOTER, backAction, middleAction, switchAction);

		int footerTop = actionAreaTop(BODY, this.height - 28, footer);
		addActionArea(BODY, this.height - 28, footer);
		int checkboxY = footerTop - 6 - backupCheckbox.boxHeight();
		int buttonsLeft = widgetX(backAction.widget());
		backupCheckbox.moveTo(buttonsLeft, checkboxY);

		int statusHeight = statusLines.isEmpty() ? 0 : statusLines.size() * LINE_HEIGHT + ActionAreaLayout.SEAM;
		DialogLayout layout = layoutDialogWithActions(
				28, (1 + headerComponents.size()) * LINE_HEIGHT, bodyLines.size() * LINE_HEIGHT, statusHeight,
				new ActionRow[0]);
		// Keep the centered title/body above the pinned checkbox, never overlapping the bottom controls.
		int bodyBottom = Math.min(layout.column().bodyBottom(), checkboxY - 6 - statusHeight);
		int bodyTop = Math.min(
				layout.column().bodyTop(),
				Math.max(
						28 + (1 + headerComponents.size()) * LINE_HEIGHT + 8,
						bodyBottom - bodyLines.size() * LINE_HEIGHT));
		titleTop = Math.min(layout.titleTop(), Math.max(28, bodyTop - (1 + headerComponents.size()) * LINE_HEIGHT - 8));
		addCenteredScrollBody(BODY, bodyTop, bodyBottom, bodyLines);
		statusTop = checkboxY - 6 - (statusLines.isEmpty() ? 0 : statusLines.size() * LINE_HEIGHT);

		middleButton = middleAction.widget();
		switchButton = switchAction.widget();
		backAction.widget().active = !backingUp;
		middleButton.active = !backingUp;
		switchButton.active = model.switchAvailable() && !backingUp;
		setFocused(backAction.widget());
	}

	private List<Component> headers(int panelWidth) {
		String expected = model.expectedPackName() == null ? "" : model.expectedPackName();
		if (!blank(model.lastOpenedAt())) expected = expected + " (" + model.lastOpenedAt() + ")";
		String current = blank(model.currentPackName()) ? VersionedText.str("automodpack.worldGuard.header.noPack")
				: model.currentPackName();
		List<Component> headers = new ArrayList<>(3);
		headers.add(header("automodpack.worldGuard.header.world", model.worldName(), panelWidth));
		headers.add(header("automodpack.worldGuard.header.expected", expected, panelWidth));
		headers.add(header("automodpack.worldGuard.header.current", current, panelWidth));
		return headers;
	}

	private Component header(String key, String value, int panelWidth) {
		String line = VersionedText.str(key, value == null ? "" : value);
		return VersionedText.literal(truncateToWidth(this.font, line, panelWidth));
	}

	private String reasonText() {
		String expected = model.expectedPackName();
		return switch (model.reason()) {
			case DIFFERENT_PACK ->
				VersionedText.str("automodpack.worldGuard.body.differentPack", expected, model.currentPackName());
			case NO_ACTIVE_PACK -> VersionedText.str("automodpack.worldGuard.body.noActivePack", expected);
			case OLDER_GENERATION -> VersionedText.str("automodpack.worldGuard.body.olderGeneration", expected);
			case MISSING_GROUPS -> VersionedText.str("automodpack.worldGuard.body.missingGroups", expected);
		};
	}

	private List<MutableComponent> statusLines(int wrapWidth) {
		if (backingUp) {
			return wrapParagraph(
					this.font, VersionedText.str("automodpack.worldGuard.backingUp"), wrapWidth, ChatFormatting.GRAY);
		}
		if (backupError != null) {
			return wrapParagraph(
					this.font, VersionedText.str("automodpack.worldGuard.backupFailed", backupError), wrapWidth,
					ChatFormatting.RED);
		}
		return List.of();
	}

	private Component middleLabel() {
		return VersionedText.text(
				backupChecked ? "automodpack.worldGuard.action.backupAndContinue"
						: "automodpack.worldGuard.action.continueAnyway");
	}

	private Component switchLabel() {
		return switch (model.reason()) {
			case DIFFERENT_PACK, NO_ACTIVE_PACK ->
				VersionedText.text("automodpack.worldGuard.action.switchPack", model.expectedPackName());
			case OLDER_GENERATION -> VersionedText.text("automodpack.worldGuard.action.switchVersion");
			case MISSING_GROUPS -> VersionedText.text("automodpack.worldGuard.action.enableGroups");
		};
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
		drawCenteredTextWithShadow(matrices, this.font, titleComponent, this.width / 2, titleTop, TextColors.WHITE);
		int y = titleTop;
		for (Component header : headerComponents) {
			y += LINE_HEIGHT;
			drawCenteredTextWithShadow(matrices, this.font, header, this.width / 2, y, TextColors.WHITE);
		}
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
