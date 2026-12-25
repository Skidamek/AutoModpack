package pl.skidam.automodpack.client.ui.screen;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** Asks before going back to a timeline point: what changes and what happens to the pack. */
public final class SnapshotRestoreScreen extends DialogScreen {
	private final String point;
	private final String changes;
	private final String packNote;
	private final Runnable goBack;

	/** {@code changes} counts what goes back and is empty when no file does; {@code packNote} is null when no pack is affected. */
	public SnapshotRestoreScreen(Screen parent, String point, String changes, String packNote, Runnable goBack) {
		super(parent, VersionedText.text("automodpack.stateHistory.previewTitle"));
		this.point = point;
		this.changes = changes;
		this.packNote = packNote;
		this.goBack = goBack;
	}

	@Override
	protected void init() {
		super.init();
		paragraph(
				changes.isEmpty() ? VersionedText.text("automodpack.stateHistory.restoreNoFiles")
						: VersionedText.text("automodpack.stateHistory.restoreChanges", changes),
				ChatFormatting.WHITE);
		if (packNote != null) paragraph(VersionedText.literal(packNote), ChatFormatting.YELLOW);
		paragraph(VersionedText.text("automodpack.stateHistory.restoreSafe"), ChatFormatting.GRAY);
		show(
				List.of(),
				row(
						action("automodpack.cancel", this::onClose),
						action("automodpack.stateHistory.restoreConfirm", goBack)));
	}

	@Override
	protected List<Component> subtitles() {
		return List.of(
				VersionedText.literal(UiText.truncateToWidth(this.font, point, dialogWidth()))
						.withStyle(ChatFormatting.GRAY));
	}
}
