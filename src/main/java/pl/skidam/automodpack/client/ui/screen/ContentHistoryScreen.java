package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.client.PackWorkspace;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;

/**
 * The one journal timeline of one installed pack. Every entry shows its own patch notes inline, so
 * history and patch notes are one screen; opening an entry reveals its recorded content diff.
 */
public final class ContentHistoryScreen extends WorkspaceScreen {
	private static final int ROW_HEIGHT = 56;
	// Rows carry the notes' first lines; the entry detail carries every line.
	private static final int ROW_NOTES_LINES = 3;

	private final InstalledModpackController controller = new InstalledModpackController();
	private final List<JournalEntry> entries;
	private final long currentSeq;
	private final String modpackName;
	private final Set<Long> restorableSeqs;
	private final Consumer<JournalEntry> restore;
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
	}

	@Override
	protected void init() {
		super.init();
		int width = RowListWidget.plainTextWidth(pageWidth());
		int currentIndex = -1;
		List<RowListWidget.Row> rows = new ArrayList<>(entries.size());
		for (int index = 0; index < entries.size(); index++) {
			rows.add(row(entries.get(index), width));
			if (isCurrent(entries.get(index))) currentIndex = index;
		}
		ActionRow[] rail = {backRow()};
		// The list fills the space between the header and the pinned actions; only a real overflow scrolls.
		buildList(ROW_HEIGHT, PAGE_TOP, railTop(rail) - 6, rows, this::openEntry, currentIndex);
		rail(rail);
	}

	/** One journal entry as a self-contained row: date, first note lines, and the diff summary. */
	private RowListWidget.Row row(JournalEntry entry, int width) {
		List<MutableComponent> lines = new ArrayList<>();
		String updated = VersionedText.str("automodpack.history.updated", UiFormat.formatInstant(entry.createdAt()));
		String badgeKey = null;
		if (isCurrent(entry)) {
			badgeKey = "automodpack.history.current";
		} else if (restore != null && restorableSeqs.contains(entry.seq())) {
			badgeKey = "automodpack.history.hadThis";
		}
		MutableComponent header;
		if (badgeKey != null) {
			MutableComponent badge = VersionedText.literal(VersionedText.str(badgeKey) + " · ")
					.withStyle(isCurrent(entry) ? ChatFormatting.GREEN : ChatFormatting.YELLOW);
			badge.append(
					VersionedText.literal(truncateToWidth(this.font, updated, width - this.font.width(badge)))
							.withStyle(ChatFormatting.GRAY));
			header = badge;
		} else if (restore != null) {
			String badge = " · " + VersionedText.str("automodpack.history.notRestorable");
			header = VersionedText.literal(truncateToWidth(this.font, updated, width - this.font.width(badge)))
					.withStyle(ChatFormatting.GRAY);
			header.append(VersionedText.literal(badge).withStyle(ChatFormatting.GRAY));
		} else {
			header = VersionedText.literal(truncateToWidth(this.font, updated, width)).withStyle(ChatFormatting.GRAY);
		}
		lines.add(header);
		if (entry.notes().isBlank()) {
			lines.add(VersionedText.text("automodpack.history.noPatchNotes").withStyle(ChatFormatting.GRAY));
		} else {
			lines.addAll(MarkdownText.lines(this.font, entry.notes(), width, ROW_NOTES_LINES, true));
		}
		JournalEntry.Summary summary = entry.summary();
		String diff = ChangeSummary.diffLine(summary.added(), summary.changed(), summary.removed(), 0, 0);
		lines.add(VersionedText.literal(truncateToWidth(this.font, diff, width)).withStyle(ChatFormatting.GRAY));
		if (restore != null && !restorableSeqs.contains(entry.seq()) && !isCurrent(entry)) {
			return new RowListWidget.Row(lines, VersionedText.text("automodpack.history.notRestorableTooltip"));
		}
		return new RowListWidget.Row(lines);
	}

	private boolean isCurrent(JournalEntry entry) {
		return entry.seq() == currentSeq;
	}

	private void openEntry(int index) {
		JournalEntry entry = entries.get(index);
		Component heading = VersionedText
				.text("automodpack.history.detailsTitle", UiFormat.formatInstant(entry.createdAt()));
		ChangeBrowserScreen.BrowserAction restoreAction = restorableSeqs.contains(entry.seq()) && restore != null
				? new ChangeBrowserScreen.BrowserAction(VersionedText.text("automodpack.history.restore"), screen -> {
					if (restoreInFlight) return;
					restoreInFlight = true;
					restore.accept(entry);
				}, true)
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

	/** Resolves the cached Modrinth/CurseForge page references off the render thread, then opens the shared browser. */
	private void openBrowserScreen(
			Component heading,
			Component description,
			String notes,
			ChangeSet changes,
			ChangeBrowserScreen.BrowserAction restoreAction,
			JournalEntry entry) {
		JournalEntry current = restoreAction != null ? currentEntry() : null;
		task(() -> {
			ChangeSet referenced = controller.workspace().withCachedReferences(changes);
			ChangeSet restoreDiff = current == null ? null
					: controller.workspace()
							.withCachedReferences(controller.workspace().generationDiff(current, entry));
			ChangeSet allFiles = controller.workspace()
					.withCachedReferences(controller.workspace().generationContents(entry));
			return new BrowserData(referenced, restoreDiff, allFiles);
		}, data -> {
			List<ChangeBrowserScreen.BrowserView> views = new ArrayList<>();
			views.add(
					new ChangeBrowserScreen.BrowserView(
							VersionedText.text("automodpack.browser.view.updateChanges"), description,
							data.referenced()));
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
					this, heading, description, data.referenced(), Map.of(), restoreAction, notes, 0, "")
					.withViews(views);
			ScreenImpl.setScreen(browser);
		});
	}

	private record BrowserData(ChangeSet referenced, ChangeSet restoreDiff, ChangeSet allFiles) {}

	@Override
	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		String title = VersionedText.str(
				modpackName.isBlank() ? "automodpack.history.title" : "automodpack.history.titleNamed", modpackName);
		drawPageHeader(
				matrices, VersionedText.literal(title), VersionedText.text("automodpack.history.description"), 0,
				mouseX, mouseY);
		if (entries.isEmpty()) {
			drawCenteredTextWithShadow(
					matrices, this.font, VersionedText.text("automodpack.history.empty").withStyle(ChatFormatting.GRAY),
					this.width / 2, PAGE_TOP + 24, TextColors.WHITE);
		}
	}
}
