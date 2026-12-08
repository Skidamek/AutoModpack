package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.Component;
import java.awt.Dimension;

import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JScrollPane;

import org.junit.jupiter.api.Test;

class GuiTest {
	private static final String EMOJI = "\uD83D\uDE00";
	private static final String LONG_ERROR = "p".repeat(240);

	@Test
	void worstCaseErrorsStayInsideAScrollableAreaAboveTheButton() {
		String message = "The modpack update is ready.\n\nErrors:\n- " + LONG_ERROR + "\n- " + LONG_ERROR + "\n- "
				+ LONG_ERROR + "\n- " + LONG_ERROR + "\n- " + LONG_ERROR + "\n...";
		JPanel content = Gui.layout(
				new RestartWindowText("title", "Restart the game to play.", "OK", message), new Dimension(1280, 720),
				() -> {});

		JScrollPane text = null;
		JButton button = null;
		for (Component component : content.getComponents()) {
			if (component instanceof JScrollPane scrollPane) text = scrollPane;
			if (component instanceof JButton candidate) button = candidate;
		}
		assertNotNull(text);
		assertNotNull(button);
		assertEquals(680, content.getPreferredSize().height);
		assertEquals(button.getY() - 12, text.getY() + text.getHeight());
		assertTrue(
				text.getViewport().getView().getPreferredSize().height > text.getHeight(),
				"the clipped text must be reachable by scrolling");
	}

	@Test
	void anUnbrokenTokenWrapsInsteadOfWideningTheText() {
		String message = "x".repeat(400) + EMOJI;
		JPanel content = Gui
				.layout(new RestartWindowText("title", "heading", "OK", message), new Dimension(1920, 1080), () -> {});
		for (Component component : content.getComponents()) {
			if (component instanceof JScrollPane scrollPane) {
				Component view = scrollPane.getViewport().getView();
				assertTrue(
						view.getPreferredSize().width <= scrollPane.getWidth(), "the text must wrap within the window");
				assertTrue(view.getPreferredSize().height > 5 * 18, "a 400-character token spans several lines");
			}
		}
	}
}
