package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure geometry for the action areas shared by the custom screens. Every row sits on one 308px rail, the
 * vanilla multiplayer footer: 1 button is 200 wide and centered, 2/3/4 buttons split the rail through a 4px
 * seam into 152/100/74, so button edges line up across rows and screens. Each screen picks its rows, so a screen
 * keeps one layout whatever its labels say; a label wider than its button scrolls like vanilla.
 */
public final class ActionAreaLayout {
	public static final int RAIL = 308;
	public static final int LONE_BUTTON = 200;
	public static final int BUTTON_HEIGHT = 20;
	/** The vanilla seam between buttons in one row (multiplayer footer 3x100 and 4x74 in 308). */
	public static final int SEAM = 4;
	public static final int GAP = 8;
	public static final int MAX_PER_ROW = 4;

	private ActionAreaLayout() {}

	public record Placement(int x, int y, int width) {}

	/** Where every button goes, row by row from the top. */
	public record Layout(List<Placement> placements, int top, int bottom) {}

	/** The width each of {@code count} buttons gets on a rail of {@code width}: 200, 152, 100, 74 on the full rail. */
	public static int buttonWidth(int count, int width) {
		if (count == 1) return Math.min(LONE_BUTTON, width);
		return (width - SEAM * (count - 1)) / count;
	}

	/**
	 * Lays rows of {@code counts} buttons out from top to bottom on a rail of at most {@code maxRail}, centered in
	 * {@code [left, left + width)}. On a rail narrower than 308 a row's last button absorbs the rounding remainder.
	 */
	public static Layout fromTop(int left, int top, int width, int maxRail, List<Integer> counts) {
		int rail = Math.max(1, Math.min(maxRail, width));
		int railLeft = left + (Math.max(1, width) - rail) / 2;
		List<Placement> placements = new ArrayList<>();
		int y = top;
		for (int count : counts) {
			if (count > MAX_PER_ROW) {
				throw new IllegalArgumentException("a row holds at most " + MAX_PER_ROW + " buttons, got " + count);
			}
			if (count == 0) continue;
			if (!placements.isEmpty()) y += GAP;
			int button = buttonWidth(count, rail);
			int x = count == 1 ? railLeft + (rail - button) / 2 : railLeft;
			for (int i = 1; i < count; i++, x += button + SEAM) placements.add(new Placement(x, y, button));
			placements.add(new Placement(x, y, count == 1 ? button : railLeft + rail - x));
			y += BUTTON_HEIGHT;
		}
		return new Layout(placements, top, y);
	}

	/** The same rows above a fixed bottom edge. */
	public static Layout fromBottom(int left, int bottom, int width, int maxRail, List<Integer> counts) {
		int height = fromTop(left, 0, width, maxRail, counts).bottom();
		return fromTop(left, bottom - height, width, maxRail, counts);
	}
}
