package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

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

	public enum RowKind {
		AUXILIARY, FOOTER
	}

	public enum Role {
		SECONDARY, OPTIONAL, PRIMARY
	}

	public record Action(String id, Role role) {
		public Action {
			Objects.requireNonNull(id, "action id");
			Objects.requireNonNull(role, "action role");
			if (id.isBlank()) throw new IllegalArgumentException("action id must not be blank");
		}
	}

	public record Row(RowKind kind, List<Action> actions) {
		public Row {
			Objects.requireNonNull(kind, "row kind");
			actions = List.copyOf(actions);
			if (actions.size() > MAX_PER_ROW) {
				throw new IllegalArgumentException(
						"a row holds at most " + MAX_PER_ROW + " buttons, got " + actions.size());
			}
		}
	}

	public record Placement(String id, int x, int y, int width, int height, RowKind rowKind, Role role) {}

	public record Layout(List<Placement> placements, int top, int bottom) {
		public Layout {
			placements = List.copyOf(placements);
		}
	}

	/** The width each of {@code count} buttons gets on a rail of {@code width}: 200, 152, 100, 74 on the full rail. */
	public static int buttonWidth(int count, int width) {
		if (count == 1) return Math.min(LONE_BUTTON, width);
		return (width - SEAM * (count - 1)) / count;
	}

	/** Lays rows out from top to bottom on a rail centered in {@code [left, left + width)}. */
	public static Layout fromTop(int left, int top, int width, int rowGap, List<Row> rows) {
		return fromTop(left, top, width, RAIL, rowGap, rows);
	}

	/** The same rows on a rail of at most {@code maxRail}, for a card whose buttons are as wide as its text. */
	public static Layout fromTop(int left, int top, int width, int maxRail, int rowGap, List<Row> rows) {
		int rail = Math.max(1, Math.min(maxRail, width));
		int railLeft = left + (Math.max(1, width) - rail) / 2;
		int safeGap = Math.max(0, rowGap);
		List<Placement> placements = new ArrayList<>();
		int cursor = top;
		for (Row row : rows) {
			if (row.actions().isEmpty()) continue;
			if (!placements.isEmpty()) cursor += safeGap;
			placements.addAll(layoutRow(railLeft, cursor, rail, row));
			cursor += BUTTON_HEIGHT;
		}
		return new Layout(placements, top, cursor);
	}

	/** Lays rows out above a fixed bottom edge, preserving the supplied top-to-bottom row order. */
	public static Layout fromBottom(int left, int bottom, int width, int rowGap, List<Row> rows) {
		return fromBottom(left, bottom, width, RAIL, rowGap, rows);
	}

	/** The same rows on a rail of at most {@code maxRail}, for a page whose four labels need more room. */
	public static Layout fromBottom(int left, int bottom, int width, int maxRail, int rowGap, List<Row> rows) {
		Layout unanchored = fromTop(left, 0, width, maxRail, rowGap, rows);
		int shift = bottom - unanchored.bottom();
		List<Placement> placements = new ArrayList<>(unanchored.placements().size());
		for (Placement placement : unanchored.placements()) {
			placements.add(
					new Placement(
							placement.id(), placement.x(), placement.y() + shift, placement.width(), placement.height(),
							placement.rowKind(), placement.role()));
		}
		return new Layout(placements, unanchored.top() + shift, bottom);
	}

	/** Splits the rail evenly; on a rail narrower than 308 the last button absorbs the rounding remainder. */
	private static List<Placement> layoutRow(int left, int top, int rail, Row row) {
		List<Action> actions = row.actions();
		int count = actions.size();
		int base = buttonWidth(count, rail);
		if (count == 1) {
			Action action = actions.get(0);
			return List.of(
					new Placement(
							action.id(), left + (rail - base) / 2, top, base, BUTTON_HEIGHT, row.kind(),
							action.role()));
		}
		int extra = rail - SEAM * (count - 1) - base * count;
		List<Placement> placements = new ArrayList<>(count);
		int x = left;
		for (int i = 0; i < count; i++) {
			Action action = actions.get(i);
			int width = i == count - 1 ? base + extra : base;
			placements.add(new Placement(action.id(), x, top, width, BUTTON_HEIGHT, row.kind(), action.role()));
			x += width + SEAM;
		}
		return placements;
	}
}
