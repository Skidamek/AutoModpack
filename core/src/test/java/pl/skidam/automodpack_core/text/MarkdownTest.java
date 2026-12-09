package pl.skidam.automodpack_core.text;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.text.Markdown.Block;
import pl.skidam.automodpack_core.text.Markdown.Kind;
import pl.skidam.automodpack_core.text.Markdown.Span;

class MarkdownTest {

	@Test
	void aTypicalModpackChangelogKeepsItsShape() {
		String notes = String.join(
				"\r\n", "# Skyward SMP 1.4", "", "## Added", "- **Create** 6.0 with the new trains", "- Sodium *Extra*",
				"  - config tweaks", "", "## Removed", "1. ~~OptiFine~~, see [the FAQ](https://example.com/faq)", "",
				"Restart once after updating.");

		List<Block> blocks = Markdown.parse(notes);

		assertEquals(
				List.of(
						"HEADING 0 |Skyward SMP 1.4", "BLANK 0 |", "HEADING 0 |Added",
						"ITEM 0 •|Create 6.0 with the new trains", "ITEM 0 •|Sodium Extra", "ITEM 1 •|config tweaks",
						"BLANK 0 |", "HEADING 0 |Removed", "ITEM 0 1.|OptiFine, see the FAQ (https://example.com/faq)",
						"BLANK 0 |", "TEXT 0 |Restart once after updating."),
				shapes(blocks));
		assertEquals(
				List.of(
						new Span("Create", true, false, false, false),
						new Span(" 6.0 with the new trains", false, false, false, false)),
				blocks.get(3).spans());
		assertEquals(new Span("OptiFine", false, false, true, false), blocks.get(8).spans().get(0));
	}

	@Test
	void namesWithUnderscoresAndLoneStarsStayLiteral() {
		assertEquals(
				List.of(plain("Updated better_end_mod and config_v2")),
				Markdown.inline("Updated better_end_mod and config_v2"));
		assertEquals(List.of(plain("2 * 3 * 4 = 24")), Markdown.inline("2 * 3 * 4 = 24"));
		assertEquals(List.of(plain("**unclosed bold")), Markdown.inline("**unclosed bold"));
		assertEquals(List.of(plain("~5 MB smaller")), Markdown.inline("~5 MB smaller"));
	}

	@Test
	void emphasisNestsAndEscapesWin() {
		assertEquals(
				List.of(
						new Span("both", true, true, false, false), plain(" then "),
						new Span("one", false, true, false, false)),
				Markdown.inline("***both*** then _one_"));
		assertEquals(
				List.of(new Span("bold ", true, false, false, false), new Span("inner", true, true, false, false)),
				Markdown.inline("**bold *inner***"));
		assertEquals(List.of(plain("*not italic*")), Markdown.inline("\\*not italic\\*"));
	}

	@Test
	void codeSpansKeepTheirContentVerbatim() {
		assertEquals(
				List.of(plain("Run "), new Span("/automodpack **generate**", false, false, false, true), plain(" now")),
				Markdown.inline("Run `/automodpack **generate**` now"));
		assertEquals(List.of(new Span("a`b", false, false, false, true)), Markdown.inline("`` a`b ``"));
		assertEquals(List.of(plain("half `open")), Markdown.inline("half `open"));
	}

	@Test
	void linksShowTheirTargetBecauseNothingIsClickable() {
		assertEquals("Wiki (https://x.dev/a_b*c)", plainOf(Markdown.inline("[Wiki](https://x.dev/a_b*c \"title\")")));
		assertEquals("https://x.dev", plainOf(Markdown.inline("[https://x.dev](https://x.dev)")));
		assertEquals("https://x.dev/my_mod", plainOf(Markdown.inline("<https://x.dev/my_mod>")));
		assertEquals("logo", plainOf(Markdown.inline("![logo](https://x.dev/tracker.png)")));
		assertEquals("<b>html</b> and [brackets]", plainOf(Markdown.inline("<b>html</b> and [brackets]")));
		assertEquals(
				List.of(new Span("Sodium", true, false, false, false), plain(" (https://x.dev)")),
				Markdown.inline("[**Sodium**](https://x.dev)"));
	}

	@Test
	void fencedCodeKeepsLinesAndIndentation() {
		List<Block> blocks = Markdown.parse("Set this:\n```toml\n[server]\n  port = 25565\n```\ndone");

		assertEquals(
				List.of("TEXT 0 |Set this:", "CODE 0 |[server]", "CODE 0 |  port = 25565", "TEXT 0 |done"),
				shapes(blocks));
		assertEquals(List.of("TEXT 0 |inline"), shapes(Markdown.parse("```inline```")));
	}

	@Test
	void underlinesBreaksQuotesAndNestingFollowCommonMark() {
		assertEquals(List.of("HEADING 0 |Title", "HEADING 0 |Sub"), shapes(Markdown.parse("Title\n=====\nSub\n---")));
		assertEquals(List.of("TEXT 0 |a", "BLANK 0 |", "TEXT 0 |b"), shapes(Markdown.parse("a\n\n***\n\nb")));
		assertEquals(List.of("TEXT 1 |quoted", "TEXT 2 |deeper"), shapes(Markdown.parse("> quoted\n>> deeper")));
		assertEquals(
				List.of("ITEM 0 •|a", "ITEM 1 •|b", "ITEM 1 •|c", "ITEM 2 •|e", "ITEM 0 •|d", "TEXT 0 |#hashtag"),
				shapes(Markdown.parse("- a\n    - b\n\t- c\n      - e\n- d\n#hashtag")));
		assertEquals(
				List.of("ITEM 0 •|item", "TEXT 1 |continued", "TEXT 0 |after"),
				shapes(Markdown.parse("* item\n  continued\nafter")));
		assertEquals(List.of(), shapes(Markdown.parse("\n\n  \n")));
	}

	@Test
	void firstLineSkipsBlankAndMarkupOnlyLines() {
		assertEquals("Skyward 1.4", Markdown.firstLine("\n\n# **Skyward** 1.4\n- more"));
		assertEquals("", Markdown.firstLine("   \n"));
	}

	/** Text without markup characters survives parsing unchanged, line for line, whatever its layout. */
	@Test
	void plainTextRoundTrips() {
		Random random = new Random(42);
		String alphabet = "abc XYZ,.:;!?()'\"/";
		for (int round = 0; round < 2000; round++) {
			StringBuilder source = new StringBuilder();
			int lines = 1 + random.nextInt(5);
			for (int line = 0; line < lines; line++) {
				if (line > 0) source.append('\n');
				int length = random.nextInt(30);
				for (int i = 0; i < length; i++) source.append(alphabet.charAt(random.nextInt(alphabet.length())));
			}
			String expected = source.toString()
					.lines()
					.map(String::strip)
					.collect(Collectors.joining("\n"))
					.replaceAll("\n{2,}", "\n")
					.strip();
			String actual = Markdown.parse(source.toString())
					.stream()
					.filter(block -> block.kind() != Kind.BLANK)
					.map(Block::plain)
					.collect(Collectors.joining("\n"));
			assertEquals(expected, actual, () -> "source: " + source);
		}
	}

	/** Any mix of markup characters parses without throwing or hanging, and never invents text. */
	@Test
	void arbitraryMarkupNeverInventsText() {
		Random random = new Random(7);
		String alphabet = "ab *_~`[]()<>!\\#->1.\n";
		for (int round = 0; round < 20000; round++) {
			StringBuilder source = new StringBuilder();
			int length = random.nextInt(40);
			for (int i = 0; i < length; i++) source.append(alphabet.charAt(random.nextInt(alphabet.length())));
			for (Block block : Markdown.parse(source.toString())) {
				String letters = block.plain().replaceAll("[^ab]", "");
				String sourceLetters = source.toString().replaceAll("[^ab]", "");
				assertEquals(
						true, sourceLetters.contains(letters) || isSubsequence(letters, sourceLetters),
						() -> "source: " + source);
			}
		}
	}

	private static boolean isSubsequence(String needle, String haystack) {
		int at = 0;
		for (int i = 0; i < haystack.length() && at < needle.length(); i++) {
			if (haystack.charAt(i) == needle.charAt(at)) at++;
		}
		return at == needle.length();
	}

	private static Span plain(String text) {
		return new Span(text, false, false, false, false);
	}

	private static String plainOf(List<Span> spans) {
		return spans.stream().map(Span::text).collect(Collectors.joining());
	}

	private static List<String> shapes(List<Block> blocks) {
		return blocks.stream()
				.map(block -> block.kind() + " " + block.depth() + " " + block.marker() + "|" + block.plain())
				.toList();
	}
}
