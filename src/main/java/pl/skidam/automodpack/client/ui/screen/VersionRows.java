package pl.skidam.automodpack.client.ui.screen;

import java.time.Instant;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.ChangeSummary;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.widget.TimelineList;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.text.Markdown;

/** One published version as a timeline row: the first line of its patch notes above its change counts. */
final class VersionRows {
	private VersionRows() {}

	/** {@code prefix} leads the title; {@code here} marks the version in use. */
	static TimelineList.Event event(
			Font font,
			int rowWidth,
			Instant createdAt,
			String prefix,
			String notes,
			JournalEntry.Summary changes,
			MutableComponent badge,
			boolean here) {
		String headline = headline(notes);
		// Server-written text stays white, so it can never pass for one of our colored notices.
		MutableComponent title = headline.isEmpty()
				? VersionedText.literal(prefix + VersionedText.str("automodpack.history.noPatchNotes"))
						.withStyle(ChatFormatting.GRAY)
				: VersionedText.literal(prefix + headline);
		MutableComponent subtitle = ChangeSummary.diffLine(
				font, TimelineList.textWidth(font, rowWidth, badge), changes.added(), changes.changed(),
				changes.removed());
		return new TimelineList.Event(
				UiFormat.formatDay(createdAt), UiFormat.formatTime(createdAt), title, subtitle, badge, here);
	}

	static MutableComponent filesGone() {
		return VersionedText.text("automodpack.stateHistory.badgeFilesGone").withStyle(ChatFormatting.RED);
	}

	/** {@code version}'s title on its own, for the details beside the list. */
	static MutableComponent title(String prefix, String notes) {
		String headline = headline(notes);
		return VersionedText.literal(
				prefix + (headline.isEmpty() ? VersionedText.str("automodpack.history.noPatchNotes") : headline));
	}

	private static String headline(String notes) {
		for (Markdown.Block block : Markdown.parse(notes)) {
			String line = block.plain().strip();
			if (!line.isEmpty()) return line;
		}
		return "";
	}
}
