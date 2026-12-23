package pl.skidam.automodpack.client.ui.widget;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.jetbrains.annotations.NotNull;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.UiFormat;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Download;
import pl.skidam.automodpack_core.host.ServerScreenJsons.State;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Transfer;
import pl.skidam.automodpack_core.utils.ByteFormat;

/**
 * Who downloaded the pack and when: one row per player, under a graph of the server's speed. Both share one time axis,
 * so a peak in the graph sits right above the players who caused it.
 */
public final class ActivityTimeline extends UniformList<ActivityTimeline.PlayerRow> {
	/** The names' column, which the graph leaves free for its own numbers. */
	public static final int NAME_WIDTH = 92;
	public static final int GRAPH_HEIGHT = 32;
	/** The times under the graph. */
	public static final int AXIS_HEIGHT = 14;
	private static final int ROW_HEIGHT = 18;
	private static final int BAR_HEIGHT = 8;
	/** A short download still has to be seen and pointed at. */
	private static final int MIN_BAR = 3;
	private static final int LABEL_GAP = 4;
	private static final int DASH = 2;

	private static final int BAR = 0xFF3987E5;
	private static final int BAR_RUNNING = ListChrome.ACCENT_ACTIVE;
	private static final int GRAPH_FILL = 0x903987E5;
	private static final int PUBLISHED = 0xC0FFFF55;

	private final State state;

	public ActivityTimeline(Minecraft client, int width, int screenHeight, int contentWidth, int top, int bottom,
			State state) {
		super(client, width, screenHeight, 0, top, bottom, contentWidth, ROW_HEIGHT);
		this.state = state;
		for (Download download : state.downloads) this.addEntry(new PlayerRow(download));
	}

	private int plotLeft() {
		return rowLeft() + NAME_WIDTH;
	}

	private int plotWidth() {
		return Math.max(1, rowWidth() - NAME_WIDTH);
	}

	private int plotRight() {
		return plotLeft() + plotWidth();
	}

	/** Where a moment sits; one before the range sits on its left edge. */
	private int xOf(long millis) {
		double age = Math.max(0, Math.min(state.rangeMillis, state.now - millis));
		return plotRight() - (int) Math.round(age / state.rangeMillis * plotWidth());
	}

	private boolean publishShown() {
		return state.publishedMillis > 0 && state.publishedMillis > state.now - state.rangeMillis;
	}

	private static String time(long millis) {
		return UiFormat.formatTime(Instant.ofEpochMilli(millis));
	}

	// ------------------------------------------------------------------ graph

	/** The graph with its numbers in the names' column; {@code top} is its top edge, and the times follow under it. */
	public void drawGraph(VersionedMatrices matrices, int top, int mouseX, int mouseY) {
		Font font = minecraft.font;
		int left = plotLeft();
		int bottom = top + GRAPH_HEIGHT;
		long peak = Math.max(1, Arrays.stream(state.speeds).max().orElse(0));
		ListChrome.drawPanel(matrices, left, top, plotRight(), bottom, 0);
		for (int x = 0; x < plotWidth(); x++) {
			long speed = speedAt(x);
			if (speed <= 0) continue;
			int height = Math.max(1, (int) ((double) speed / peak * (GRAPH_HEIGHT - 2)));
			matrices.fill(left + x, bottom - height, left + x + 1, bottom, GRAPH_FILL);
			matrices.fill(left + x, bottom - height, left + x + 1, bottom - height + 1, BAR);
		}
		drawLeft(matrices, ByteFormat.formatSpeed(state.speed), top + 3, TextColors.WHITE);
		drawLeft(
				matrices, VersionedText.str("automodpack.server.peak", ByteFormat.formatSpeed(peak == 1 ? 0 : peak)),
				top + 14, TextColors.LIGHT_GRAY);

		int timesY = bottom + 3;
		String oldest = time(state.now - state.rangeMillis);
		VersionedScreen
				.drawTextWithShadow(matrices, font, VersionedText.literal(oldest), left, timesY, TextColors.LIGHT_GRAY);
		VersionedScreen.drawCenteredTextWithShadow(
				matrices, font, VersionedText.literal(time(state.now - state.rangeMillis / 2)), left + plotWidth() / 2,
				timesY, TextColors.LIGHT_GRAY);
		String newest = time(state.now);
		VersionedScreen.drawTextWithShadow(
				matrices, font, VersionedText.literal(newest), plotRight() - font.width(newest), timesY,
				TextColors.LIGHT_GRAY);

		if (publishShown()) {
			drawPublished(matrices, top, bottom);
			Component label = VersionedText.text("automodpack.server.publishedMark").withStyle(ChatFormatting.YELLOW);
			int x = xOf(state.publishedMillis);
			boolean fits = x + LABEL_GAP + font.width(label) <= plotRight();
			VersionedScreen.drawTextWithShadow(
					matrices, font, label.copy(), fits ? x + LABEL_GAP : x - LABEL_GAP - font.width(label), top + 2,
					TextColors.WHITE);
		}
		if (mouseY < top || mouseY >= bottom || mouseX < rowLeft() || mouseX >= plotRight()) return;
		VersionedScreen
				.showComponentTooltip(
						mouseX < left
								? VersionedText.text(
										"automodpack.server.activity", UiFormat.formatSize(state.sentBytes),
										state.requests, state.refusedRequests)
								: VersionedText.literal(
										time(state.now - state.rangeMillis * (plotRight() - mouseX) / plotWidth())
												+ " · " + ByteFormat.formatSpeed(speedAt(mouseX - left))),
						mouseX, mouseY);
	}

	private long speedAt(int x) {
		return state.speeds[(int) ((long) x * state.speeds.length / plotWidth())];
	}

	private void drawLeft(VersionedMatrices matrices, String text, int y, int color) {
		String shown = VersionedScreen.truncateToWidth(minecraft.font, text, NAME_WIDTH - 6);
		VersionedScreen.drawTextWithShadow(matrices, minecraft.font, VersionedText.literal(shown), rowLeft(), y, color);
	}

	private void drawPublished(VersionedMatrices matrices, int top, int bottom) {
		int x = Math.min(xOf(state.publishedMillis), plotRight() - 1);
		for (int y = top; y < bottom; y += 2 * DASH) matrices.fill(x, y, x + 1, Math.min(y + DASH, bottom), PUBLISHED);
	}

	// ------------------------------------------------------------------ players

	@Override
	protected boolean interactiveRows() {
		return false;
	}

	@Override
	public RowView rowView(int index) {
		return new RowView(this.children().get(index).text(), true, null);
	}

	/** One player: the name in the color of their state, and a bar for each download. */
	public final class PlayerRow extends UniformList.Row<PlayerRow> {
		private final Download download;

		private PlayerRow(Download download) {
			this.download = download;
		}

		private String name() {
			return download.player == null ? VersionedText.str("automodpack.server.unknownPlayer") : download.player;
		}

		private int color() {
			if (download.file != null) return BAR_RUNNING;
			return download.behind ? PUBLISHED | 0xFF000000 : TextColors.WHITE;
		}

		private List<String> facts() {
			List<String> facts = new ArrayList<>();
			String size = UiFormat.formatSize(download.bytes);
			if (download.file != null) {
				facts.add(VersionedText.str("automodpack.server.downloading", size, download.file));
			} else if (download.bytes > 0) {
				facts.add(VersionedText.str("automodpack.server.downloaded", size, time(download.lastMillis)));
			}
			if (download.behind) facts.add(VersionedText.str("automodpack.server.notUpdated"));
			if (download.checkedMillis > 0) {
				facts.add(VersionedText.str("automodpack.server.checked", time(download.checkedMillis)));
			}
			return facts;
		}

		private String text() {
			return name() + " | " + String.join(" | ", facts());
		}

		@Override
		public @NotNull Component getNarration() {
			return VersionedText.literal(text());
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
			Font font = minecraft.font;
			int top = y + ListChrome.CARD_MARGIN;
			int bottom = top + ListChrome.cardHeight(rowHeight());
			ListChrome.drawReadOnlyRow(matrices, x, top, width, bottom - top);
			int textY = y + (rowHeight() - font.lineHeight) / 2 + 1;
			VersionedScreen.drawTextWithShadow(
					matrices, font,
					VersionedText.literal(VersionedScreen.truncateToWidth(font, name(), NAME_WIDTH - 10)), x + 4, textY,
					color());
			if (publishShown()) drawPublished(matrices, top, bottom);

			int barTop = y + (rowHeight() - BAR_HEIGHT) / 2;
			int free = plotLeft();
			int firstUsed = plotRight();
			Transfer pointed = null;
			for (int i = 0; i < download.transfers.size(); i++) {
				Transfer transfer = download.transfers.get(i);
				boolean last = i == download.transfers.size() - 1;
				int start = Math.min(xOf(transfer.start), plotRight() - MIN_BAR);
				int end = Math.max(start + MIN_BAR, xOf(transfer.end));
				matrices.fill(
						start, barTop, end, barTop + BAR_HEIGHT, last && download.file != null ? BAR_RUNNING : BAR);
				if (hovered && mouseX >= start - 1 && mouseX <= end) pointed = transfer;
				Component size = VersionedText.literal(UiFormat.formatSize(transfer.bytes));
				int room = last ? plotRight() : xOf(download.transfers.get(i + 1).start) - LABEL_GAP;
				int needed = font.width(size) + LABEL_GAP;
				if (end + needed <= room) {
					VersionedScreen
							.drawTextWithShadow(matrices, font, size.copy(), end + LABEL_GAP, textY, TextColors.WHITE);
					end += needed;
				} else if (start - needed >= free) {
					firstUsed = Math.min(firstUsed, start - needed);
					VersionedScreen
							.drawTextWithShadow(matrices, font, size.copy(), start - needed, textY, TextColors.WHITE);
				}
				firstUsed = Math.min(firstUsed, start);
				free = end + LABEL_GAP;
			}
			if (download.behind) {
				Component behind = VersionedText.text("automodpack.server.notUpdated").withStyle(ChatFormatting.YELLOW);
				int needed = font.width(behind) + LABEL_GAP;
				// A recent bar takes the usual place at the right end, so the words move to the left one.
				int left = plotRight() - needed >= free ? plotRight() - needed : plotLeft();
				if (left >= free || left + needed <= firstUsed) {
					VersionedScreen.drawTextWithShadow(matrices, font, behind.copy(), left, textY, TextColors.WHITE);
				}
			}
			if (!hovered) return;
			String tooltip = pointed == null ? name() + "\n" + String.join("\n", facts())
					: time(pointed.start) + " - " + time(pointed.end) + " · " + UiFormat.formatSize(pointed.bytes);
			VersionedScreen.showComponentTooltip(VersionedText.literal(tooltip), mouseX, mouseY);
		}
	}

	@Override
	protected void pinEntry(PlayerRow entry, int index) {
		entry.setBounds(getRowLeft(), getRowTop(index), getRowWidth(), rowHeight());
	}
}
