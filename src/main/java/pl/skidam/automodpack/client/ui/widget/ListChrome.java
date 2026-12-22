package pl.skidam.automodpack.client.ui.widget;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;

/** Shared list look: vanilla colors plus a neutral wash, and the window geometry ({@link #listHeight}, {@link #windowTop}, {@link #scrollbarPosition}, {@link #scrollRange}) the lists share. */
public final class ListChrome {
	/** vanilla menu_list_background.png: flat black at 112/255 alpha. */
	public static final int BACKDROP = 0x70000000;
	/** vanilla header/footer_separator.png: a two-tone bevel - white at 51/255 on the outer row, black at 191/255 against the list. */
	public static final int SEPARATOR_EDGE = 0x33FFFFFF;
	public static final int SEPARATOR_INNER = 0xBF000000;
	private static final int ROW_FILL = 0x24000000;
	private static final int ROW_FILL_READONLY = 0x18000000;
	private static final int PANEL_FILL = 0x5A000000;
	private static final int SELECTION_FRAME = 0xFFFFFFFF;
	/** The pointer's row in a menu or plain list, which has no fill of its own at rest. */
	private static final int MENU_HIGHLIGHT = 0x26FFFFFF;
	public static final int TEXT_MUTED = 0xFF9E9E9E;
	public static final int TEXT_READONLY_TITLE = 0xFFC8C8C8;
	public static final int TEXT_READONLY_SUBTITLE = 0xFF8E8E8E;

	/** Vanilla renders the first row this far below the list's top edge; the window is shifted up so rows land where the caller asked. */
	/*? if >=1.21.10 {*/
	public static final int ROW_INSET = 2;
	/*?} else {*/
	/*public static final int ROW_INSET = 4;
	*//*?}*/

	private ListChrome() {}

	/** The window height that puts rows in [top, bottom]: the caller's span plus the inset vanilla reserves above the first row. */
	public static int listHeight(int rowHeight, int top, int bottom) {
		return Math.max(rowHeight, bottom - top) + ROW_INSET;
	}

	/** The window origin that cancels vanilla's inset, so the first row starts exactly at the caller's top. */
	public static int windowTop(int top) {
		return top - ROW_INSET;
	}

	/** The scroll range once the window sits on the rows: vanilla pads content height by 4 while its rows start 2px down. */
	public static int scrollRange(int contentHeight, int height) {
		return Math.max(0, contentHeight - height - (4 - ROW_INSET));
	}

	/** The hit test compares absolute screen coordinates, so the scrollbar anchor has to be absolute too. */
	public static int scrollbarPosition(int rowLeft, int rowWidth) {
		return rowLeft + rowWidth + 4;
	}

	public static void drawBackdrop(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		matrices.fill(x0, y0, x1, y1, BACKDROP);
	}

	public static void drawSeparators(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		matrices.fill(x0, y0 - 2, x1, y0 - 1, SEPARATOR_EDGE);
		matrices.fill(x0, y0 - 1, x1, y0, SEPARATOR_INNER);
		matrices.fill(x0, y1, x1, y1 + 1, SEPARATOR_INNER);
		matrices.fill(x0, y1 + 1, x1, y1 + 2, SEPARATOR_EDGE);
	}

	/**
	 * How bright a row and a control in a row are in each state. A control sits on a row, so it is always the brighter of
	 * the two. Vanilla fires a press on mouse down, so a held control has no look of its own to show.
	 */
	public enum Look {
		DISABLED(0x08FFFFFF, 0x0CFFFFFF), IDLE(0x16FFFFFF, 0x24FFFFFF), HOVER(0x2CFFFFFF, 0x46FFFFFF),
		SELECTED(0x34FFFFFF, 0x46FFFFFF), SELECTED_HOVER(0x44FFFFFF, 0x46FFFFFF);

		private final int row;
		private final int control;

		Look(int row, int control) {
			this.row = row;
			this.control = control;
		}

		public static Look of(boolean active, boolean highlighted, boolean selected) {
			if (!active) return DISABLED;
			if (selected) return highlighted ? SELECTED_HOVER : SELECTED;
			return highlighted ? HOVER : IDLE;
		}
	}

	/** A row card's margin inside its row slot, so neighboring cards keep a 2px gap. */
	public static final int CARD_MARGIN = 1;
	/** The gap between a card's edge and a control nested inside it. */
	public static final int INSET = 3;

	/** The card a row slot of {@code rowHeight} draws. */
	public static int cardHeight(int rowHeight) {
		return rowHeight - 2 * CARD_MARGIN;
	}

	/** The height of a control nested in a card of {@code cardHeight}, centered with {@link #INSET} on each side. */
	public static int insetSize(int cardHeight) {
		return cardHeight - 2 * INSET;
	}

	/**
	 * The one frame AutoModpack draws, and only around the row a list has selected: the row the buttons below it act on.
	 * Everything else, a ticked row included, shows its state by its fill.
	 */
	public static void drawSelectionFrame(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + 1, SELECTION_FRAME);
		matrices.fill(x, y + height - 1, x + width, y + height, SELECTION_FRAME);
		matrices.fill(x, y + 1, x + 1, y + height - 1, SELECTION_FRAME);
		matrices.fill(x + width - 1, y + 1, x + width, y + height - 1, SELECTION_FRAME);
	}

	/** A small control: a fill brighter than the row it sits on. */
	public static void drawControl(VersionedMatrices matrices, int x, int y, int width, int height, Look look) {
		matrices.fill(x, y, x + width, y + height, look.control);
	}

	/** The card of a list row the player can press. Rows that only inform use {@link #drawReadOnlyRow}. */
	public static void drawRow(VersionedMatrices matrices, int x, int y, int width, int height, Look look) {
		matrices.fill(x, y, x + width, y + height, ROW_FILL);
		matrices.fill(x, y, x + width, y + height, look.row);
	}

	/** The menu row under the pointer. */
	public static void drawMenuHighlight(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, MENU_HIGHLIGHT);
	}

	/** The selected row of a menu or plain list, like vanilla's own lists: solid black in a white frame. */
	public static void drawMenuSelection(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, 0xFF000000);
		drawSelectionFrame(matrices, x, y, width, height);
	}

	/** A read-only row: a recessed wash, so nothing about it asks for a click. */
	public static void drawReadOnlyRow(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, ROW_FILL_READONLY);
	}

	/** The shared status accents: live, detached, waiting, failed, and inactive. */
	public static final int ACCENT_ACTIVE = 0xFF4CAF50;
	public static final int ACCENT_ATTENTION = 0xFFE0A84B;
	public static final int ACCENT_PENDING = 0xFFE0B84C;
	public static final int ACCENT_ERROR = 0xFFE05252;
	public static final int ACCENT_INACTIVE = 0xFF7A7A7A;

	/** A dark panel for dialog bodies, summary cards, and read-only lists; optional 2px left accent bar when {@code accentColor != 0}. */
	public static void drawPanel(VersionedMatrices matrices, int x0, int y0, int x1, int y1, int accentColor) {
		if (x1 <= x0 || y1 <= y0) return;
		matrices.fill(x0, y0, x1, y1, PANEL_FILL);
		if (accentColor != 0) matrices.fill(x0, y0, x0 + 2, y1, accentColor);
	}

	/** An 8x10 padlock. */
	public static void drawPadlock(VersionedMatrices matrices, int x, int y, int color, int keyholeColor) {
		matrices.fill(x + 2, y, x + 6, y + 1, color);
		matrices.fill(x + 1, y + 1, x + 2, y + 4, color);
		matrices.fill(x + 6, y + 1, x + 7, y + 4, color);
		matrices.fill(x, y + 4, x + 8, y + 10, color);
		matrices.fill(x + 3, y + 6, x + 5, y + 8, keyholeColor);
	}

	public enum Arrow {
		UP, DOWN, RIGHT
	}

	/** The box every {@link #drawArrow} fills; its bottom right pixels are the shadow, as in text. */
	public static final int ARROW_SIZE = 6;

	/** A small solid arrow with a text shadow; font triangles are taller than the text next to them. */
	public static void drawArrow(VersionedMatrices matrices, Arrow arrow, int x, int y, int color) {
		fillArrow(matrices, arrow, x + 1, y + 1, 0xFF000000 | (color & 0xFCFCFC) >> 2);
		fillArrow(matrices, arrow, x, y, color);
	}

	private static void fillArrow(VersionedMatrices matrices, Arrow arrow, int x, int y, int color) {
		for (int step = 0; step < 3; step++) {
			switch (arrow) {
				case UP -> matrices.fill(x + step, y + 3 - step, x + 5 - step, y + 4 - step, color);
				case DOWN -> matrices.fill(x + step, y + 1 + step, x + 5 - step, y + 2 + step, color);
				case RIGHT -> matrices.fill(x + 1 + step, y + step, x + 2 + step, y + 5 - step, color);
			}
		}
	}
}
