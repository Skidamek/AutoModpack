package pl.skidam.automodpack.client.ui.screen;

import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * The frame the pack manager's list screens share: the centered title and subtitle, one pick list that fills the gap
 * above the pinned action rail, that rail, the Back action, and a close callback that runs at most once. Screens keep
 * their rows, labels and actions; this owns the frame, the list scroll, and the single armed slot destructive list
 * actions confirm through.
 */
abstract class WorkspaceScreen extends VersionedScreen {
	private static final int RAIL_BOTTOM = 28;

	private final Screen parent;
	private final Runnable closed;
	private final int contentWidth;
	private RowListWidget list;
	private boolean closedRan;
	private Object armed;

	protected WorkspaceScreen(Screen parent, Runnable closed, Component title, int contentWidth) {
		super(title);
		this.parent = parent;
		this.closed = closed;
		this.contentWidth = contentWidth;
	}

	protected final int contentWidth() {
		return contentWidth;
	}

	/** Draws the centered title and optional subtitle at this screen's own vertical rhythm. */
	protected final void header(
			VersionedMatrices matrices,
			Component title,
			int titleY,
			Component subtitle,
			int subtitleY) {
		drawCenteredTextWithShadow(
				matrices, this.font, VersionedText.literal(truncateToWidth(this.font, title.getString(), contentWidth))
						.withStyle(ChatFormatting.BOLD),
				this.width / 2, titleY, TextColors.WHITE);
		if (subtitle != null) {
			drawCenteredTextWithShadow(
					matrices, this.font,
					VersionedText.literal(truncateToWidth(this.font, subtitle.getString(), contentWidth))
							.withStyle(ChatFormatting.GRAY),
					this.width / 2, subtitleY, TextColors.WHITE);
		}
	}

	/** Lays the pick list in [top, bottom], keeping the previous scroll and the same picked row across a rebuild. */
	protected final RowListWidget buildList(
			int rowHeight,
			int top,
			int bottom,
			List<RowListWidget.Row> rows,
			IntConsumer picked,
			int selectedIndex) {
		double scroll = list == null ? 0 : list.preservedScrollAmount();
		boolean first = list == null;
		list = this.addRenderableWidget(
				new RowListWidget(
						this.minecraft, this.width, this.height, contentWidth, 0, top, bottom, rowHeight, rows,
						picked));
		list.restoreScrollAmount(scroll);
		if (selectedIndex >= 0 && selectedIndex < list.children().size()) {
			list.setSelected(list.children().get(selectedIndex));
			if (first) list.revealRow(selectedIndex);
		}
		return list;
	}

	/** Where the bottom rail's top edge sits for these action rows. */
	protected final int railTop(ActionRow... rows) {
		return actionAreaTop(ActionAreaLayout.FOOTER_RAIL, this.height - RAIL_BOTTOM, rows);
	}

	/** Registers the bottom action rail and returns the widgets it built. */
	protected final List<AbstractWidget> rail(ActionRow... rows) {
		return addActionArea(ActionAreaLayout.FOOTER_RAIL, this.height - RAIL_BOTTOM, rows);
	}

	/** The Back button every list screen pins in its rail. */
	protected final ActionRow backRow() {
		return actionRow(
				ActionAreaLayout.RowKind.FOOTER,
				secondaryAction(VersionedText.text("automodpack.back"), press -> back()));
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
