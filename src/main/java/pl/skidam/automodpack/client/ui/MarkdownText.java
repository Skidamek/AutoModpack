package pl.skidam.automodpack.client.ui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.text.Markdown;

/**
 * Wraps {@link Markdown} into white vanilla text lines. Styling uses only vanilla decorations and the vanilla uniform
 * font for code, never a color, so server-written notes cannot imitate our own warnings.
 */
public final class MarkdownText {
	private static final String ELLIPSIS = "…";

	private MarkdownText() {}

	/**
	 * Lines no wider than {@code width}, at most {@code maxLines} of them with an ellipsis closing a cut. A centered
	 * caller passes {@code hanging = false}: leading indentation would only push a centered line off center.
	 */
	public static List<MutableComponent> lines(Font font, String markdown, int width, int maxLines, boolean hanging) {
		List<List<Piece>> lines = new ArrayList<>();
		if (width <= 0 || maxLines <= 0) return List.of();
		// One line past the limit is enough to know the notes were cut.
		Wrapper wrapper = new Wrapper(font, width, maxLines == Integer.MAX_VALUE ? maxLines : maxLines + 1, lines);
		int levelSpaces = spacesFor(font, font.width(Markdown.BULLET + " "));
		for (Markdown.Block block : Markdown.parse(markdown)) {
			if (lines.size() > maxLines) break;
			wrapper.block(block, hanging ? levelSpaces : 0, hanging);
		}
		boolean cut = lines.size() > maxLines;
		List<MutableComponent> out = new ArrayList<>(Math.min(lines.size(), maxLines));
		for (int i = 0; i < lines.size() && i < maxLines; i++) {
			List<Piece> line = lines.get(i);
			if (cut && i == maxLines - 1) line = ellipsize(font, line, width);
			out.add(toComponent(line));
		}
		return out;
	}

	public static List<MutableComponent> lines(Font font, String markdown, int width, boolean hanging) {
		return lines(font, markdown, width, Integer.MAX_VALUE, hanging);
	}

	private record Piece(String text, Style style) {
		int width(Font font) {
			return font.width(component());
		}

		MutableComponent component() {
			return VersionedText.literal(text).setStyle(style);
		}
	}

	private static final class Wrapper {
		private final Font font;
		private final int width;
		private final int limit;
		private final List<List<Piece>> lines;
		private List<Piece> line;
		private int lineWidth;
		private boolean lineHasText;
		private boolean wrapped;
		private String continuation = "";

		private Wrapper(Font font, int width, int limit, List<List<Piece>> lines) {
			this.font = font;
			this.width = width;
			this.limit = limit;
			this.lines = lines;
		}

		void block(Markdown.Block block, int levelSpaces, boolean hanging) {
			String indent = " ".repeat(levelSpaces * block.depth());
			String marker = block.marker().isEmpty() ? "" : block.marker() + " ";
			continuation = hanging ? indent + " ".repeat(spacesFor(font, font.width(marker))) : "";
			startLine(hanging ? indent : "");
			if (!marker.isEmpty()) append(new Piece(marker, Style.EMPTY), false);
			for (Markdown.Span span : block.spans()) {
				Style style = style(span, block.kind() == Markdown.Kind.HEADING);
				for (String token : tokens(span.text())) {
					if (lines.size() >= limit) return;
					place(new Piece(token, style));
				}
			}
			finishLine();
		}

		private void place(Piece piece) {
			boolean space = piece.text().isBlank();
			int pieceWidth = piece.width(font);
			if (lineWidth + pieceWidth <= width) {
				// Spaces that open a wrapped line would only shift it right; a code line's own indentation is kept.
				if (!space || lineHasText || !wrapped) append(piece, !space);
				return;
			}
			if (space) {
				breakLine();
				return;
			}
			if (lineHasText) breakLine();
			Piece rest = piece;
			while (rest != null && lines.size() < limit) {
				if (lineWidth + rest.width(font) <= width) {
					append(rest, true);
					return;
				}
				int fit = Math.max(1, fitPrefix(font, rest, width - lineWidth));
				append(new Piece(rest.text().substring(0, fit), rest.style()), true);
				rest = fit < rest.text().length() ? new Piece(rest.text().substring(fit), rest.style()) : null;
				if (rest != null) breakLine();
			}
		}

		private void append(Piece piece, boolean text) {
			line.add(piece);
			lineWidth += piece.width(font);
			lineHasText |= text;
		}

		private void startLine(String indent) {
			line = new ArrayList<>();
			lineWidth = 0;
			lineHasText = false;
			wrapped = false;
			if (!indent.isEmpty()) append(new Piece(indent, Style.EMPTY), false);
		}

		private void breakLine() {
			finishLine();
			startLine(continuation);
			wrapped = true;
		}

		private void finishLine() {
			while (!line.isEmpty() && line.get(line.size() - 1).text().isBlank() && lineHasText) {
				line.remove(line.size() - 1);
			}
			if (lines.size() < limit) lines.add(line);
		}
	}

	private static Style style(Markdown.Span span, boolean heading) {
		Style style = Style.EMPTY;
		if (span.bold() || heading) style = style.withBold(true);
		if (span.italic()) style = style.withItalic(true);
		if (span.strike()) style = style.withStrikethrough(true);
		if (span.code()) style = VersionedText.withUniformFont(style);
		return style;
	}

	/** Splits text into alternating runs of spaces and non-spaces, so wrapping breaks only between words. */
	private static List<String> tokens(String text) {
		List<String> tokens = new ArrayList<>();
		int start = 0;
		for (int i = 1; i <= text.length(); i++) {
			if (i == text.length() || (text.charAt(i) == ' ') != (text.charAt(start) == ' ')) {
				tokens.add(text.substring(start, i));
				start = i;
			}
		}
		return tokens;
	}

	private static int spacesFor(Font font, int pixels) {
		int space = Math.max(1, font.width(" "));
		return (pixels + space - 1) / space;
	}

	private static int fitPrefix(Font font, Piece piece, int maxWidth) {
		int lo = 0;
		int hi = piece.text().length();
		while (lo < hi) {
			int mid = (lo + hi + 1) / 2;
			if (new Piece(piece.text().substring(0, mid), piece.style()).width(font) <= maxWidth) lo = mid;
			else hi = mid - 1;
		}
		return lo;
	}

	private static List<Piece> ellipsize(Font font, List<Piece> line, int width) {
		List<Piece> out = new ArrayList<>(line);
		int budget = width - font.width(ELLIPSIS);
		int used = 0;
		for (int i = 0; i < out.size(); i++) {
			Piece piece = out.get(i);
			int pieceWidth = piece.width(font);
			if (used + pieceWidth > budget) {
				int fit = fitPrefix(font, piece, Math.max(0, budget - used));
				out.subList(i, out.size()).clear();
				if (fit > 0) out.add(new Piece(piece.text().substring(0, fit).stripTrailing(), piece.style()));
				break;
			}
			used += pieceWidth;
		}
		Style last = out.isEmpty() ? Style.EMPTY : out.get(out.size() - 1).style();
		out.add(new Piece(ELLIPSIS, last));
		return out;
	}

	private static MutableComponent toComponent(List<Piece> line) {
		MutableComponent root = VersionedText.literal("").withStyle(ChatFormatting.WHITE);
		for (Piece piece : line) root.append(piece.component());
		return root;
	}
}
