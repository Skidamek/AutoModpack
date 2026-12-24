package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.client.ui.widget.TextScrollWidget;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack.client.ui.widget.UniformList;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * The page frame the pack manager's list screens share: the header band, one pick list that fills the gap
 * above the pinned action rail, that rail, the Back action, and a close callback that runs at most once. Screens keep
 * their rows, labels and actions; this owns the frame and the list scroll.
 */
abstract class WorkspaceScreen extends VersionedScreen {
	private static final int RAIL_BOTTOM = 28;
	/** Half of the smallest supported page (480 wide), so the tooltip never covers it. */
	private static final int TOOLTIP_WIDTH = 240;

	private final Screen parent;
	private final Runnable closed;
	private UniformList<?> list;
	private boolean closedRan;
	private IntFunction<EventDetails> details;
	private EventDetails shownDetails;
	private TextScrollWidget detailsBody;
	private int shownEvent = -1;
	private int bandTop;
	private int bandBottom;
	private int detailsBottom;

	protected WorkspaceScreen(Screen parent, Runnable closed, Component title) {
		super(title);
		this.parent = parent;
		this.closed = closed;
	}

	/** Lays the pick list in [top, bottom], keeping the previous scroll and the same picked row across a rebuild. */
	protected final RowListWidget buildList(
			int rowHeight,
			int top,
			int bottom,
			List<RowListWidget.Row> rows,
			IntConsumer picked,
			int selectedIndex) {
		boolean first = list == null;
		RowListWidget built = showList(
				new RowListWidget(
						this.minecraft, this.width, this.height, pageWidth(), 0, top, bottom, rowHeight, rows, picked));
		if (selectedIndex >= 0 && selectedIndex < built.children().size()) {
			built.setSelected(built.children().get(selectedIndex));
			if (first) built.revealRow(selectedIndex);
		}
		return built;
	}

	/** From this page width on, a timeline shares it with the details of its selected event. */
	private static final int SPLIT_PAGE = 460;
	private static final int SPLIT_PAGE_MAX = 640;
	private static final int SPLIT_LIST_MAX = 280;
	/** Between a list and its details: the scrollbar, the line and the room around them. */
	protected static final int SPLIT_GAP = 28;
	protected static final int DETAILS_TOP = 6;
	private static final int DETAILS_WHEN = 12;
	private static final int DETAILS_BODY = 28;
	protected static final int DETAILS_TOTAL = 22;

	/** Whether this page is wide enough for a list and its details beside it. */
	protected final boolean split() {
		return this.width - 20 >= SPLIT_PAGE;
	}

	protected final int splitWidth() {
		return Math.min(this.width - 20, SPLIT_PAGE_MAX);
	}

	protected final int splitLeft() {
		return (this.width - splitWidth()) / 2;
	}

	/** How wide the rows of a list with details are on this page. */
	protected final int timelineWidth() {
		return split() ? Math.min(splitWidth() * 45 / 100, SPLIT_LIST_MAX) : pageWidth();
	}

	protected final int detailsLeft() {
		return splitLeft() + timelineWidth() + SPLIT_GAP;
	}

	protected final int detailsWidth() {
		return splitLeft() + splitWidth() - detailsLeft();
	}

	/**
	 * Lays a timeline from the header to {@code rail}, with {@code selected} picked; -1 picks nothing. A wide page shows
	 * {@code details} of the picked event beside it.
	 */
	protected final void showTimeline(
			List<TimelineList.Event> events,
			ActionRow rail,
			int selected,
			boolean reveal,
			IntConsumer picked,
			IntConsumer opened,
			IntFunction<EventDetails> details) {
		boolean split = split();
		int bottom = railTop(rail) - 4;
		this.details = split ? details : null;
		shownDetails = null;
		detailsBody = null;
		shownEvent = -1;
		// Rows are centered in the list's window, which also has to hold the scrollbar beside them.
		int left = split ? splitLeft() - SPLIT_GAP / 2 : 0;
		int window = split ? timelineWidth() + SPLIT_GAP : this.width;
		TimelineList timeline = new TimelineList(
				this.minecraft, left, window, this.height, timelineWidth(), PAGE_TOP, bottom, events, index -> {
					picked.accept(index);
					showDetails(index);
				}, opened);
		if (split) timeline.shareBackdrop();
		showList(timeline);
		bandTop = timeline.viewportTop();
		bandBottom = timeline.viewportBottom();
		detailsBottom = bottom;
		if (selected < 0) return;
		timeline.setSelected(timeline.children().get(timeline.entryOf(selected)));
		if (reveal) timeline.revealEvent(selected);
	}

	private void showDetails(int event) {
		if (details == null) return;
		shownEvent = event;
		shownDetails = details.apply(event);
		if (detailsBody != null) this.removeWidget(detailsBody);
		int top = PAGE_TOP + DETAILS_TOP + DETAILS_BODY;
		int bottom = detailsBottom - DETAILS_TOTAL - 4;
		int room = Math.max(0, bottom - top) / LINE_HEIGHT;
		boolean cut = this.font.width(bold(shownDetails.title())) > detailsWidth();
		detailsBody = addColumnBody(
				detailsLeft(), detailsWidth(), top, bottom,
				shownDetails.lines(this.font, columnTextWidth(detailsWidth()), room, cut));
	}

	/** Shows the selected event's details again after they changed. */
	protected final void refreshDetails() {
		if (shownEvent >= 0) showDetails(shownEvent);
	}

	protected static MutableComponent bold(MutableComponent text) {
		return VersionedText.literal(text.getString()).withStyle(ChatFormatting.BOLD);
	}

	@Override
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		if (details == null) return;
		drawSplitFrame(matrices, bandTop, bandBottom, detailsBottom);
		if (shownDetails == null) return;
		int left = detailsLeft();
		int width = detailsWidth();
		int totalTop = detailsBottom - DETAILS_TOTAL;
		matrices.fill(left, totalTop, left + width, totalTop + 1, DIVIDER);
	}

	/** The band behind a list and its details, and the line between them. */
	protected final void drawSplitFrame(VersionedMatrices matrices, int top, int bottom, int linesBottom) {
		ListChrome.drawBackdrop(matrices, 0, top, this.width, bottom);
		ListChrome.drawSeparators(matrices, 0, top, this.width, bottom);
		int line = splitLeft() + timelineWidth() + SPLIT_GAP * 2 / 3;
		matrices.fill(line, PAGE_TOP + DETAILS_TOP, line + 1, linesBottom - DETAILS_TOP, DIVIDER);
	}

	/** The bold title of a details column, cut to {@code width}. */
	protected final void drawDetailsTitle(VersionedMatrices matrices, String text, int left, int top, int width) {
		MutableComponent title = bold(VersionedText.literal(text));
		if (this.font.width(title) > width) {
			// Bold letters are a pixel wider each, so the cut leaves room for them.
			title = bold(VersionedText.literal(truncateToWidth(this.font, text, Math.max(1, width * 5 / 6))));
		}
		drawTextWithShadow(matrices, this.font, title, left, top, TextColors.WHITE);
	}

	/** The details' title, date and totals; a screen with a timeline draws them with its header. */
	protected final void drawDetails(VersionedMatrices matrices) {
		if (shownDetails == null) return;
		int left = detailsLeft();
		int width = detailsWidth();
		int top = PAGE_TOP + DETAILS_TOP;
		drawDetailsTitle(matrices, shownDetails.title().getString(), left, top, width);
		drawTextWithShadow(matrices, this.font, shownDetails.when(), left, top + DETAILS_WHEN, TextColors.LIGHT_GRAY);
		drawTextWithShadow(
				matrices, this.font, shownDetails.total(), left, detailsBottom - DETAILS_TOTAL + 8, TextColors.WHITE);
	}

	/** The line under a details title: when it was, then its badge. */
	protected static MutableComponent when(Instant at, Component badge) {
		MutableComponent line = VersionedText.literal(UiFormat.formatDay(at) + " " + UiFormat.formatTime(at));
		return badge == null ? line : line.append(VersionedText.literal("   ")).append(badge);
	}

	/** The change counts under the details, as wide as they can be. */
	protected final MutableComponent total(int added, int changed, int removed) {
		return ChangeSummary.diffLine(this.font, Math.max(1, detailsWidth()), added, changed, removed);
	}

	protected final ActionDefinition seeChangesAction(Runnable open) {
		return optionalAction(VersionedText.text("automodpack.history.seeChanges"), press -> open.run());
	}

	/** Adds the page's list with the scroll of the one it replaces. */
	protected final <L extends UniformList<?>> L showList(L next) {
		double scroll = list == null ? 0 : list.preservedScrollAmount();
		this.addRenderableWidget(next);
		next.restoreScrollAmount(scroll);
		list = next;
		return next;
	}

	/** One centered line saying how an action went; one too long for the page keeps its full text in a tooltip. */
	protected final void drawOutcome(VersionedMatrices matrices, Component outcome, int y, int mouseX, int mouseY) {
		String full = outcome.getString();
		String line = truncateToWidth(this.font, full, pageWidth());
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(line).withStyle(outcome.getStyle()), this.width / 2, y,
				TextColors.WHITE);
		if (!line.equals(full) && mouseY >= y && mouseY < y + LINE_HEIGHT) {
			showComponentTooltip(
					VersionedText.literal(String.join("\n", wrapToWidth(this.font, full, TOOLTIP_WIDTH))), mouseX,
					mouseY);
		}
	}

	/** The page header, whose description gives way to the running action or to how the last one went. */
	protected final void drawStatusHeader(
			VersionedMatrices matrices,
			Component description,
			Component outcome,
			int mouseX,
			int mouseY) {
		boolean replaced = isBusyVisible() || outcome != null;
		drawPageHeader(matrices, this.title, replaced ? null : description, 0, mouseX, mouseY);
		if (isBusyVisible()) {
			drawBusyStatus(matrices, PAGE_SUBTITLE_Y);
		} else if (outcome != null) {
			drawOutcome(matrices, outcome, PAGE_SUBTITLE_Y, mouseX, mouseY);
		}
	}

	/** Where the bottom rail's top edge sits for these action rows. */
	protected final int railTop(ActionRow... rows) {
		return actionAreaTop(this.height - RAIL_BOTTOM, rows);
	}

	/** Registers the bottom action rail and returns the widgets it built. */
	protected final List<AbstractWidget> rail(ActionRow... rows) {
		return addActionArea(this.height - RAIL_BOTTOM, rows);
	}

	/** The Back button that leads every page's footer row. */
	protected final ActionDefinition backAction() {
		return secondaryAction(VersionedText.text("automodpack.back"), press -> back());
	}

	/** A footer row holding only Back, for pages with no other actions. */
	protected final ActionRow backRow() {
		return actionRow(ActionAreaLayout.RowKind.FOOTER, backAction());
	}

	/** Runs the close callback at most once, then returns to the parent screen. */
	protected final void back() {
		if (isScreenClosed()) return;
		runClosed();
		ScreenImpl.setScreen(parent);
	}

	/** The close callback at most once; a failure path calls this so a screen that never saw Back still reports. */
	protected final void runClosed() {
		if (closedRan) return;
		closedRan = true;
		if (closed != null) closed.run();
	}

	/** Enter opens the row the arrow keys moved to. */
	@Override
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		if (super.onKeyPress(keyCode, scanCode, modifiers)) return true;
		return isEnterKey(keyCode) && list != null && getFocused() == list && list.pickSelected();
	}

	@Override
	public void onClose() {
		back();
	}
}
