package pl.skidam.automodpack_core.text;

/** Text out of a file somebody else made, ready to draw: nothing in it can color, hide or reorder what is on screen. */
public final class PlainText {
	private PlainText() {}

	/** {@code line} with tabs as spaces, {@code &} for the game's formatting sign and no invisible characters. */
	public static String clean(String line) {
		StringBuilder clean = new StringBuilder(line.length());
		line.codePoints().forEach(c -> {
			if (c == '\t') {
				clean.append("    ");
			} else if (c == '\u00a7') {
				clean.append('&');
			} else if (visible(c)) {
				clean.appendCodePoint(c);
			}
		});
		return clean.toString();
	}

	/** The same, on one line. */
	public static String oneLine(String text) {
		return clean(text.replaceAll("\\s+", " ")).strip();
	}

	private static boolean visible(int c) {
		int type = Character.getType(c);
		return type != Character.CONTROL && type != Character.FORMAT && type != Character.SURROGATE
				&& type != Character.UNASSIGNED;
	}
}
