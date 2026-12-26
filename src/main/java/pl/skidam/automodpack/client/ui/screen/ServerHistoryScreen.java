package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen.BrowserAction;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen.BrowserView;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Entry;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Version;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;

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
	/** The version whose file names are on their way, 0 for none: one at a time, so quick scrolling asks only where it stops. */
	private long askedFiles;
	private final Map<Long, List<ChangeSet.Change>> files = new HashMap<>();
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
		List<ActionDefinition> buttons = new ArrayList<>(List.of(backAction()));
		if (selected >= 0) buttons.add(seeChangesAction(() -> open(selected)));
		if (entries != null && server.allows(Action.STORAGE)) {
			buttons.add(
					action(
							"automodpack.server.storage",
							() -> ScreenImpl.setScreen(new ServerStorageScreen(server, this, guard))));
		}
		ActionRow rail = row(buttons);
		if (entries != null) {
			showTimeline(
					entries.stream().map(this::event).toList(), rail, selected, revealSelection, this::select,
					this::open, index -> details(entries.get(index)));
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

	private void select(int index) {
		selected = index;
		askForFiles(entries.get(index));
	}

	/** The list only counts the files of a version, so their names come when the player looks at it. */
	private void askForFiles(Entry entry) {
		if (askedFiles != 0 || files.containsKey(entry.seq)) return;
		askedFiles = entry.seq;
		Request request = ServerScreen.request(Action.VERSION);
		request.seq = entry.seq;
		server.ask(request, reply -> {
			askedFiles = 0;
			boolean answered = reply.result == Result.OK && reply.version != null;
			if (answered) files.put(entry.seq, reply.version.changes.changes());
			Entry shown = entries.get(selected);
			if (shown.seq != entry.seq) {
				askForFiles(shown);
			} else if (answered && ScreenImpl.currentScreen() == this) {
				refreshDetails();
			}
		});
	}

	private EventDetails details(Entry entry) {
		JournalEntry.Summary changes = changes(entry);
		return new EventDetails(
				VersionRows.title(prefix(entry), entry.notes), when(Instant.parse(entry.createdAt), badge(entry)),
				entry.notes, files.getOrDefault(entry.seq, List.of()), EventDetails.count(changes),
				total(changes.added(), changes.changed(), changes.removed()));
	}

	private TimelineList.Event event(Entry entry) {
		return VersionRows.event(
				this.font, timelineWidth(), Instant.parse(entry.createdAt), prefix(entry), entry.notes, changes(entry),
				badge(entry), entry.seq == currentSeq);
	}

	private static String prefix(Entry entry) {
		return "#" + entry.seq + " · ";
	}

	private static JournalEntry.Summary changes(Entry entry) {
		return new JournalEntry.Summary(entry.added, entry.changed, entry.removed);
	}

	private MutableComponent badge(Entry entry) {
		if (entry.seq == currentSeq) {
			return VersionedText.text("automodpack.history.current").withStyle(ChatFormatting.GREEN);
		}
		return entry.restorable ? null : VersionRows.filesGone();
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
		List<BrowserView> views = new ArrayList<>(List.of(new BrowserView("changes", description, version.changes)));
		ChangeBrowserScreen browser = new ChangeBrowserScreen(
				this, VersionedText.text("automodpack.history.detailsTitle", when), description, version.changes,
				Map.of()).withNotes(version.notes).withoutLocalLookups();
		if (entry.restorable && version.restore != null) {
			MutableComponent restore = ServerPublishScreen
					.filesDescription("automodpack.server.restoreDescription", version.hiddenRestore);
			views.add(new BrowserView("restoreDiff", restore, version.restore));
			browser.withAction(
					new BrowserAction(
							VersionedText.text("automodpack.history.restore"),
							screen -> ScreenImpl.setScreen(new ServerPublishScreen(server, screen, entry.seq, when))));
		}
		if (entry.seq == currentSeq && server.allows(Action.NOTES)) {
			browser.withAction(
					new BrowserAction(
							VersionedText.text("automodpack.server.editNotes"), screen -> ScreenImpl.setScreen(
									new ServerNotesScreen(server, screen, guard, version.notes, notesFromFile))));
		}
		return browser.withViews(views);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		Component versions = entries == null ? VersionedText.literal("")
				: UiFormat.plural(entries.size(), "automodpack.history.versions");
		drawStatusHeader(matrices, versions, failure, mouseX, mouseY);
		drawDetails(matrices);
		if (entries != null && entries.isEmpty()) drawEmpty(matrices, "automodpack.history.empty");
	}
}
