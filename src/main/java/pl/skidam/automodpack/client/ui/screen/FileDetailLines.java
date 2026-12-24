package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.DetailLines;
import pl.skidam.automodpack.client.ui.widget.DetailLines.Line;
import pl.skidam.automodpack.client.ui.widget.DetailLines.Mark;
import pl.skidam.automodpack_core.client.FileDetails;
import pl.skidam.automodpack_core.loader.ModDescription;
import pl.skidam.automodpack_core.loader.ModEnvironment;
import pl.skidam.automodpack_core.text.TextDiff;

/** Puts what a file holds into words: what a mod says about itself, then its files, or the text of a config. */
final class FileDetailLines {
	/** More lines than anyone scrolls through; the rest are counted. */
	private static final int MAX_LISTED = 1000;
	private static final int LABEL_GAP = 12;
	private static final String KEY = "automodpack.browser.";

	private final Font font;
	private final int width;
	private final List<Line> lines = new ArrayList<>();

	private FileDetailLines(Font font, int width) {
		this.font = font;
		this.width = width;
	}

	static List<Line> of(Font font, int width, FileDetails file) {
		FileDetailLines body = new FileDetailLines(font, width);
		if (file.mod() != null) body.addMod(file.mod(), file.modBefore());
		if (file.inside() != null) body.addInside(file);
		if (file.text() != null) body.addText(file.text());
		return body.lines;
	}

	static List<Line> hint(Font font, int width, String key) {
		FileDetailLines body = new FileDetailLines(font, width);
		body.wrap(VersionedText.str(key), ChatFormatting.GRAY);
		return body.lines;
	}

	private void wrap(String text, ChatFormatting color) {
		for (MutableComponent line : VersionedScreen.wrapParagraph(font, text, width, color)) {
			lines.add(Line.plain(line));
		}
	}

	private void addMod(ModDescription mod, ModDescription before) {
		wrap(VersionedText.str(KEY + "about"), ChatFormatting.GRAY);
		List<String[]> facts = new ArrayList<>();
		boolean updated = before != null && !before.version().equals(mod.version());
		fact(facts, "version", updated ? before.version() + " -> " + mod.version() : mod.version());
		fact(facts, "madeBy", String.join(", ", mod.authors()));
		fact(facts, "runsOn", side(mod.environment()));
		fact(facts, "needs", String.join(", ", mod.needs()));
		int indent = facts.stream().mapToInt(fact -> font.width(fact[0])).max().orElse(0) + LABEL_GAP;
		for (String[] fact : facts) lines.add(Line.fact(fact[0], fact[1], indent));
		if (!mod.text().isEmpty()) {
			lines.add(Line.blank());
			wrap(mod.text(), ChatFormatting.WHITE);
		}
		lines.add(Line.blank());
	}

	private static void fact(List<String[]> facts, String label, String value) {
		if (!value.isBlank()) facts.add(new String[]{VersionedText.str(KEY + "about." + label), value});
	}

	private static String side(ModEnvironment environment) {
		return switch (environment) {
			case CLIENT -> VersionedText.str(KEY + "about.client");
			case SERVER -> VersionedText.str(KEY + "about.server");
			case UNIVERSAL -> VersionedText.str(KEY + "about.both");
			case UNKNOWN -> "";
		};
	}

	private void addInside(FileDetails file) {
		MutableComponent count = file.compared()
				? UiFormat.plural(file.insideCount(), KEY + "insideChanged", file.insideChanged())
				: UiFormat.plural(file.insideCount(), KEY + "inside");
		lines.add(Line.plain(count));
		int room = width - DetailLines.BOX_TEXT - LABEL_GAP;
		for (FileDetails.Inside inside : file.inside().subList(0, Math.min(MAX_LISTED, file.inside().size()))) {
			Mark mark = switch (inside.change()) {
				case NONE -> Mark.NONE;
				case ADDED -> Mark.ADDED;
				case CHANGED -> Mark.CHANGED;
				case REMOVED -> Mark.REMOVED;
			};
			lines.add(
					Line.boxed(
							VersionedText.literal(shortPath(font, inside.path(), room)).withStyle(ChatFormatting.GRAY),
							inside.path(), mark, false));
		}
		addLeftOut(file.inside().size());
	}

	private void addText(List<TextDiff.Line> text) {
		for (TextDiff.Line line : text.subList(0, Math.min(MAX_LISTED, text.size()))) {
			Mark mark = switch (line.kind()) {
				case ADDED -> Mark.ADDED;
				case REMOVED -> Mark.REMOVED;
				case SAME, GAP -> Mark.NONE;
			};
			String shown = line.kind() == TextDiff.Kind.GAP ? "..." : line.text();
			lines.add(
					Line.boxed(
							VersionedText.literal(shown)
									.withStyle(mark == Mark.NONE ? ChatFormatting.GRAY : ChatFormatting.WHITE),
							shown, mark, mark != Mark.NONE));
		}
		addLeftOut(text.size());
	}

	private void addLeftOut(int size) {
		if (size <= MAX_LISTED) return;
		lines.add(
				Line.plain(
						VersionedText.text("automodpack.history.moreFiles", size - MAX_LISTED)
								.withStyle(ChatFormatting.GRAY)));
	}

	/** "net/caffeinemc/.../ChunkBuilder.class": both ends of a path tell more than its middle. */
	static String shortPath(Font font, String path, int room) {
		if (font.width(path) <= room) return path;
		String leaf = path.substring(path.lastIndexOf('/') + 1);
		int end = path.length() - leaf.length() - 1;
		while (end > 0) {
			end = path.lastIndexOf('/', end - 1);
			if (end <= 0) break;
			String shorter = path.substring(0, end) + "/.../" + leaf;
			if (font.width(shorter) <= room) return shorter;
		}
		return VersionedScreen.truncateStartToWidth(font, path, room);
	}
}
