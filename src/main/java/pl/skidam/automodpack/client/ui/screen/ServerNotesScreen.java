package pl.skidam.automodpack.client.ui.screen;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ServerScreenJsons;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Replaces the patch notes of the server's current version. */
final class ServerNotesScreen extends VersionedScreen {
	private final ServerScreen server;
	private final Screen back;
	private final String guard;
	private final boolean fromFile;
	private String notes;
	private AbstractWidget save;
	private int titleTop;

	ServerNotesScreen(ServerScreen server, Screen back, String guard, String current, boolean fromFile) {
		super(VersionedText.text("automodpack.server.editNotesTitle"));
		this.server = server;
		this.back = back;
		this.guard = guard;
		this.fromFile = fromFile;
		// The field holds one line, so longer notes are written anew instead of losing their line breaks.
		this.notes = current.contains("\n") || current.length() > ServerScreenJsons.MAX_NOTES ? "" : current;
	}

	@Override
	protected void init() {
		super.init();
		ActionRow[] rows = {actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.cancel"), press -> onClose()),
				primaryAction(VersionedText.text("automodpack.selection.save"), press -> save()))};
		List<MutableComponent> body = !fromFile ? List.of()
				: wrapParagraph(
						this.font, VersionedText.str("automodpack.server.notesFromFile"), dialogWidth(),
						ChatFormatting.GRAY);
		Dialog dialog = layoutDialog(LINE_HEIGHT, body.size() * LINE_HEIGHT, ActionAreaLayout.BUTTON_HEIGHT, rows);
		titleTop = dialog.titleTop();
		addDialogBody(dialog, body);
		int rail = Math.min(ActionAreaLayout.RAIL, dialogWidth());
		EditBox field = fieldWidget(
				(this.width - rail) / 2, dialog.stackTop(), rail, VersionedText.text("automodpack.server.notes"), null,
				ServerScreenJsons.MAX_NOTES);
		field.setValue(notes);
		field.setResponder(value -> {
			notes = value;
			save.active = canSave();
		});
		save = addActionAreaAt(dialog.actionsTop(), rows).get(1);
		save.active = canSave();
	}

	private boolean canSave() {
		return fromFile || !notes.isBlank();
	}

	private void save() {
		Request request = ServerScreen.request(Action.NOTES);
		request.guard = guard;
		request.notes = notes;
		ScreenImpl.setScreen(server);
		server.act(request, VersionedText.text("automodpack.server.notesSaved"));
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop,
				TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(back);
	}
}
