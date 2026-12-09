package pl.skidam.automodpack_core.text;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Markdown subset patch notes render with. It only describes text style, so a renderer can never show anything
 * the author did not type: no HTML, images, colors or clickable links. Every source line stays its own block because
 * admins write notes line by line and expect their line breaks to survive. Syntax outside the subset stays as text.
 */
public final class Markdown {
	public static final String BULLET = "•";

	private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
	private static final Pattern HEADING = Pattern.compile("^ {0,3}#{1,6}(?:[ \\t]+(.*?))?(?:[ \\t]+#+)?[ \\t]*$");
	private static final Pattern UNDERLINE = Pattern.compile("^ {0,3}(=+|-+)[ \\t]*$");
	private static final Pattern BREAK = Pattern.compile("^ {0,3}([-*_])(?:[ \\t]*\\1){2,}[ \\t]*$");
	private static final Pattern ITEM = Pattern.compile("^([ \\t]*)([-*+]|\\d{1,9}[.)])[ \\t]+(.*)$");
	private static final Pattern QUOTE = Pattern.compile("^ {0,3}((?:>[ \\t]?)+)(.*)$");

	private Markdown() {}

	public enum Kind {
		TEXT, HEADING, ITEM, CODE, BLANK
	}

	/** One source line. {@code depth} is the nesting level; {@code marker} is {@link #BULLET} or "3." on items, else empty. */
	public record Block(Kind kind, int depth, String marker, List<Span> spans) {
		public Block {
			spans = List.copyOf(spans);
		}

		/** The line as plain text, without markers or styling. */
		public String plain() {
			StringBuilder text = new StringBuilder();
			for (Span span : spans) text.append(span.text());
			return text.toString();
		}
	}

	public record Span(String text, boolean bold, boolean italic, boolean strike, boolean code) {}

	public static List<Block> parse(String source) {
		List<Block> blocks = new ArrayList<>();
		if (source == null) return blocks;
		String fence = null;
		// Indent widths of the open list levels, so 2-space and 4-space nesting both step one level at a time.
		List<Integer> levels = new ArrayList<>();
		for (String rawLine : source.split("\\R", -1)) {
			String line = expandTabs(rawLine).stripTrailing();
			if (fence != null) {
				if (closesFence(line, fence)) fence = null;
				else blocks.add(new Block(Kind.CODE, 0, "", List.of(new Span(line, false, false, false, true))));
				continue;
			}
			Matcher matcher = FENCE.matcher(line);
			// A backtick fence's info string cannot hold backticks, so "```code```" stays an inline code span.
			if (matcher.matches() && (matcher.group(1).charAt(0) == '~' || matcher.group(2).indexOf('`') < 0)) {
				fence = matcher.group(1);
				continue;
			}
			if (line.isBlank()) {
				if (!blocks.isEmpty() && blocks.get(blocks.size() - 1).kind() != Kind.BLANK) blocks.add(blank());
				continue;
			}
			Block previous = blocks.isEmpty() ? null : blocks.get(blocks.size() - 1);
			if (UNDERLINE.matcher(line).matches() && previous != null && previous.kind() == Kind.TEXT
					&& previous.depth() == 0) {
				blocks.set(blocks.size() - 1, new Block(Kind.HEADING, 0, "", previous.spans()));
				continue;
			}
			if (BREAK.matcher(line).matches()) {
				levels.clear();
				if (previous != null && previous.kind() != Kind.BLANK) blocks.add(blank());
				continue;
			}
			matcher = HEADING.matcher(line);
			if (matcher.matches()) {
				levels.clear();
				String text = matcher.group(1);
				blocks.add(new Block(Kind.HEADING, 0, "", inline(text == null ? "" : text)));
				continue;
			}
			matcher = ITEM.matcher(line);
			if (matcher.matches()) {
				int indent = matcher.group(1).length();
				while (!levels.isEmpty() && levels.get(levels.size() - 1) > indent) levels.remove(levels.size() - 1);
				if (levels.isEmpty() || levels.get(levels.size() - 1) < indent) levels.add(indent);
				String marker = Character.isDigit(matcher.group(2).charAt(0)) ? matcher.group(2) : BULLET;
				blocks.add(new Block(Kind.ITEM, levels.size() - 1, marker, inline(matcher.group(3))));
				continue;
			}
			matcher = QUOTE.matcher(line);
			if (matcher.matches()) {
				levels.clear();
				int depth = (int) matcher.group(1).chars().filter(c -> c == '>').count();
				blocks.add(new Block(Kind.TEXT, depth, "", inline(matcher.group(2).strip())));
				continue;
			}
			boolean indented = Character.isWhitespace(line.charAt(0));
			// An indented line under a list item continues that item; anywhere else indentation carries no meaning.
			int depth = indented ? levels.size() : 0;
			if (!indented) levels.clear();
			blocks.add(new Block(Kind.TEXT, depth, "", inline(line.strip())));
		}
		while (!blocks.isEmpty() && blocks.get(blocks.size() - 1).kind() == Kind.BLANK) {
			blocks.remove(blocks.size() - 1);
		}
		return blocks;
	}

	/** The first line with visible text, plain, or empty when there is none. */
	public static String firstLine(String source) {
		for (Block block : parse(source)) {
			String plain = block.plain().strip();
			if (!plain.isEmpty()) return plain;
		}
		return "";
	}

	private static Block blank() {
		return new Block(Kind.BLANK, 0, "", List.of());
	}

	private static boolean closesFence(String line, String fence) {
		String stripped = line.strip();
		if (stripped.length() < fence.length() || line.length() - line.stripLeading().length() > 3) return false;
		for (int i = 0; i < stripped.length(); i++) {
			if (stripped.charAt(i) != fence.charAt(0)) return false;
		}
		return true;
	}

	private static String expandTabs(String line) {
		if (line.indexOf('\t') < 0) return line;
		StringBuilder out = new StringBuilder();
		for (int i = 0; i < line.length(); i++) {
			char c = line.charAt(i);
			if (c == '\t') {
				do out.append(' '); while (out.length() % 4 != 0);
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	/** Parses one line's inline styling. Emphasis opens only when a matching closer follows, so a stray marker stays literal. */
	static List<Span> inline(String source) {
		return new InlineParser(source).parse();
	}

	private static final class InlineParser {
		private String text;
		private final List<Span> spans = new ArrayList<>();
		private final StringBuilder pending = new StringBuilder();
		private boolean bold;
		private boolean italic;
		private boolean strike;

		private InlineParser(String text) {
			this.text = text;
		}

		private List<Span> parse() {
			int i = 0;
			while (i < text.length()) {
				char c = text.charAt(i);
				if (c == '\\' && i + 1 < text.length() && isAsciiPunctuation(text.charAt(i + 1))) {
					pending.append(text.charAt(i + 1));
					i += 2;
				} else if (c == '`') {
					i = codeSpan(i);
				} else if (c == '[' || c == '<' || (c == '!' && i + 1 < text.length() && text.charAt(i + 1) == '[')) {
					int consumed = expandLink(i);
					if (consumed < 0) {
						pending.append(c);
						i++;
					}
				} else if (c == '*' || c == '_') {
					i = emphasis(i, c);
				} else if (c == '~') {
					i = strikethrough(i);
				} else {
					pending.append(c);
					i++;
				}
			}
			flush();
			return spans;
		}

		private int codeSpan(int start) {
			int run = runLength(start, '`');
			int close = start + run;
			while ((close = text.indexOf('`', close)) >= 0) {
				int closeRun = runLength(close, '`');
				if (closeRun == run) break;
				close += closeRun;
			}
			if (close < 0) {
				pending.append(text, start, start + run);
				return start + run;
			}
			String code = text.substring(start + run, close);
			if (code.length() >= 2 && code.startsWith(" ") && code.endsWith(" ") && !code.isBlank()) {
				code = code.substring(1, code.length() - 1);
			}
			flush();
			spans.add(new Span(code, bold, italic, strike, true));
			return close + run;
		}

		/**
		 * Rewrites a link, image or autolink at {@code start} in place as plain text, so its label still gets styled
		 * and its target shows verbatim. Returns -1 when no link starts here.
		 */
		private int expandLink(int start) {
			String replacement;
			int end;
			if (text.charAt(start) == '<') {
				int close = text.indexOf('>', start);
				if (close < 0) return -1;
				String target = text.substring(start + 1, close);
				if (!target.matches("(?i)(https?://|mailto:)\\S+")) return -1;
				replacement = escape(target);
				end = close + 1;
			} else {
				boolean image = text.charAt(start) == '!';
				int labelStart = start + (image ? 2 : 1);
				int labelEnd = matchingBracket(labelStart);
				if (labelEnd < 0 || labelEnd + 1 >= text.length() || text.charAt(labelEnd + 1) != '(') return -1;
				int targetEnd = text.indexOf(')', labelEnd + 2);
				if (targetEnd < 0) return -1;
				String label = text.substring(labelStart, labelEnd);
				String target = text.substring(labelEnd + 2, targetEnd).strip();
				int space = target.indexOf(' ');
				if (space >= 0) target = target.substring(0, space);
				if (target.startsWith("<") && target.endsWith(">")) target = target.substring(1, target.length() - 1);
				// Images never load: their alt text stands in. A link shows where it goes, since nothing is clickable.
				if (image || target.isEmpty() || label.strip().equals(target)) {
					replacement = label;
				} else if (label.isBlank()) {
					replacement = escape(target);
				} else {
					replacement = label + " (" + escape(target) + ")";
				}
				end = targetEnd + 1;
			}
			text = text.substring(0, start) + replacement + text.substring(end);
			return start;
		}

		private int matchingBracket(int from) {
			int depth = 0;
			for (int i = from; i < text.length(); i++) {
				char c = text.charAt(i);
				if (c == '\\') {
					i++;
				} else if (c == '[') {
					depth++;
				} else if (c == ']') {
					if (depth == 0) return i;
					depth--;
				}
			}
			return -1;
		}

		private int emphasis(int start, char marker) {
			int run = runLength(start, marker);
			boolean canOpen = canOpen(start, run, marker);
			boolean canClose = canClose(start, run, marker);
			int used = 0;
			while (used < run) {
				int width = run - used >= 2 ? 2 : 1;
				boolean on = width == 2 ? bold : italic;
				boolean toggled;
				if (on && canClose) {
					toggled = true;
				} else if (!on && canOpen && hasCloser(start + run, marker, width)) {
					toggled = true;
				} else if (width == 2 && (italic ? canClose : canOpen && hasCloser(start + run, marker, 1))) {
					width = 1;
					toggled = true;
				} else {
					toggled = false;
				}
				if (!toggled) break;
				flush();
				if (width == 2) bold = !bold;
				else italic = !italic;
				used += width;
			}
			for (int i = used; i < run; i++) pending.append(marker);
			return start + run;
		}

		private int strikethrough(int start) {
			int run = runLength(start, '~');
			if (run == 2) {
				boolean canOpen = canOpen(start, run, '~');
				boolean canClose = canClose(start, run, '~');
				if (strike ? canClose : canOpen && hasCloser(start + run, '~', 2)) {
					flush();
					strike = !strike;
					return start + run;
				}
			}
			pending.append(text, start, start + run);
			return start + run;
		}

		/** True when a run of {@code marker} at least {@code width} long, able to close, follows {@code from}. */
		private boolean hasCloser(int from, char marker, int width) {
			int i = from;
			while (i < text.length()) {
				char c = text.charAt(i);
				if (c == '\\') {
					i += 2;
					continue;
				}
				if (c != marker) {
					i++;
					continue;
				}
				int run = runLength(i, marker);
				boolean fits = marker == '~' ? run == width : run >= width;
				if (fits && canClose(i, run, marker)) return true;
				i += run;
			}
			return false;
		}

		private boolean canOpen(int start, int run, char marker) {
			char next = start + run < text.length() ? text.charAt(start + run) : ' ';
			char previous = start > 0 ? text.charAt(start - 1) : ' ';
			// Underscores inside words (mod_name, config_v2) are names, never emphasis.
			return !Character.isWhitespace(next) && !(marker == '_' && Character.isLetterOrDigit(previous));
		}

		private boolean canClose(int start, int run, char marker) {
			char previous = start > 0 ? text.charAt(start - 1) : ' ';
			char next = start + run < text.length() ? text.charAt(start + run) : ' ';
			return !Character.isWhitespace(previous) && !(marker == '_' && Character.isLetterOrDigit(next));
		}

		private int runLength(int start, char marker) {
			int end = start;
			while (end < text.length() && text.charAt(end) == marker) end++;
			return end - start;
		}

		private void flush() {
			if (pending.length() == 0) return;
			String chunk = pending.toString();
			pending.setLength(0);
			if (!spans.isEmpty()) {
				Span last = spans.get(spans.size() - 1);
				if (!last.code() && last.bold() == bold && last.italic() == italic && last.strike() == strike) {
					spans.set(spans.size() - 1, new Span(last.text() + chunk, bold, italic, strike, false));
					return;
				}
			}
			spans.add(new Span(chunk, bold, italic, strike, false));
		}
	}

	private static String escape(String target) {
		StringBuilder out = new StringBuilder(target.length());
		for (int i = 0; i < target.length(); i++) {
			char c = target.charAt(i);
			if (c == '\\' || c == '*' || c == '_' || c == '~' || c == '`' || c == '[' || c == '<') out.append('\\');
			out.append(c);
		}
		return out.toString();
	}

	private static boolean isAsciiPunctuation(char c) {
		return c < 128 && !Character.isLetterOrDigit(c) && !Character.isWhitespace(c) && !Character.isISOControl(c);
	}
}
