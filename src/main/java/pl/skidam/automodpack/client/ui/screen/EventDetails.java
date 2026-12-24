package pl.skidam.automodpack.client.ui.screen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.MarkdownText;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.text.Markdown;

/**
 * What stands beside a timeline about its selected event: a title, when it was, and the patch notes, or the changed
 * files when there are no more notes than the title. {@code files} holds what is known of {@code fileCount} files.
 */
record EventDetails(
		MutableComponent title,
		MutableComponent when,
		String notes,
		List<ChangeSet.Change> files,
		int fileCount,
		MutableComponent total) {
	private static final Comparator<ChangeSet.Change> MODS_FIRST = Comparator
			.comparing((ChangeSet.Change change) -> !ModpackPathPolicy.isModPath(change.logicalPath()))
			.thenComparing(ChangeSet.Change::logicalPath, String.CASE_INSENSITIVE_ORDER);

	EventDetails {
		Objects.requireNonNull(title, "title");
		Objects.requireNonNull(when, "when");
		Objects.requireNonNull(notes, "notes");
		files = files.stream().sorted(MODS_FIRST).toList();
	}

	/** The body, {@code width} wide. Files take at most {@code room} lines; notes scroll. */
	List<MutableComponent> lines(Font font, int width, int room, boolean titleCut) {
		List<Markdown.Block> blocks = Markdown.parse(notes);
		// The title already shows the first line of the notes.
		if (!titleCut) blocks = withoutHeadline(blocks);
		if (!isBlank(blocks)) return MarkdownText.lines(font, blocks, width, true);
		return fileLines(font, width, room);
	}

	private List<MutableComponent> fileLines(Font font, int width, int room) {
		List<MutableComponent> lines = new ArrayList<>();
		if (files.isEmpty()) return lines;
		int shown = fileCount <= room ? files.size() : Math.min(files.size(), Math.max(0, room - 1));
		for (ChangeSet.Change change : files.subList(0, shown)) lines.add(fileLine(font, change, width));
		if (fileCount > shown) {
			lines.add(
					VersionedText.text("automodpack.history.moreFiles", fileCount - shown)
							.withStyle(ChatFormatting.GRAY));
		}
		return lines;
	}

	/** The sign carries the color; the path a server chose stays white. */
	private static MutableComponent fileLine(Font font, ChangeSet.Change change, int width) {
		MutableComponent sign = switch (change.kind()) {
			case ADDED -> VersionedText.literal("+ ").withStyle(ChatFormatting.GREEN);
			case MODIFIED -> VersionedText.literal("~ ").withStyle(ChatFormatting.YELLOW);
			case REMOVED -> VersionedText.literal("- ").withStyle(ChatFormatting.RED);
			case UNSAFE -> VersionedText.literal("! ").withStyle(ChatFormatting.RED);
			default -> VersionedText.literal("");
		};
		String path = VersionedScreen.truncateToWidth(font, change.logicalPath(), width - font.width(sign));
		return VersionedText.literal("").append(sign).append(VersionedText.literal(path));
	}

	private static List<Markdown.Block> withoutHeadline(List<Markdown.Block> blocks) {
		int next = 0;
		while (next < blocks.size() && blocks.get(next).plain().isBlank()) next++;
		next = Math.min(blocks.size(), next + 1);
		while (next < blocks.size() && blocks.get(next).plain().isBlank()) next++;
		return blocks.subList(next, blocks.size());
	}

	private static boolean isBlank(List<Markdown.Block> blocks) {
		return blocks.stream().allMatch(block -> block.plain().isBlank());
	}

	static int count(JournalEntry.Summary changes) {
		return changes.added() + changes.changed() + changes.removed();
	}
}
