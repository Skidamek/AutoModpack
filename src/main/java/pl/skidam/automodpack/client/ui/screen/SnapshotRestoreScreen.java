package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** What restoring a timeline snapshot would change, with the files one click away; Restore here is the only confirm. */
public final class SnapshotRestoreScreen extends VersionedScreen {
	private final Screen parent;
	private final String snapshot;
	private final int added;
	private final int changed;
	private final int removed;
	private final Consumer<Screen> reviewFiles;
	private final Runnable restore;
	private int titleTop;

	public SnapshotRestoreScreen(Screen parent, String snapshot, int added, int changed, int removed,
			Consumer<Screen> reviewFiles, Runnable restore) {
		super(VersionedText.text("automodpack.stateHistory.previewTitle"));
		this.parent = parent;
		this.snapshot = snapshot;
		this.added = added;
		this.changed = changed;
		this.removed = removed;
		this.reviewFiles = reviewFiles;
		this.restore = restore;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.back"), button -> onClose()),
				optionalAction(
						VersionedText.text("automodpack.browser.reviewFiles"), button -> reviewFiles.accept(this)),
				primaryAction(VersionedText.text("automodpack.stateHistory.restore"), button -> restore.run()));
		List<MutableComponent> body = new ArrayList<>(
				wrapParagraph(
						this.font, VersionedText.str("automodpack.stateHistory.restoreReady"), dialogWidth(),
						ChatFormatting.YELLOW));
		body.add(blankLine());
		if (added + changed + removed == 0) {
			body.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.stateHistory.details.identity"), dialogWidth(),
							ChatFormatting.GRAY));
		} else {
			body.addAll(ChangeSummary.diffLines(added, changed, removed, 0, 0));
		}
		Dialog dialog = addDialogWithNotes(2 * LINE_HEIGHT, dialogWidth(), body, List.of(), 0, footer);
		this.titleTop = dialog.titleTop();
		List<AbstractWidget> buttons = addActionAreaAt(dialog.actionsTop(), footer);
		setTooltip(buttons.get(1), ChangeSummary.diffLegend());
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.text("automodpack.stateHistory.previewTitle").withStyle(ChatFormatting.BOLD),
				this.width / 2, titleTop, TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(truncateToWidth(this.font, snapshot, dialogWidth()))
						.withStyle(ChatFormatting.GRAY),
				this.width / 2, titleTop + LINE_HEIGHT, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
