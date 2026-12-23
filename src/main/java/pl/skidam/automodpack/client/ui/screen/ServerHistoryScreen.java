package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Entry;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Version;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** The versions this server published, newest first; opening one shows its files and offers to go back to it. */
final class ServerHistoryScreen extends WorkspaceScreen {
	private final ServerScreen server;
	private boolean asked;
	private List<Entry> entries;
	private long currentSeq;
	private String guard;
	private boolean notesFromFile;
	private MutableComponent failure;
	private int selected = -1;
	private boolean revealSelection = true;

	ServerHistoryScreen(ServerScreen server) {
		super(server, null, VersionedText.text("automodpack.history.title"));
		this.server = server;
	}

	@Override
	protected void init() {
		super.init();
		if (!asked) {
			asked = true;
			beginBusy();
			server.ask(ServerScreen.request(Action.HISTORY), this::loaded);
		}
		ActionRow rail = entries == null || !server.allows(Action.STORAGE) ? backRow()
				: actionRow(
						ActionAreaLayout.RowKind.FOOTER, backAction(),
						optionalAction(
								VersionedText.text("automodpack.server.storage"),
								press -> ScreenImpl.setScreen(new ServerStorageScreen(server, this, guard))));
		if (entries != null) {
			showTimeline(
					entries.stream().map(this::event).toList(), rail, selected, revealSelection,
					index -> selected = index, this::open);
			revealSelection = false;
		}
		rail(rail);
	}

	private void loaded(Reply reply) {
		endBusy();
		if (reply.history == null) {
			failure = ServerScreen.describe(reply, null);
			return;
		}
		entries = new ArrayList<>(reply.history.entries);
		Collections.reverse(entries);
		currentSeq = reply.history.currentSeq;
		guard = reply.history.guard;
		notesFromFile = reply.history.notesFromFile;
		selected = entries.isEmpty() ? -1 : 0;
		for (int index = 0; index < entries.size(); index++) {
			if (entries.get(index).seq == currentSeq) selected = index;
		}
		if (ScreenImpl.currentScreen() == this) rebuild();
	}

	private TimelineList.Event event(Entry entry) {
		boolean current = entry.seq == currentSeq;
		MutableComponent badge = null;
		if (current) {
			badge = VersionedText.text("automodpack.history.current").withStyle(ChatFormatting.GREEN);
		} else if (!entry.restorable) {
			badge = VersionRows.filesGone();
		}
		return VersionRows.event(
				this.font, pageWidth(), Instant.parse(entry.createdAt), "#" + entry.seq + " · ", entry.notes,
				new JournalEntry.Summary(entry.added, entry.changed, entry.removed), badge, current);
	}

	private void open(int index) {
		if (isBusy()) return;
		beginBusy();
		failure = null;
		Entry entry = entries.get(index);
		Request request = ServerScreen.request(Action.VERSION);
		request.seq = entry.seq;
		server.ask(request, reply -> {
			endBusy();
			if (ScreenImpl.currentScreen() != this) return;
			if (reply.result == Result.OK && reply.version != null) ScreenImpl.setScreen(browser(entry, reply.version));
			else failure = ServerScreen.describe(reply, null);
		});
	}

	private ChangeBrowserScreen browser(Entry entry, Version version) {
		String when = UiFormat.formatInstant(Instant.parse(entry.createdAt));
		MutableComponent description = ServerPublishScreen
				.filesDescription("automodpack.history.detailsDescription", version.hiddenChanges);
		List<ChangeBrowserScreen.BrowserView> views = new ArrayList<>();
		views.add(
				new ChangeBrowserScreen.BrowserView(
						VersionedText.text("automodpack.browser.view.changes"), description, version.changes));
		ChangeBrowserScreen.BrowserAction action = null;
		if (entry.restorable && version.restore != null) {
			views.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.restoreDiff"), ServerPublishScreen
									.filesDescription("automodpack.server.restoreDescription", version.hiddenRestore),
							version.restore));
			action = new ChangeBrowserScreen.BrowserAction(
					VersionedText.text("automodpack.history.restore"),
					screen -> ScreenImpl.setScreen(new ServerPublishScreen(server, screen, entry.seq, when)), true);
		}
		if (entry.seq == currentSeq && server.allows(Action.NOTES)) {
			action = new ChangeBrowserScreen.BrowserAction(
					VersionedText.text("automodpack.server.editNotes"),
					screen -> ScreenImpl
							.setScreen(new ServerNotesScreen(server, screen, guard, version.notes, notesFromFile)),
					true);
		}
		return new ChangeBrowserScreen(
				this, VersionedText.text("automodpack.history.detailsTitle", when), description, version.changes,
				Map.of(), action, version.notes, 0, "").withViews(views).withoutLocalLookups();
	}

	@Override
	public void tick() {
		super.tick();
		tickBusy(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		drawStatusHeader(matrices, VersionedText.text("automodpack.history.description"), failure, mouseX, mouseY);
		if (entries != null && entries.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.history.empty").withStyle(ChatFormatting.GRAY),
					this.width / 2, PAGE_TOP + 24, TextColors.WHITE);
		}
	}
}
