package pl.skidam.automodpack.client.ui;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/**
 * The one renderer for change statistics: canonical order (changed files, then size, then
 * consequence), canonical colors, zero segments omitted, wrapped never truncated, diff legend on
 * hover. Screens declare facts; this component owns layout and language.
 */
public final class ChangeSummary {
	private ChangeSummary() {}

	/** The non-zero change counts in canonical order and color, as "+3" or, with words, "+3 added". */
	public static List<MutableComponent> counts(long added, long modified, long removed, long unsafe, boolean words) {
		List<MutableComponent> parts = new ArrayList<>();
		if (added > 0) parts.add(count("+", added, "added", words, ChatFormatting.GREEN));
		if (modified > 0) parts.add(count("~", modified, "modified", words, ChatFormatting.YELLOW));
		if (removed > 0) parts.add(count("-", removed, "removed", words, ChatFormatting.RED));
		if (unsafe > 0) parts.add(count("!", unsafe, "unsafe", words, ChatFormatting.RED));
		return parts;
	}

	/** "+1 added · ~4 changed · -6 removed" fitted to {@code maxWidth}; gray "No content changes." when nothing changed. */
	public static MutableComponent diffLine(Font font, int maxWidth, int added, int modified, int removed) {
		List<MutableComponent> parts = counts(added, modified, removed, 0, true);
		if (parts.isEmpty()) {
			parts.add(VersionedText.text("automodpack.summary.noChanges").withStyle(ChatFormatting.GRAY));
		}
		return VersionedScreen.joinToWidth(font, parts, " · ", maxWidth);
	}

	/** One line per non-zero diff kind in canonical order and color; a single gray line when nothing changed. */
	public static List<MutableComponent> diffLines(int added, int modified, int removed, int preserved, int unsafe) {
		List<MutableComponent> lines = new ArrayList<>();
		if (added > 0) {
			lines.add(VersionedText.literal("+" + added + " " + kind("added")).withStyle(ChatFormatting.GREEN));
		}
		if (modified > 0) {
			lines.add(VersionedText.literal("~" + modified + " " + kind("modified")).withStyle(ChatFormatting.YELLOW));
		}
		if (removed > 0) {
			lines.add(VersionedText.literal("-" + removed + " " + kind("removed")).withStyle(ChatFormatting.RED));
		}
		if (preserved > 0) {
			lines.add(VersionedText.text("automodpack.summary.kind.kept", preserved).withStyle(ChatFormatting.GRAY));
		}
		if (unsafe > 0) {
			lines.add(VersionedText.literal("!" + unsafe + " " + kind("unsafe")).withStyle(ChatFormatting.RED));
		}
		if (lines.isEmpty()) {
			lines.add(VersionedText.text("automodpack.summary.noChanges").withStyle(ChatFormatting.GRAY));
		}
		return lines;
	}

	/** The hover legend for {@link #diffLine}: one meaning per glyph, built from the translated kind words. */
	public static MutableComponent diffLegend() {
		return VersionedText
				.literal(
						"+ " + kind("added") + "   ~ " + kind("modified") + "   - " + kind("removed") + "   ! "
								+ kind("unsafe"))
				.withStyle(ChatFormatting.GRAY);
	}

	private static MutableComponent count(String glyph, long count, String kind, boolean words, ChatFormatting color) {
		return VersionedText.literal(glyph + count + (words ? " " + kind(kind) : "")).withStyle(color);
	}

	private static String kind(String kind) {
		return VersionedText.str("automodpack.summary.kind." + kind);
	}
}
