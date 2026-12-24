package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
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
	private AbstractWidget useButton;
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
		ActionRow page = restore == null ? actionRow(ActionAreaLayout.RowKind.FOOTER, backAction(), seeChanges)
				: actionRow(
						ActionAreaLayout.RowKind.FOOTER, backAction(), seeChanges,
						primaryAction(
								VersionedText.text("automodpack.history.restore"),
								press -> restore(entries.get(selected))));
		showTimeline(
				entries.stream().map(this::event).toList(), page, selected, revealSelection, this::select,
				index -> openEntry(entries.get(index)), index -> details(entries.get(index)));
		revealSelection = false;
		List<AbstractWidget> buttons = rail(page);
		seeChanges.widget().active = selected >= 0;
		useButton = restore == null ? null : buttons.get(2);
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
		if (useButton == null) return;
		JournalEntry entry = selected < 0 ? null : entries.get(selected);
		useButton.active = entry != null && canRestore(entry);
		if (entry == null) return;
		String reason = "automodpack.history.notRestorableTooltip";
		if (isCurrent(entry)) {
			reason = "automodpack.stateHistory.restoreCurrent";
		} else if (canRestore(entry)) {
			reason = "automodpack.stateHistory.restoreReady";
		}
		setTooltip(useButton, VersionedText.text(reason));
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

	private void openEntry(JournalEntry entry) {
		Component heading = VersionedText
				.text("automodpack.history.detailsTitle", UiFormat.formatInstant(entry.createdAt()));
		ChangeBrowserScreen.BrowserAction restoreAction = canRestore(entry)
				? new ChangeBrowserScreen.BrowserAction(
						VersionedText.text("automodpack.history.restore"), screen -> restore(entry), true)
				: null;
		openBrowserScreen(
				heading, VersionedText.text("automodpack.history.detailsDescription"), entry.notes(),
				PackWorkspace.journalChangeSet(entry.changes()), restoreAction, entry);
	}

	private JournalEntry currentEntry() {
		for (JournalEntry candidate : entries) {
			if (isCurrent(candidate)) return candidate;
		}
		return null;
	}

	/** Loads the restore diff and full generation contents off the render thread; the browser resolves cached references. */
	private void openBrowserScreen(
			Component heading,
			Component description,
			String notes,
			ChangeSet changes,
			ChangeBrowserScreen.BrowserAction restoreAction,
			JournalEntry entry) {
		JournalEntry current = restoreAction != null ? currentEntry() : null;
		task(() -> {
			ChangeSet restoreDiff = current == null ? null : controller.workspace().generationDiff(current, entry);
			ChangeSet allFiles = controller.workspace().generationContents(entry);
			return new BrowserData(restoreDiff, allFiles);
		}, data -> {
			List<ChangeBrowserScreen.BrowserView> views = new ArrayList<>();
			views.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.changes"), description, changes));
			if (data.restoreDiff() != null) {
				views.add(
						new ChangeBrowserScreen.BrowserView(
								VersionedText.text("automodpack.browser.view.restoreDiff"),
								VersionedText.text("automodpack.history.restoreDiffDescription"), data.restoreDiff()));
			}
			if (data.allFiles() != null) {
				views.add(
						new ChangeBrowserScreen.BrowserView(
								VersionedText.text("automodpack.browser.view.allFiles"),
								VersionedText.text("automodpack.history.allFilesDescription"), data.allFiles()));
			}
			ChangeBrowserScreen browser = new ChangeBrowserScreen(
					this, heading, description, changes, Map.of(), restoreAction, notes, 0, "").withViews(views);
			ScreenImpl.setScreen(browser);
		});
	}

	private record BrowserData(ChangeSet restoreDiff, ChangeSet allFiles) {}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String title = VersionedText.str(
				modpackName.isBlank() ? "automodpack.history.title" : "automodpack.history.titleNamed", modpackName);
		drawPageHeader(
				matrices, VersionedText.literal(title), UiFormat.plural(entries.size(), "automodpack.history.versions"),
				0, mouseX, mouseY);
		drawDetails(matrices);
		if (entries.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.history.empty").withStyle(ChatFormatting.GRAY),
					this.width / 2, PAGE_TOP + 24, TextColors.WHITE);
		}
	}
}
