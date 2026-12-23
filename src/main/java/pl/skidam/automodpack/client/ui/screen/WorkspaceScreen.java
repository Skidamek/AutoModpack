package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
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

	/** Lays a timeline from the header to {@code rail}, with {@code selected} picked; -1 picks nothing. */
	protected final void showTimeline(
			List<TimelineList.Event> events,
			ActionRow rail,
			int selected,
			boolean reveal,
			IntConsumer picked,
			IntConsumer opened) {
		TimelineList timeline = showList(
				new TimelineList(
						this.minecraft, this.width, this.height, pageWidth(), PAGE_TOP, railTop(rail) - 4, events,
						picked, opened));
		if (selected < 0) return;
		timeline.setSelected(timeline.children().get(timeline.entryOf(selected)));
		if (reveal) timeline.revealEvent(selected);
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
