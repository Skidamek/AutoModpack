package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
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
final class ServerPublishScreen extends VersionedScreen {
	private final ServerScreen server;
	private final Screen back;
	/** The version to go back to, or 0 for a new one. */
	private final long seq;
	private boolean asked;
	private Preview preview;
	private MutableComponent failure;
	private String notes = "";
	private Notice notice = Notice.ONLINE;
	private int titleTop;
	private int stackTop;

	ServerPublishScreen(ServerScreen server, Screen back, long seq, String when) {
		super(seq == 0 ? VersionedText.text("automodpack.server.publish")
				: VersionedText.text("automodpack.server.revertTitle", when));
		this.server = server;
		this.back = back;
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
		ActionRow[] rows = {
				actionRow(ActionAreaLayout.RowKind.AUXILIARY, optionalAction(players, press -> nextNotice())),
				actionRow(
						ActionAreaLayout.RowKind.FOOTER,
						secondaryAction(VersionedText.text("automodpack.cancel"), press -> onClose()),
						preview == null ? disabledAction(review) : optionalAction(review, press -> openFiles()),
						ready ? primaryAction(confirm, press -> confirm()) : disabledAction(confirm))};
		List<MutableComponent> body = body();
		Dialog dialog = layoutDialog(
				LINE_HEIGHT, body.size() * LINE_HEIGHT, LINE_HEIGHT + ActionAreaLayout.BUTTON_HEIGHT, rows);
		titleTop = dialog.titleTop();
		stackTop = dialog.stackTop();
		addDialogBody(dialog, body);
		int rail = Math.min(ActionAreaLayout.RAIL, dialogWidth());
		EditBox field = fieldWidget(
				(this.width - rail) / 2, stackTop + LINE_HEIGHT, rail, VersionedText.text("automodpack.server.notes"),
				null, ServerScreenJsons.MAX_NOTES);
		field.setValue(notes);
		field.setResponder(value -> notes = value);
		addActionAreaAt(dialog.actionsTop(), rows);
	}

	private void previewed(Reply reply) {
		endBusy();
		preview = reply.preview;
		failure = reply.result == Result.OK ? null : ServerScreen.describe(reply, null);
		if (ScreenImpl.currentScreen() == this) rebuild();
	}

	private List<MutableComponent> body() {
		if (failure != null) {
			return wrapParagraph(this.font, failure.getString(), dialogWidth(), ChatFormatting.RED);
		}
		// The empty line is where the busy status draws itself.
		if (preview == null) return List.of(blankLine());
		List<MutableComponent> lines = new ArrayList<>();
		lines.add(ChangeSummary.diffLine(this.font, dialogWidth(), preview.added, preview.modified, preview.removed));
		if (preview.refusal != null) {
			lines.add(blankLine());
			lines.addAll(wrapParagraph(this.font, preview.refusal, dialogWidth(), ChatFormatting.RED));
		}
		for (Problem problem : preview.problems) {
			lines.add(blankLine());
			lines.addAll(
					wrapParagraph(
							this.font, problem.headline, dialogWidth(),
							problem.byDefault ? ChatFormatting.RED : ChatFormatting.YELLOW));
			for (String line : problem.lines) {
				lines.addAll(wrapParagraph(this.font, line, dialogWidth(), ChatFormatting.WHITE));
			}
		}
		if (preview.notesFromFile) {
			lines.add(blankLine());
			lines.addAll(
					wrapParagraph(
							this.font, VersionedText.str("automodpack.server.notesFromFile"), dialogWidth(),
							ChatFormatting.GRAY));
		}
		return lines;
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
						preview.changes, preview.groupNames, null, "", 0, "").withoutLocalLookups());
	}

	/** The usual description, or how many files of a very large list the server left out. */
	static MutableComponent filesDescription(String key, int hidden) {
		return hidden == 0 ? VersionedText.text(key) : VersionedText.text("automodpack.server.hiddenFiles", hidden);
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
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.text("automodpack.server.notes").withStyle(ChatFormatting.GRAY),
				this.width / 2, stackTop, TextColors.WHITE);
	}

	@Override
	public void onClose() {
		ScreenImpl.setScreen(back);
	}
}
