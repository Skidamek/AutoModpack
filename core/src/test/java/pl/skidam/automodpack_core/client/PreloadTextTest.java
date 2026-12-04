package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.screen.RestartWindowText;

class PreloadTextTest {
	private static final String EMOJI = "\uD83D\uDE00";

	@Test
	void aLongErrorKeepsItsFinalSurrogatePairWhole() {
		String error = "a".repeat(239) + EMOJI;
		String line = shownLine(List.of(error));

		assertEquals(error, line);
		assertFalse(hasUnpairedSurrogate(line));
	}

	@Test
	void truncationCountsCodePointsRatherThanUtf16Units() {
		String error = "a".repeat(239) + EMOJI + "z";
		String line = shownLine(List.of(error));

		assertEquals("a".repeat(239) + EMOJI + "...", line);
		assertFalse(hasUnpairedSurrogate(line));
	}

	private static String shownLine(List<String> errors) {
		RestartWindowText text = PreloadText.withErrors(new RestartWindowText("title", "heading", "ok", "message"), errors);
		String message = text.message();
		return message.substring(message.indexOf("- ") + 2);
	}

	private static boolean hasUnpairedSurrogate(String value) {
		for (int index = 0; index < value.length(); index++) {
			char current = value.charAt(index);
			if (Character.isHighSurrogate(current)) {
				if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) return true;
				index++;
			} else if (Character.isLowSurrogate(current)) {
				return true;
			}
		}
		return false;
	}
}
