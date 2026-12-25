package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The dialog rule, checked over every screen height and body a player can reach. */
class DialogLayoutTest {
	private static final int HEADER = 18;
	private static final int LINE = 9;
	private static final int BUTTON_GAP = 16;

	@Test
	void theDialogIsCenteredWhileItFitsAndPinnedToBothLinesOnceItDoesNot() {
		for (int stack : new int[]{0, 17, 38}) {
			for (int actions : new int[]{20, 48}) {
				for (int height = 180; height <= 700; height++) {
					for (int body = LINE; body <= 720; body += LINE) {
						check(height, body, stack, actions);
					}
				}
			}
		}
	}

	private static void check(int height, int body, int stack, int actions) {
		DialogLayout dialog = DialogLayout
				.place(height, DialogLayout.BOTTOM, HEADER, body, LINE, BUTTON_GAP, stack, actions);
		String where = "height " + height + ", body " + body + ", stack " + stack + ", actions " + actions + ": "
				+ dialog;
		int bottom = dialog.actionsTop() + actions;
		int window = dialog.bodyBottom() - dialog.bodyTop();
		assertEquals(HEADER, dialog.bodyTop() - dialog.titleTop(), where);
		assertEquals(BUTTON_GAP, dialog.stackTop() - dialog.bodyBottom(), where);
		assertEquals(stack == 0 ? 0 : stack + ActionAreaLayout.GAP, dialog.actionsTop() - dialog.stackTop(), where);
		int free = height - (HEADER + body + bottom - dialog.bodyBottom());
		if (free >= 2 * DialogLayout.TOP) {
			assertEquals(body, window, where);
			assertEquals(free / 2, dialog.titleTop(), where);
		} else {
			assertEquals(DialogLayout.TOP, dialog.titleTop(), where);
			assertEquals(height - DialogLayout.BOTTOM, bottom, where);
			assertTrue(window >= LINE, where);
		}
	}
}
