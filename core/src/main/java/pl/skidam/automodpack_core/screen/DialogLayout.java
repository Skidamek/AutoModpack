package pl.skidam.automodpack_core.screen;

/**
 * Where a dialog draws its title, the body window, the stack (checkboxes, a field) under it and the action rows, after
 * vanilla ConfirmScreen: all of it is one block centered on the screen. The stack belongs to the buttons, one row gap
 * above them. A block too tall for the screen pins the title to the header line and the buttons to the footer line, and
 * only the body window shrinks.
 */
public record DialogLayout(int titleTop, int bodyTop, int bodyBottom, int stackTop, int actionsTop) {
	/** The header line: no dialog starts above it. */
	public static final int TOP = 12;
	/** The footer line, as far from the bottom edge as a pinned dialog's buttons end. */
	public static final int BOTTOM = 8;

	/**
	 * Places a dialog on a screen of {@code screenHeight} whose pinned buttons end {@code footer} above its bottom.
	 * {@code header} is the title with the space under it, or 0; {@code minBody} is what the body keeps on any screen, and
	 * {@code buttonGap} separates it from the stack and the {@code actions} rows.
	 */
	public static DialogLayout place(
			int screenHeight,
			int footer,
			int header,
			int body,
			int minBody,
			int buttonGap,
			int stack,
			int actions) {
		int stackGap = stack > 0 ? ActionAreaLayout.GAP : 0;
		int buttons = stack + stackGap + actions;
		int top = (screenHeight - (header + body + buttonGap + buttons)) / 2;
		if (top >= TOP) {
			int bodyBottom = top + header + body;
			int stackTop = bodyBottom + buttonGap;
			return new DialogLayout(top, top + header, bodyBottom, stackTop, stackTop + stack + stackGap);
		}
		int stackTop = screenHeight - footer - buttons;
		int bodyBottom = Math.max(TOP + header + minBody, stackTop - buttonGap);
		return new DialogLayout(TOP, TOP + header, bodyBottom, stackTop, stackTop + stack + stackGap);
	}
}
