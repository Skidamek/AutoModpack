package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Asks before going back to a timeline point: what changes, what happens to the pack, and the files one click away. */
public final class SnapshotRestoreScreen extends VersionedScreen {
	private final Screen parent;
	private final String point;
	private final String changes;
	private final String packNote;
	private final Consumer<Screen> seeChanges;
	private final Runnable goBack;
	private int titleTop;

	/** {@code changes} counts what goes back and is empty when no file does; {@code packNote} is null when no pack is affected. */
	public SnapshotRestoreScreen(Screen parent, String point, String changes, String packNote,
			Consumer<Screen> seeChanges, Runnable goBack) {
		super(VersionedText.text("automodpack.stateHistory.previewTitle"));
		this.parent = parent;
		this.point = point;
		this.changes = changes;
		this.packNote = packNote;
		this.seeChanges = seeChanges;
		this.goBack = goBack;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow footer = actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.cancel"), button -> onClose()),
				optionalAction(VersionedText.text("automodpack.stateHistory.files"), button -> seeChanges.accept(this)),
				primaryAction(VersionedText.text("automodpack.stateHistory.restoreConfirm"), button -> goBack.run()));
		List<MutableComponent> body = new ArrayList<>();
		paragraph(
				body, changes.isEmpty() ? VersionedText.str("automodpack.stateHistory.restoreNoFiles")
						: VersionedText.str("automodpack.stateHistory.restoreChanges", changes),
				ChatFormatting.WHITE);
		if (packNote != null) paragraph(body, packNote, ChatFormatting.YELLOW);
		paragraph(body, VersionedText.str("automodpack.stateHistory.restoreSafe"), ChatFormatting.GRAY);
		Dialog dialog = addDialogWithNotes(2 * LINE_HEIGHT, dialogWidth(), body, List.of(), 0, footer);
		this.titleTop = dialog.titleTop();
		addActionAreaAt(dialog.actionsTop(), footer);
	}

	private void paragraph(List<MutableComponent> body, String text, ChatFormatting color) {
		if (!body.isEmpty()) body.add(blankLine());
		body.addAll(wrapParagraph(this.font, text, dialogWidth(), color));
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.text("automodpack.stateHistory.previewTitle").withStyle(ChatFormatting.BOLD),
				this.width / 2, titleTop, TextColors.WHITE);
		drawCenteredTextWithShadow(
				matrices, this.font,
				VersionedText.literal(truncateToWidth(this.font, point, dialogWidth())).withStyle(ChatFormatting.GRAY),
				this.width / 2, titleTop + LINE_HEIGHT, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(parent);
	}
}
