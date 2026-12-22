package pl.skidam.automodpack.client.ui.widget;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;

/** Shared list look: vanilla colors plus a neutral wash, and the window geometry ({@link #listHeight}, {@link #windowTop}, {@link #scrollbarPosition}, {@link #scrollRange}) the lists share. */
public final class ListChrome {
	/** vanilla menu_list_background.png: flat black at 112/255 alpha. */
	public static final int BACKDROP = 0x70000000;
	/** vanilla header/footer_separator.png: a two-tone bevel - white at 51/255 on the outer row, black at 191/255 against the list. */
	public static final int SEPARATOR_EDGE = 0x33FFFFFF;
	public static final int SEPARATOR_INNER = 0xBF000000;
	/** Neutral translucent row chrome, one fill and border per {@link Look}. */
	public static final int ROW_FILL = 0x24000000;
	public static final int ROW_FILL_HOVER = 0x46000000;
	public static final int ROW_FILL_SELECTED = 0x5A000000;
	public static final int ROW_FILL_DISABLED = 0x16000000;
	public static final int ROW_FILL_READONLY = 0x18000000;
	public static final int ROW_BORDER = 0x40FFFFFF;
	public static final int ROW_BORDER_HOVER = 0x99FFFFFF;
	public static final int ROW_BORDER_SELECTED = 0xEEFFFFFF;
	public static final int ROW_BORDER_DISABLED = 0x1EFFFFFF;
	/** White over the wash: every row the player can press stands out from the backdrop, and the one under the pointer lifts further. */
	private static final int ROW_TINT_IDLE = 0x12FFFFFF;
	private static final int ROW_TINT_HOVER = 0x26FFFFFF;
	/** Selection lifts most and owns the only solid frame, so hover never reads as a second selection. */
	private static final int ROW_TINT_SELECTED = 0x30FFFFFF;
	private static final int ROW_TINT_SELECTED_HOVER = 0x3CFFFFFF;
	private static final int ROW_FRAME_SELECTED = 0xFFFFFFFF;
	public static final int PANEL_BORDER = 0x33FFFFFF;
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
	 * The looks row cards and in-row controls share, plus the dimmed one for an inactive control: resting, under the
	 * pointer or keyboard focus, selected, and selected under the pointer. Vanilla fires a press on mouse down, so a
	 * held control has no frame of its own to show.
	 */
	public enum Look {
		DISABLED(ROW_FILL_DISABLED, ROW_BORDER_DISABLED), IDLE(ROW_FILL, ROW_BORDER),
		HOVER(ROW_FILL_HOVER, ROW_BORDER_HOVER), SELECTED(ROW_FILL_SELECTED, ROW_BORDER_SELECTED),
		SELECTED_HOVER(ROW_FILL_SELECTED, ROW_BORDER_SELECTED);

		private final int fill;
		private final int border;

		Look(int fill, int border) {
			this.fill = fill;
			this.border = border;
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

	/** One control: translucent fill in a hairline frame, both set by the look. */
	public static void drawSurface(VersionedMatrices matrices, int x, int y, int width, int height, Look look) {
		matrices.fill(x, y, x + width, y + height, look.fill);
		drawOutline(matrices, x, y, width, height, look.border);
	}

	/**
	 * A list row card the player can press: a lifted fill in a thin frame, both brighter under the pointer, and a solid
	 * white frame once selected. Rows that only inform use {@link #drawReadOnlyRow}.
	 */
	public static void drawRow(VersionedMatrices matrices, int x, int y, int width, int height, Look look) {
		if (look == Look.DISABLED) {
			drawSurface(matrices, x, y, width, height, look);
			return;
		}
		matrices.fill(x, y, x + width, y + height, ROW_FILL);
		int tint = switch (look) {
			case HOVER -> ROW_TINT_HOVER;
			case SELECTED -> ROW_TINT_SELECTED;
			case SELECTED_HOVER -> ROW_TINT_SELECTED_HOVER;
			default -> ROW_TINT_IDLE;
		};
		matrices.fill(x, y, x + width, y + height, tint);
		boolean selected = look == Look.SELECTED || look == Look.SELECTED_HOVER;
		drawOutline(matrices, x, y, width, height, selected ? ROW_FRAME_SELECTED : look.border);
	}

	/** The menu row under the pointer. */
	public static void drawMenuHighlight(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, ROW_TINT_HOVER);
	}

	/** The selected row of a menu or plain list, like vanilla's own lists: solid black in a white frame. */
	public static void drawMenuSelection(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, 0xFFFFFFFF);
		matrices.fill(x + 1, y + 1, x + width - 1, y + height - 1, 0xFF000000);
	}

	/** A read-only row: a recessed wash without a frame, so nothing about it asks for a click. */
	public static void drawReadOnlyRow(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, ROW_FILL_READONLY);
	}

	/** The shared status accents: live, detached, waiting, failed, and inactive. */
	public static final int ACCENT_ACTIVE = 0xFF4CAF50;
	public static final int ACCENT_ATTENTION = 0xFFE0A84B;
	public static final int ACCENT_PENDING = 0xFFE0B84C;
	public static final int ACCENT_ERROR = 0xFFE05252;
	public static final int ACCENT_INACTIVE = 0xFF7A7A7A;

	/** A bounded neutral glass panel for dialog bodies, summary cards, and read-only lists; optional 2px left accent bar when {@code accentColor != 0}. */
	public static void drawPanel(VersionedMatrices matrices, int x0, int y0, int x1, int y1, int accentColor) {
		if (x1 <= x0 || y1 <= y0) return;
		matrices.fill(x0, y0, x1, y1, 0x5A000000);
		drawOutline(matrices, x0, y0, x1 - x0, y1 - y0, PANEL_BORDER);
		if (accentColor != 0) matrices.fill(x0 + 1, y0 + 1, x0 + 3, y1 - 1, accentColor);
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

	private static void drawOutline(VersionedMatrices matrices, int x, int y, int width, int height, int border) {
		matrices.fill(x, y, x + width, y + 1, border);
		matrices.fill(x, y + height - 1, x + width, y + height, border);
		matrices.fill(x, y + 1, x + 1, y + height - 1, border);
		matrices.fill(x + width - 1, y + 1, x + width, y + height - 1, border);
	}
}
