package pl.skidam.automodpack.client.ui.versioned;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;

/** Pure font-metric text helpers: wrapping, truncation and fitting, with no screen state. */
final class UiText {
	private UiText() {}

	static MutableComponent joinToWidth(Font font, List<MutableComponent> segments, String separator, int maxWidth) {
		String plain = String.join(separator, segments.stream().map(MutableComponent::getString).toList());
		// Styles are per segment, so a cut would land mid-color; a line too long for its colors falls back to gray.
		if (font.width(plain) > maxWidth) {
			return VersionedText.literal(truncateToWidth(font, plain, maxWidth)).withStyle(ChatFormatting.GRAY);
		}
		MutableComponent line = VersionedText.literal("");
		for (int i = 0; i < segments.size(); i++) {
			if (i > 0) line.append(VersionedText.literal(separator).withStyle(ChatFormatting.GRAY));
			line.append(segments.get(i));
		}
		return line;
	}

	static List<MutableComponent> wrapParagraph(Font font, String text, int maxWidth, ChatFormatting... styles) {
		List<MutableComponent> lines = new ArrayList<>();
		for (String line : wrapToWidth(font, text, maxWidth)) {
			MutableComponent component = VersionedText.literal(line);
			if (styles.length > 0) component = component.withStyle(styles);
			lines.add(component);
		}
		return lines;
	}

	static String truncateToWidth(Font font, String text, int maxWidth) {
		if (text == null || text.isEmpty() || maxWidth <= 0) return "";
		if (font.width(text) <= maxWidth) return text;
		String ellipsis = "…";
		if (font.width(ellipsis) >= maxWidth) return fitPrefix(font, text, maxWidth);
		return fitPrefix(font, text, maxWidth - font.width(ellipsis)).stripTrailing() + ellipsis;
	}

	/** Keeps the end of the text, for paths whose start is the same everywhere. */
	static String truncateStartToWidth(Font font, String text, int maxWidth) {
		if (font.width(text) <= maxWidth) return text;
		String ellipsis = "…";
		int start = 0;
		while (start < text.length() && font.width(ellipsis + text.substring(start)) > maxWidth) {
			start = text.offsetByCodePoints(start, 1);
		}
		return ellipsis + text.substring(start);
	}

	static List<String> wrapToWidth(Font font, String text, int maxWidth) {
		if (text == null || text.isBlank() || maxWidth <= 0) return new ArrayList<>();
		List<String> lines = new ArrayList<>();
		wrapLines(font, text, maxWidth, Integer.MAX_VALUE, lines);
		return lines;
	}

	static List<String> wrapToWidth(Font font, String text, int maxWidth, int maxLines) {
		if (maxLines <= 0 || text == null || text.isBlank() || maxWidth <= 0) return new ArrayList<>();
		List<String> lines = new ArrayList<>();
		boolean overflow = wrapLines(font, text, maxWidth, maxLines, lines);
		if (!overflow) return lines;
		List<String> truncated = new ArrayList<>(lines.subList(0, maxLines));
		int last = truncated.size() - 1;
		truncated.set(last, truncateToWidth(font, truncated.get(last) + "…", maxWidth));
		return truncated;
	}

	/** Fills lines with wrapped lines; stops once limit is reached and reports whether content remained past it. */
	private static boolean wrapLines(Font font, String text, int maxWidth, int limit, List<String> lines) {
		for (String rawLine : text.split("\\R", -1)) {
			String remaining = rawLine.strip();
			if (remaining.isEmpty()) {
				if (lines.size() >= limit) return true;
				lines.add("");
				continue;
			}
			while (!remaining.isEmpty()) {
				if (lines.size() >= limit) return true;
				String fitting = fitPrefix(font, remaining, maxWidth);
				int end = fitting.length();
				if (end < remaining.length()) {
					int wordEnd = remaining.lastIndexOf(' ', end - 1);
					if (wordEnd > 0) end = wordEnd;
				}
				if (end == 0) end = 1;
				lines.add(remaining.substring(0, end).strip());
				remaining = remaining.substring(Math.min(end, remaining.length())).strip();
			}
		}
		return false;
	}

	/** Largest prefix fitting maxWidth; width grows monotonically with length, so the fit binary searches in O(n log n). */
	private static String fitPrefix(Font font, String text, int maxWidth) {
		int lo = 0;
		int hi = text.length();
		while (lo < hi) {
			int mid = (lo + hi + 1) / 2;
			if (font.width(text.substring(0, mid)) <= maxWidth) lo = mid;
			else hi = mid - 1;
		}
		return text.substring(0, lo);
	}
}
