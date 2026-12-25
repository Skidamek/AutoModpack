package pl.skidam.automodpack.client.ui.screen;

import java.util.Locale;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.HostCommands.Notice;
import pl.skidam.automodpack_core.host.ServerScreenJsons;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Preview;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Problem;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Confirms the next version of the server's pack, or going back to an older one, on what the server says it changes. */
final class ServerPublishScreen extends DialogScreen {
	private final ServerScreen server;
	/** The version to go back to, or 0 for a new one. */
	private final long seq;
	private boolean asked;
	private Preview preview;
	private MutableComponent failure;
	private String notes = "";
	private Notice notice = Notice.ONLINE;
	private int stackTop;

	ServerPublishScreen(ServerScreen server, Screen back, long seq, String when) {
		super(back, seq == 0 ? VersionedText.text("automodpack.server.publish")
				: VersionedText.text("automodpack.server.revertTitle", when));
		this.server = server;
		this.seq = seq;
	}

	@Override
	protected void init() {
		super.init();
		if (!asked) {
			asked = true;
			beginBusy();
			Request request = ServerScreen.request(Action.PREVIEW);
			request.seq = seq;
			server.ask(request, this::previewed);
		}
		boolean ready = preview != null && preview.refusal == null;
		MutableComponent confirm = VersionedText
				.text(seq == 0 ? "automodpack.server.publishConfirm" : "automodpack.history.restore");
		MutableComponent review = VersionedText.text("automodpack.browser.reviewFiles");
		MutableComponent players = VersionedText
				.text("automodpack.server.notice." + notice.name().toLowerCase(Locale.ROOT));
		ActionRow[] rows = {row(action(players, this::nextNotice)),
				row(
						action("automodpack.cancel", this::onClose),
						preview == null ? disabled(review) : action(review, this::openFiles),
						ready ? action(confirm, this::confirm) : disabled(confirm))};
		addWords();
		show(LINE_HEIGHT + ActionAreaLayout.BUTTON_HEIGHT, top -> {
			stackTop = top;
			EditBox field = dialogField(top + LINE_HEIGHT, "automodpack.server.notes", ServerScreenJsons.MAX_NOTES);
			field.setValue(notes);
			field.setResponder(value -> notes = value);
		}, rows);
	}

	private void previewed(Reply reply) {
		endBusy();
		preview = reply.preview;
		failure = reply.result == Result.OK ? null : ServerScreen.describe(reply, null);
		if (ScreenImpl.currentScreen() == this) rebuild();
	}

	private void addWords() {
		if (failure != null || preview == null) {
			if (failure != null) paragraph(failure, ChatFormatting.RED);
			fillTo(1);
			return;
		}
		line(ChangeSummary.diffLine(this.font, dialogWidth(), preview.added, preview.modified, preview.removed));
		if (preview.refusal != null) paragraph(VersionedText.literal(preview.refusal), ChatFormatting.RED);
		for (Problem problem : preview.problems) {
			paragraph(
					VersionedText.literal(problem.headline),
					problem.byDefault ? ChatFormatting.RED : ChatFormatting.YELLOW);
			for (String line : problem.lines) say(VersionedText.literal(line), ChatFormatting.WHITE);
		}
		if (preview.notesFromFile) {
			paragraph(VersionedText.text("automodpack.server.notesFromFile"), ChatFormatting.GRAY);
		}
	}

	private void nextNotice() {
		notice = switch (notice) {
			case ONLINE -> Notice.FORCE;
			case FORCE -> Notice.QUIET;
			case QUIET -> Notice.ONLINE;
		};
		rebuild();
	}

	private void confirm() {
		Request request = ServerScreen.request(seq == 0 ? Action.PUBLISH : Action.REVERT);
		request.seq = seq;
		request.guard = preview.guard;
		request.notes = notes;
		request.notice = notice;
		ScreenImpl.setScreen(server);
		server.act(
				request, VersionedText.text(seq == 0 ? "automodpack.server.published" : "automodpack.server.reverted"));
	}

	private void openFiles() {
		ScreenImpl.setScreen(
				new ChangeBrowserScreen(
						this, this.title, filesDescription("automodpack.server.publishFiles", preview.hiddenChanges),
						preview.changes, preview.groupNames).withoutLocalLookups());
	}

	/** The usual description, or how many files of a very large list the server left out. */
	static MutableComponent filesDescription(String key, int hidden) {
		return hidden == 0 ? VersionedText.text(key) : VersionedText.text("automodpack.server.hiddenFiles", hidden);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		super.versionedRender(matrices, mouseX, mouseY, delta);
		matrices.centeredText(
				VersionedText.text("automodpack.server.notes").withStyle(ChatFormatting.GRAY), this.width / 2,
				stackTop);
	}
}
