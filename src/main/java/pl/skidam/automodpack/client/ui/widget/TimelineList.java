package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/**
 * Events under the day they happened, joined by a line of dots. Vanilla lists before 1.21.9 have one row height, so a
 * heading takes one entry and an event two: the upper entry stands for the event and the lower one belongs to it.
 */
public final class TimelineList extends UniformList<TimelineList.Entry> {
	private static final int ENTRY_HEIGHT = 14;
	private static final int EVENT_HEIGHT = 2 * ENTRY_HEIGHT;
	private static final int LINE_X = 44;
	private static final int TEXT_X = 56;
	private static final int DOT_SIZE = 5;
	private static final int DOT_Y = 7;
	private static final int LINE_COLOR = 0x46FFFFFF;
	private static final int DOT_COLOR = 0xFFC8C8C8;
	private static final int DOT_HOLE = 0xFF1E1C1A;
	private static final int DOT_HERE = 0xFF55FF55;
	private static final int BADGE_ROW = 240;
	private static final long DOUBLE_CLICK_MILLIS = 500;
	private static final int HEADING_LINE = 0x28FFFFFF;

	/** One event; {@code here} marks the state the player is in. */
	public record Event(
			String day,
			String time,
			MutableComponent title,
			MutableComponent subtitle,
			Component badge,
			boolean here) {
		public Event {
			Objects.requireNonNull(day, "day");
			Objects.requireNonNull(time, "time");
			Objects.requireNonNull(title, "title");
			Objects.requireNonNull(subtitle, "subtitle");
		}

		private String describe() {
			String text = time + " | " + title.getString() + " | " + subtitle.getString();
			return badge == null ? text : text + " | " + badge.getString();
		}
	}

	private enum Part {
		HEADING, EVENT, EVENT_LOWER
	}

	private final List<Event> events;
	private final IntConsumer selected;
	private final IntConsumer opened;
	/** The event whose upper entry already drew it this frame; the lower one only draws it when the upper is scrolled out. */
	private int drawn = -1;
	/** The event the screen last heard of. Losing focus sets the selection again, even on a list already replaced. */
	private int reported = -1;
	private int clicked = -1;
	private long clickedAt;
	/** Whether the page draws the band behind this list, which then shares it with what stands beside the list. */
	private boolean sharedBackdrop;

	public TimelineList(Minecraft client, int left, int width, int screenHeight, int contentWidth, int top, int bottom,
			List<Event> events, IntConsumer selected, IntConsumer opened) {
		super(client, width, screenHeight, left, top, bottom, contentWidth, ENTRY_HEIGHT);
		this.events = List.copyOf(events);
		this.selected = Objects.requireNonNull(selected, "event selection");
		this.opened = Objects.requireNonNull(opened, "event opening");
		String day = null;
		for (int index = 0; index < this.events.size(); index++) {
			if (!this.events.get(index).day().equals(day)) {
				day = this.events.get(index).day();
				this.addEntry(new Entry(Part.HEADING, index));
			}
			this.addEntry(new Entry(Part.EVENT, index));
			this.addEntry(new Entry(Part.EVENT_LOWER, index));
		}
	}

	/** How wide an event's title and subtitle can be in a row this wide, next to {@code badge}. */
	public static int textWidth(Font font, int rowWidth, Component badge) {
		return rowWidth - TEXT_X - 8 - (showsBadge(rowWidth, badge) ? font.width(badge) + 8 : 0);
	}

	/** A narrow row keeps its room for the title; the details beside the list say what the badge says. */
	private static boolean showsBadge(int rowWidth, Component badge) {
		return badge != null && rowWidth >= BADGE_ROW;
	}

	public TimelineList shareBackdrop() {
		sharedBackdrop = true;
		return this;
	}

	@Override
	protected boolean transparentBackdrop() {
		return sharedBackdrop;
	}

	/** The entry that stands for {@code event}, or -1. */
	public int entryOf(int event) {
		List<Entry> entries = this.children();
		for (int index = 0; index < entries.size(); index++) {
			if (entries.get(index).part == Part.EVENT && entries.get(index).event == event) return index;
		}
		return -1;
	}

	/** Scrolls the whole event into view, with the heading above it when it is the first of its day. */
	public void revealEvent(int event) {
		int entry = entryOf(event);
		if (entry < 0) return;
		if (entry > 0) revealRow(entry - 1);
		revealRow(entry + 1);
	}

	@Override
	protected boolean rowChrome() {
		return false;
	}

	@Override
	protected boolean takesFocus(Entry entry) {
		return entry.part == Part.EVENT;
	}

	/** Every way of moving the selection lands on an event and tells the screen. */
	@Override
	public void setSelected(Entry entry) {
		if (entry == null) {
			super.setSelected(null);
			return;
		}
		if (entry.part == Part.HEADING) return;
		super.setSelected(entry.part == Part.EVENT ? entry : this.children().get(entryOf(entry.event)));
		if (reported == entry.event) return;
		reported = entry.event;
		selected.accept(entry.event);
	}

	@Override
	public RowView rowView(int index) {
		Entry entry = this.children().get(index);
		Event event = events.get(entry.event);
		return switch (entry.part) {
			case HEADING -> new RowView(event.day(), false, null);
			case EVENT -> new RowView(event.describe(), true, null);
			case EVENT_LOWER -> null;
		};
	}

	@Override
	protected void pinEntry(Entry entry, int index) {
		entry.pin(getRowLeft(), getRowTop(index), getRowWidth());
	}

	public final class Entry extends UniformList.Row<Entry> {
		private final Part part;
		private final int event;

		private Entry(Part part, int event) {
			this.part = part;
			this.event = event;
		}

		private void pin(int x, int y, int width) {
			setBounds(x, y, width, ENTRY_HEIGHT);
		}

		@Override
		public Component getNarration() {
			Event narrated = events.get(event);
			return VersionedText.literal(part == Part.HEADING ? narrated.day() : narrated.describe());
		}

		@Override
		protected boolean onRowClicked(boolean primaryButton) {
			if (part == Part.HEADING) return false;
			TimelineList.this.setSelected(this);
			long now = System.currentTimeMillis();
			boolean again = clicked == event && now - clickedAt < DOUBLE_CLICK_MILLIS;
			clicked = again ? -1 : event;
			clickedAt = now;
			if (again) opened.accept(event);
			return true;
		}

		@Override
		protected boolean onRowPicked() {
			opened.accept(event);
			return true;
		}

		@Override
		protected void versionedRender(
				VersionedMatrices matrices,
				int x,
				int y,
				int width,
				int mouseX,
				int mouseY,
				boolean hovered,
				float tickDelta) {
			if (part == Part.HEADING) {
				MutableComponent day = VersionedText.literal(events.get(event).day());
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, day, x + 2, y + 3, TextColors.LIGHT_GRAY);
				matrices.fill(x + 8 + minecraft.font.width(day), y + 7, x + width, y + 8, HEADING_LINE);
				return;
			}
			boolean upper = part == Part.EVENT;
			if (!upper && drawn == event) {
				drawn = -1;
				return;
			}
			drawn = upper ? event : -1;
			drawEvent(matrices, x, upper ? y : y - ENTRY_HEIGHT, width, mouseX, mouseY);
		}

		private void drawEvent(VersionedMatrices matrices, int x, int y, int width, int mouseX, int mouseY) {
			Event shown = events.get(event);
			boolean hovered = mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + EVENT_HEIGHT
					&& mouseY >= viewportTop() && mouseY < viewportBottom();
			Entry selected = TimelineList.this.getSelected();
			boolean picked = selected != null && selected.event == event;
			int top = y + ListChrome.CARD_MARGIN;
			int height = ListChrome.cardHeight(EVENT_HEIGHT);
			if (hovered || picked) {
				ListChrome.drawRow(matrices, x, top, width, height, ListChrome.Look.of(true, hovered, picked));
			}
			if (picked) ListChrome.drawSelectionFrame(matrices, x, top, width, height);
			int middle = y + DOT_Y + DOT_SIZE / 2;
			int lineTop = event == 0 ? middle : y;
			int lineBottom = event == events.size() - 1 ? middle : y + EVENT_HEIGHT;
			matrices.fill(x + LINE_X, lineTop, x + LINE_X + 1, lineBottom, LINE_COLOR);
			int dotX = x + LINE_X - DOT_SIZE / 2;
			matrices.fill(dotX, y + DOT_Y, dotX + DOT_SIZE, y + DOT_Y + DOT_SIZE, shown.here() ? DOT_HERE : DOT_COLOR);
			if (!shown.here()) {
				matrices.fill(dotX + 1, y + DOT_Y + 1, dotX + DOT_SIZE - 1, y + DOT_Y + DOT_SIZE - 1, DOT_HOLE);
			}
			VersionedScreen.drawTextWithShadow(
					matrices, minecraft.font, VersionedText.literal(shown.time()), x + 8, y + 5, TextColors.LIGHT_GRAY);
			int textWidth = textWidth(minecraft.font, width, shown.badge());
			if (showsBadge(width, shown.badge())) {
				int badgeWidth = minecraft.font.width(shown.badge());
				VersionedScreen.drawTextWithShadow(
						matrices, minecraft.font, shown.badge().copy(), x + width - 8 - badgeWidth, y + 10,
						TextColors.WHITE);
			}
			drawCut(matrices, shown.title(), x + TEXT_X, y + 5, textWidth, TextColors.WHITE);
			drawCut(matrices, shown.subtitle(), x + TEXT_X, y + 15, textWidth, TextColors.LIGHT_GRAY);
		}

		private void drawCut(VersionedMatrices matrices, MutableComponent text, int x, int y, int width, int color) {
			MutableComponent shown = text;
			if (minecraft.font.width(text) > width) {
				shown = VersionedText
						.literal(VersionedScreen.truncateToWidth(minecraft.font, text.getString(), Math.max(1, width)))
						.withStyle(text.getStyle());
			}
			VersionedScreen.drawTextWithShadow(matrices, minecraft.font, shown, x, y, color);
		}
	}
}
