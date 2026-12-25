package pl.skidam.automodpack.client.ui.screen;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ServerScreenJsons;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Replaces the patch notes of the server's current version. */
final class ServerNotesScreen extends DialogScreen {
	private final ServerScreen server;
	private final String guard;
	private final boolean fromFile;
	private String notes;

	ServerNotesScreen(ServerScreen server, Screen back, String guard, String current, boolean fromFile) {
		super(back, VersionedText.text("automodpack.server.editNotesTitle"));
		this.server = server;
		this.guard = guard;
		this.fromFile = fromFile;
		// The field holds one line, so longer notes are written anew instead of losing their line breaks.
		this.notes = current.contains("\n") || current.length() > ServerScreenJsons.MAX_NOTES ? "" : current;
	}

	@Override
	protected void init() {
		super.init();
		if (fromFile) paragraph(VersionedText.text("automodpack.server.notesFromFile"), ChatFormatting.GRAY);
		ActionDefinition save = action("automodpack.selection.save", this::save);
		show(ActionAreaLayout.BUTTON_HEIGHT, top -> {
			EditBox field = dialogField(top, "automodpack.server.notes", ServerScreenJsons.MAX_NOTES);
			field.setValue(notes);
			field.setResponder(value -> {
				notes = value;
				save.widget().active = canSave();
			});
		}, row(action("automodpack.cancel", this::onClose), save));
		save.widget().active = canSave();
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
}
