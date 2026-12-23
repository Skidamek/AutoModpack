package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Storage;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Shows what the server's published versions take on disk and deletes the files of old ones. */
final class ServerStorageScreen extends VersionedScreen {
	/** A few steps from the command's default of one up to a history nobody scrolls further back in; any other number stays a command. */
	private static final int[] KEEP = {1, 3, 5, 10};
	/** What the dialog shows at most, so it keeps its size while the button changes the answer. */
	private static final int BODY_LINES = 3;

	private final ServerScreen server;
	private final Screen back;
	private final String guard;
	private int step;
	private boolean asked;
	private Storage storage;
	private MutableComponent failure;
	private int titleTop;

	ServerStorageScreen(ServerScreen server, Screen back, String guard) {
		super(VersionedText.text("automodpack.server.storage"));
		this.server = server;
		this.back = back;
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
		ActionRow[] rows = {
				actionRow(
						ActionAreaLayout.RowKind.AUXILIARY,
						storage == null ? disabledAction(keep) : optionalAction(keep, press -> nextStep())),
				actionRow(
						ActionAreaLayout.RowKind.FOOTER,
						secondaryAction(VersionedText.text("automodpack.back"), press -> onClose()),
						storage == null || storage.deletedFiles == 0 ? disabledAction(clean)
								: primaryAction(clean, press -> clean()))};
		List<MutableComponent> body = body();
		Dialog dialog = layoutDialog(LINE_HEIGHT, Math.max(BODY_LINES, body.size()) * LINE_HEIGHT, 0, rows);
		titleTop = dialog.titleTop();
		addDialogBody(dialog, body);
		addActionAreaAt(dialog.actionsTop(), rows);
	}

	private List<MutableComponent> body() {
		if (failure != null) {
			return wrapParagraph(this.font, failure.getString(), dialogWidth(), ChatFormatting.RED);
		}
		// The empty line is where the busy status draws itself.
		if (storage == null) return List.of(blankLine());
		List<MutableComponent> lines = new ArrayList<>(
				wrapParagraph(
						this.font, VersionedText.str("automodpack.storage.used", UiFormat.formatSize(storage.bytes)),
						dialogWidth(), ChatFormatting.WHITE));
		if (storage.deletedFiles == 0) {
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.storage.cleanupNothing"), dialogWidth(),
							ChatFormatting.GRAY));
			return lines;
		}
		lines.addAll(
				wrapParagraph(
						this.font,
						VersionedText.str("automodpack.storage.frees", UiFormat.formatSize(storage.deletedBytes)),
						dialogWidth(), ChatFormatting.GREEN));
		if (storage.lostVersions > 0) {
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.server.storageLoses", storage.lostVersions),
							dialogWidth(), ChatFormatting.YELLOW));
		}
		return lines;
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

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawCenteredTextWithShadow(
				matrices, this.font, this.title.copy().withStyle(ChatFormatting.BOLD), this.width / 2, titleTop,
				TextColors.WHITE);
		drawBusyStatus(matrices, titleTop + 2 * LINE_HEIGHT);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(back);
	}
}
