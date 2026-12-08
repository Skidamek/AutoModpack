package pl.skidam.automodpack.client.ui.widget;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;

/** Shared list look: vanilla colors plus a neutral wash, and the window geometry ({@link #listHeight}, {@link #windowTop}, {@link #scrollbarPosition}, {@link #scrollRange}) the lists share. */
public final class ListChrome {
	/** vanilla menu_list_background.png: flat black at 112/255 alpha. */
	public static final int BACKDROP = 0x70000000;
	/** vanilla header/footer_separator.png: a two-tone bevel - white at 51/255 on the outer row, black at 191/255 against the list. */
	public static final int SEPARATOR_EDGE = 0x33FFFFFF;
	public static final int SEPARATOR_INNER = 0xBF000000;
	/** vanilla selection: gray outline, white when the list holds keyboard focus, solid black inner. */
	public static final int SELECTION_OUTLINE = 0xFF808080;
	public static final int SELECTION_OUTLINE_FOCUSED = 0xFFFFFFFF;
	public static final int SELECTION_INNER = 0xFF000000;
	/** The hovered-row wash reads as "you can click this" without ever lightening the backdrop. */
	public static final int HOVER = 0x33000000;
	/** Neutral translucent row chrome. */
	public static final int ROW_FILL = 0x24000000;
	public static final int ROW_FILL_SELECTED = 0x42000000;
	public static final int ROW_FILL_HOVER = 0x52000000;
	public static final int ROW_FILL_DISABLED = 0x16000000;
	public static final int ROW_FILL_READONLY = 0x18000000;
	public static final int ROW_BORDER = 0x33FFFFFF;
	public static final int ROW_BORDER_HOVER = 0x99FFFFFF;
	public static final int ROW_BORDER_SELECTED = 0xCCFFFFFF;
	public static final int ROW_BORDER_DISABLED = 0x1EFFFFFF;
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

	public static void drawSelection(VersionedMatrices matrices, int x, int y, int width, int height, boolean focused) {
		matrices.fill(x, y, x + width, y + height, focused ? SELECTION_OUTLINE_FOCUSED : SELECTION_OUTLINE);
		matrices.fill(x + 1, y + 1, x + width - 1, y + height - 1, SELECTION_INNER);
	}

	public static void drawHover(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, HOVER);
	}

	/** One row; brighter when selected or hovered, dimmer when inactive. */
	public static void drawRow(VersionedMatrices matrices, int x, int y, int width, int height, boolean selected, boolean highlighted, boolean active) {
		int fill = rowFill(selected, highlighted, active);
		int border = rowBorder(selected, highlighted, active);
		matrices.fill(x, y, x + width, y + height, fill);
		drawOutline(matrices, x, y, width, height, border);
	}

	/** A read-only row: recessed wash in a hairline frame. */
	public static void drawReadOnlyRow(VersionedMatrices matrices, int x, int y, int width, int height) {
		matrices.fill(x, y, x + width, y + height, ROW_FILL_READONLY);
		drawOutline(matrices, x, y, width, height, ROW_BORDER_DISABLED);
	}

	/** A control beside a row, in the same neutral glass. */
	public static void drawControl(VersionedMatrices matrices, int x, int y, int width, int height, boolean highlighted, boolean active) {
		int fill = controlFill(highlighted, active);
		int border = controlBorder(highlighted, active);
		matrices.fill(x, y, x + width, y + height, fill);
		drawOutline(matrices, x, y, width, height, border);
	}

	/** The shared status accents: live, detached, waiting, and failed. */
	public static final int ACCENT_ACTIVE = 0xFF4CAF50;
	public static final int ACCENT_ATTENTION = 0xFFE0A84B;
	public static final int ACCENT_PENDING = 0xFFE0B84C;
	public static final int ACCENT_ERROR = 0xFFE05252;

	/** A bounded neutral glass panel for dialog bodies, summary cards, and read-only lists; optional 2px left accent bar when {@code accentColor != 0}. */
	public static void drawPanel(VersionedMatrices matrices, int x0, int y0, int x1, int y1, int accentColor) {
		if (x1 <= x0 || y1 <= y0) return;
		matrices.fill(x0, y0, x1, y1, 0x5A000000);
		drawOutline(matrices, x0, y0, x1 - x0, y1 - y0, ROW_BORDER);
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

	private static int rowFill(boolean selected, boolean highlighted, boolean active) {
		if (!active) return ROW_FILL_DISABLED;
		if (highlighted) return ROW_FILL_HOVER;
		if (selected) return ROW_FILL_SELECTED;
		return ROW_FILL;
	}

	private static int rowBorder(boolean selected, boolean highlighted, boolean active) {
		if (!active) return ROW_BORDER_DISABLED;
		if (selected) return ROW_BORDER_SELECTED;
		if (highlighted) return ROW_BORDER_HOVER;
		return ROW_BORDER;
	}

	private static int controlFill(boolean highlighted, boolean active) {
		if (!active) return ROW_FILL_DISABLED;
		return highlighted ? ROW_FILL_HOVER : ROW_FILL;
	}

	private static int controlBorder(boolean highlighted, boolean active) {
		if (!active) return ROW_BORDER_DISABLED;
		return highlighted ? ROW_BORDER_HOVER : ROW_BORDER;
	}

	private static void drawOutline(VersionedMatrices matrices, int x, int y, int width, int height, int border) {
		matrices.fill(x, y, x + width, y + 1, border);
		matrices.fill(x, y + height - 1, x + width, y + height, border);
		matrices.fill(x, y + 1, x + 1, y + height - 1, border);
		matrices.fill(x + width - 1, y + 1, x + width, y + height - 1, border);
	}
}
