package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.client.ui.widget.UniformList;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * The page frame the pack manager's list screens share: the header band, one pick list that fills the gap
 * above the pinned action rail, that rail, the Back action, and a close callback that runs at most once. Screens keep
 * their rows, labels and actions; this owns the frame, the list scroll, and the single armed slot destructive list
 * actions confirm through.
 */
abstract class WorkspaceScreen extends VersionedScreen {
	private static final int RAIL_BOTTOM = 28;

	private final Screen parent;
	private final Runnable closed;
	private UniformList<?> list;
	private boolean closedRan;
	private Object armed;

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

	/** Adds the page's list with the scroll of the one it replaces. */
	protected final <L extends UniformList<?>> L showList(L next) {
		double scroll = list == null ? 0 : list.preservedScrollAmount();
		this.addRenderableWidget(next);
		next.restoreScrollAmount(scroll);
		list = next;
		return next;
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

	@Override
	public void onClose() {
		back();
	}

	protected final boolean isArmed(Object action) {
		return armed == action;
	}

	/**
	 * The shared two-click rule: the first press arms exactly this action and returns false, the second press of the
	 * same action disarms and returns true. Arming one action always clears the one before it.
	 */
	protected final boolean confirm(Object action) {
		boolean fire = armed == action;
		armed = null;
		if (!fire) armed = action;
		return fire;
	}

	/** Clears the confirmation; a selection change or leaving the screen calls this. */
	protected final void disarm() {
		armed = null;
	}
}
