package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.screen.ChangeBrowserScreen.BrowserView;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;

/**
 * The versions one pack's server published, newest first, with the first line of their patch notes. Opening one shows
 * all its notes and its files.
 */
public final class ContentHistoryScreen extends WorkspaceScreen {
	private final InstalledModpackController controller = new InstalledModpackController();
	private final List<JournalEntry> entries;
	private final long currentSeq;
	private final String modpackName;
	private final Set<Long> restorableSeqs;
	private final BiConsumer<JournalEntry, Runnable> restore;
	private ActionDefinition use;
	private int selected;
	private boolean revealSelection = true;
	private boolean restoreInFlight;

	public ContentHistoryScreen(Screen parent, HistoryViewRequest request) {
		super(parent, request.closed(), VersionedText.text("automodpack.history.title"));
		List<JournalEntry> newestFirst = new ArrayList<>(request.journal());
		Collections.reverse(newestFirst);
		this.entries = List.copyOf(newestFirst);
		this.currentSeq = request.currentSeq();
		this.modpackName = request.modpackName();
		this.restorableSeqs = request.restorableSeqs();
		this.restore = request.restore();
		this.selected = entries.isEmpty() ? -1 : Math.max(0, entries.indexOf(currentEntry()));
	}

	@Override
	protected void init() {
		super.init();
		ActionDefinition seeChanges = seeChangesAction(() -> openEntry(entries.get(selected)));
		use = restore == null ? null : action("automodpack.history.restore", () -> restore(entries.get(selected)));
		ActionRow page = use == null ? row(backAction(), seeChanges) : row(backAction(), seeChanges, use);
		showTimeline(
				entries.stream().map(this::event).toList(), page, selected, revealSelection, this::select,
				index -> openEntry(entries.get(index)), index -> details(entries.get(index)));
		revealSelection = false;
		rail(page);
		seeChanges.widget().active = selected >= 0;
		updateButton();
	}

	private TimelineList.Event event(JournalEntry entry) {
		return VersionRows.event(
				this.font, timelineWidth(), entry.createdAt(), "", entry.notes(), entry.summary(), badge(entry),
				isCurrent(entry));
	}

	private MutableComponent badge(JournalEntry entry) {
		if (isCurrent(entry)) {
			return VersionedText.text("automodpack.stateHistory.badgeCurrent").withStyle(ChatFormatting.GREEN);
		}
		if (canRestore(entry)) {
			return VersionedText.text("automodpack.history.hadThis").withStyle(ChatFormatting.YELLOW);
		}
		return restore == null ? null : VersionRows.filesGone();
	}

	private EventDetails details(JournalEntry entry) {
		JournalEntry.Summary changes = entry.summary();
		return new EventDetails(
				VersionRows.title("", entry.notes()), when(entry.createdAt(), badge(entry)), entry.notes(),
				PackWorkspace.journalChangeSet(entry.changes()).changes(), EventDetails.count(changes),
				total(changes.added(), changes.changed(), changes.removed()));
	}

	private void select(int index) {
		if (selected == index) return;
		selected = index;
		updateButton();
	}

	private void updateButton() {
		if (use == null) return;
		JournalEntry entry = selected < 0 ? null : entries.get(selected);
		use.widget().active = entry != null && canRestore(entry);
		if (entry == null) return;
		String reason = "automodpack.history.notRestorableTooltip";
		if (canRestore(entry)) reason = "automodpack.stateHistory.restoreReady";
		if (isCurrent(entry)) reason = "automodpack.stateHistory.restoreCurrent";
		setTooltip(use.widget(), VersionedText.text(reason));
	}

	private boolean canRestore(JournalEntry entry) {
		return restore != null && restorableSeqs.contains(entry.seq()) && !isCurrent(entry);
	}

	/** Opens the restore preview; a second press waits until the first one is declined or done. */
	private void restore(JournalEntry entry) {
		if (restoreInFlight) return;
		restoreInFlight = true;
		restore.accept(entry, () -> restoreInFlight = false);
	}

	private boolean isCurrent(JournalEntry entry) {
		return entry.seq() == currentSeq;
	}

	/** Loads the restore diff and full generation contents off the render thread; the browser resolves cached references. */
	private void openEntry(JournalEntry entry) {
		boolean restorable = canRestore(entry);
		JournalEntry current = restorable ? currentEntry() : null;
		ChangeSet changes = PackWorkspace.journalChangeSet(entry.changes());
		task(() -> {
			List<BrowserView> views = new ArrayList<>();
			views.add(view("changes", "details", changes));
			PackWorkspace workspace = controller.workspace();
			ChangeSet restoreDiff = current == null ? null : workspace.generationDiff(current, entry);
			if (restoreDiff != null) views.add(view("restoreDiff", "restoreDiff", restoreDiff));
			ChangeSet allFiles = workspace.generationContents(entry);
			if (allFiles != null) views.add(view("allFiles", "allFiles", allFiles));
			return views;
		}, views -> {
			Component heading = VersionedText
					.text("automodpack.history.detailsTitle", UiFormat.formatInstant(entry.createdAt()));
			ChangeBrowserScreen browser = new ChangeBrowserScreen(
					this, heading, views.get(0).description(), changes, Map.of()).withNotes(entry.notes())
					.withViews(views);
			if (restorable) {
				browser.withAction(
						new ChangeBrowserScreen.BrowserAction(
								VersionedText.text("automodpack.history.restore"), screen -> restore(entry)));
			}
			ScreenImpl.setScreen(browser);
		});
	}

	private static BrowserView view(String kind, String descriptionKey, ChangeSet changes) {
		return new BrowserView(
				kind, VersionedText.text("automodpack.history." + descriptionKey + "Description"), changes);
	}

	private JournalEntry currentEntry() {
		return entries.stream().filter(this::isCurrent).findFirst().orElse(null);
	}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String title = VersionedText.str(
				modpackName.isBlank() ? "automodpack.history.title" : "automodpack.history.titleNamed", modpackName);
		drawPageHeader(
				matrices, VersionedText.literal(title), UiFormat.plural(entries.size(), "automodpack.history.versions"),
				0, mouseX, mouseY);
		drawDetails(matrices);
		if (entries.isEmpty()) drawEmpty(matrices, "automodpack.history.empty");
	}
}
