package pl.skidam.automodpack.client.ui.screen;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Storage;

/** Shows what the server's published versions take on disk and deletes the files of old ones. */
final class ServerStorageScreen extends DialogScreen {
	/** A few steps from the command's default of one up to a history nobody scrolls further back in; any other number stays a command. */
	private static final int[] KEEP = {1, 3, 5, 10};
	/** What the dialog shows at most, so it keeps its size while the button changes the answer. */
	private static final int BODY_LINES = 3;

	private final ServerScreen server;
	private final String guard;
	private int step;
	private boolean asked;
	private Storage storage;
	private MutableComponent failure;

	ServerStorageScreen(ServerScreen server, Screen back, String guard) {
		super(back, VersionedText.text("automodpack.server.storage"));
		this.server = server;
		this.guard = guard;
	}

	@Override
	protected void init() {
		super.init();
		if (!asked) {
			asked = true;
			beginBusy();
			server.ask(request(Action.STORAGE), this::measured);
		}
		MutableComponent keep = VersionedText.text("automodpack.server.storageKeep", KEEP[step]);
		MutableComponent clean = VersionedText.text("automodpack.storage.cleanupShort");
		ActionRow[] rows = {row(storage == null ? disabled(keep) : action(keep, this::nextStep)),
				row(
						action("automodpack.back", this::onClose),
						storage == null || storage.deletedFiles == 0 ? disabled(clean) : action(clean, this::clean))};
		if (failure != null) {
			say(failure, ChatFormatting.RED);
		} else if (storage != null) {
			say(
					VersionedText.text("automodpack.storage.used", UiFormat.formatSize(storage.bytes)),
					ChatFormatting.WHITE);
			if (storage.deletedFiles == 0) {
				say(VersionedText.text("automodpack.storage.cleanupNothing"), ChatFormatting.GRAY);
			} else {
				say(
						VersionedText.text("automodpack.storage.frees", UiFormat.formatSize(storage.deletedBytes)),
						ChatFormatting.GREEN);
			}
			if (storage.deletedFiles > 0 && storage.lostVersions > 0) {
				say(VersionedText.text("automodpack.server.storageLoses", storage.lostVersions), ChatFormatting.YELLOW);
			}
		}
		fillTo(BODY_LINES);
		show(List.of(), rows);
	}

	private void measured(Reply reply) {
		endBusy();
		storage = reply.storage;
		failure = reply.result == Result.OK ? null : ServerScreen.describe(reply, null);
		if (ScreenImpl.currentScreen() == this) rebuild();
	}

	private void nextStep() {
		step = (step + 1) % KEEP.length;
		storage = null;
		asked = false;
		rebuild();
	}

	private void clean() {
		MutableComponent done = VersionedText
				.text("automodpack.storage.cleanedSummary", UiFormat.formatSize(storage.deletedBytes));
		ScreenImpl.setScreen(server);
		server.act(request(Action.CLEANUP), done);
	}

	private Request request(Action action) {
		Request request = ServerScreen.request(action);
		request.seq = KEEP[step];
		request.guard = guard;
		return request;
	}
}
