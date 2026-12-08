package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** Footer and lone-button placement in the action area rail. */

class ActionAreaLayoutTest {

	@Test
	void footerDistributionFillsTheRailAndLeavesTheRemainderOnTheLastButton() {
		ActionAreaLayout.Layout three = ActionAreaLayout
				.fromTop(10, 0, 600, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 3)));
		assertEquals(610, three.placements().get(2).x() + three.placements().get(2).width());
		ActionAreaLayout.Layout narrow = ActionAreaLayout
				.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 3)));
		assertEquals(100, narrow.placements().get(0).width());
		assertEquals(100, narrow.placements().get(1).width());
		assertEquals(102, narrow.placements().get(2).width());
		assertTrue(narrow.placements().get(0).width() >= ActionAreaLayout.MIN_BUTTON_WIDTH);
		assertEquals(320, narrow.placements().get(2).x() + narrow.placements().get(2).width());
		ActionAreaLayout.Layout two = ActionAreaLayout
				.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 2)));
		assertEquals(153, two.placements().get(0).width());
		assertEquals(153, two.placements().get(1).width());
		assertEquals(320, two.placements().get(1).x() + two.placements().get(1).width());
	}

	@Test
	void loneButtonsAreCenteredOrFillANarrowRailAndRowsStackByButtonHeight() {
		ActionAreaLayout.Layout lone = ActionAreaLayout
				.fromTop(10, 0, 310, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 1)));
		assertEquals(ActionAreaLayout.LONE_BUTTON, lone.placements().get(0).width());
		assertEquals(65, lone.placements().get(0).x());
		ActionAreaLayout.Layout narrow = ActionAreaLayout
				.fromTop(10, 0, 180, ActionAreaLayout.GAP, List.of(row(ActionAreaLayout.RowKind.FOOTER, 1)));
		assertEquals(180, narrow.placements().get(0).width());
		assertEquals(10, narrow.placements().get(0).x());
		ActionAreaLayout.Layout rows = ActionAreaLayout.fromTop(
				10, 0, 310, ActionAreaLayout.GAP,
				List.of(row(ActionAreaLayout.RowKind.AUXILIARY, 1), row(ActionAreaLayout.RowKind.FOOTER, 2)));
		ActionAreaLayout.Placement auxiliary = rows.placements().get(0);
		ActionAreaLayout.Placement footer = rows.placements().get(2);
		assertEquals(ActionAreaLayout.LONE_BUTTON, auxiliary.width());
		assertEquals(65, auxiliary.x());
		assertEquals(320, footer.x() + footer.width());
		assertEquals(
				auxiliary.y() + ActionAreaLayout.BUTTON_HEIGHT + ActionAreaLayout.GAP, rows.placements().get(1).y());
	}

	@Test
	void emptyRowIsSkippedAndKeepsTopAndBottom() {
		ActionAreaLayout.Layout layout = ActionAreaLayout.fromTop(
				10, 5, 310, ActionAreaLayout.GAP,
				List.of(new ActionAreaLayout.Row(ActionAreaLayout.RowKind.FOOTER, List.of())));
		assertEquals(List.of(), layout.placements());
		assertEquals(5, layout.top());
		assertEquals(5, layout.bottom());
	}

	private static ActionAreaLayout.Row row(ActionAreaLayout.RowKind kind, int count) {
		List<ActionAreaLayout.Action> actions = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			actions.add(new ActionAreaLayout.Action("a" + i, ActionAreaLayout.Role.SECONDARY));
		}
		return new ActionAreaLayout.Row(kind, actions);
	}
}
