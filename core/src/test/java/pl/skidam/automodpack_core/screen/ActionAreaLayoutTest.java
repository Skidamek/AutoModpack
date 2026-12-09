package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Button rows on the shared 308px rail, checked over every screen width a player can reach. */
class ActionAreaLayoutTest {
	private static final ActionAreaLayout.RowKind FOOTER = ActionAreaLayout.RowKind.FOOTER;

	@Test
	void fullRailGivesTheVanillaWidthTable() {
		assertEquals(List.of(200), widths(layout(600, row(1))));
		assertEquals(List.of(152, 152), widths(layout(600, row(2))));
		assertEquals(List.of(100, 100, 100), widths(layout(600, row(3))));
		assertEquals(List.of(74, 74, 74, 74), widths(layout(600, row(4))));
	}

	@Test
	void everyRowStaysInsideTheRailAndSharesItsEdges() {
		for (int width = 40; width <= 1000; width++) {
			int rail = Math.min(ActionAreaLayout.RAIL, width);
			int railLeft = (width - rail) / 2;
			for (int count = 2; count <= ActionAreaLayout.MAX_PER_ROW; count++) {
				List<ActionAreaLayout.Placement> row = layout(width, row(count)).placements();
				assertEquals(railLeft, row.get(0).x(), "left edge at width " + width);
				ActionAreaLayout.Placement last = row.get(count - 1);
				assertEquals(railLeft + rail, last.x() + last.width(), "right edge at width " + width);
				for (int i = 1; i < count; i++) {
					ActionAreaLayout.Placement previous = row.get(i - 1);
					assertEquals(previous.x() + previous.width() + ActionAreaLayout.SEAM, row.get(i).x());
				}
			}
			ActionAreaLayout.Placement lone = layout(width, row(1)).placements().get(0);
			assertTrue(lone.x() >= railLeft && lone.x() + lone.width() <= railLeft + rail);
			assertEquals((width - lone.width()) / 2, lone.x(), "lone button centered at width " + width);
		}
	}

	@Test
	void stackedRowsAdvanceByButtonHeightAndGap() {
		ActionAreaLayout.Layout layout = ActionAreaLayout
				.fromTop(0, 10, 600, ActionAreaLayout.GAP, List.of(row(1), row(3)));
		assertEquals(10, layout.top());
		assertEquals(10 + 20 + 8, layout.placements().get(1).y());
		assertEquals(10 + 20 + 8 + 20, layout.bottom());
		ActionAreaLayout.Layout anchored = ActionAreaLayout
				.fromBottom(0, 300, 600, ActionAreaLayout.GAP, List.of(row(1), row(3)));
		assertEquals(300, anchored.bottom());
		assertEquals(300 - 20, anchored.placements().get(3).y());
	}

	@Test
	void aRowNeverHoldsMoreThanFourButtons() {
		assertThrows(IllegalArgumentException.class, () -> row(5));
	}

	@Test
	void emptyRowIsSkippedAndKeepsTopAndBottom() {
		ActionAreaLayout.Layout layout = ActionAreaLayout.fromTop(10, 5, 310, ActionAreaLayout.GAP, List.of(row(0)));
		assertEquals(List.of(), layout.placements());
		assertEquals(5, layout.top());
		assertEquals(5, layout.bottom());
	}

	private static ActionAreaLayout.Layout layout(int width, ActionAreaLayout.Row row) {
		return ActionAreaLayout.fromTop(0, 0, width, ActionAreaLayout.GAP, List.of(row));
	}

	private static List<Integer> widths(ActionAreaLayout.Layout layout) {
		return layout.placements().stream().map(ActionAreaLayout.Placement::width).toList();
	}

	private static ActionAreaLayout.Row row(int count) {
		List<ActionAreaLayout.Action> actions = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			actions.add(new ActionAreaLayout.Action("a" + i, ActionAreaLayout.Role.SECONDARY));
		}
		return new ActionAreaLayout.Row(FOOTER, actions);
	}
}
