package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import org.jetbrains.annotations.NotNull;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** One scrollable vanilla list of pre-styled text rows; screens own the content, this owns scrolling, hit-testing and row picks. */
public class RowListWidget extends UniformList<RowListWidget.RowEntry> {
	public static final int LINE_STEP = 10;
	private static final int TEXT_MARGIN = 6;
	/** Left-side space a checkbox row reserves for the box, so screen-side pre-wrapping clears it. */
	public static final int CHECKBOX_RESERVE = CheckboxWidget.BOX_SIZE + CheckboxWidget.TEXT_SPACING;
	private final IntConsumer rowPicked;
	private boolean showsPaths;

	/** One row: pre-wrapped, pre-styled lines plus an optional hover tooltip, checkbox state, right-aligned badge, and 2px left accent color. */
	public record Row(
			List<MutableComponent> lines,
			Component tooltip,
			CheckboxWidget.State state,
			Component badge,
			int accentColor) {
		public Row {
			lines = List.copyOf(Objects.requireNonNull(lines, "row lines"));
		}

		public Row(List<MutableComponent> lines, Component tooltip, CheckboxWidget.State state) {
			this(lines, tooltip, state, null, 0);
		}

		public Row(List<MutableComponent> lines, Component tooltip) {
			this(lines, tooltip, null, null, 0);
		}

		public Row(List<MutableComponent> lines) {
			this(lines, null, null, null, 0);
		}

		public String text() {
			return String.join(" | ", lines.stream().map(Component::getString).toList());
		}
	}

	/** The text width of a plain row (no checkbox, accent or badge), so callers can wrap lines that are never cut. */
	public static int plainTextWidth(int rowWidth) {
		return rowWidth - TEXT_MARGIN * 2 - 2;
	}

	public RowListWidget(Minecraft client, int width, int screenHeight, int contentWidth, int left, int top, int bottom,
			int rowHeight, List<Row> rows, IntConsumer rowPicked) {
		super(client, width, screenHeight, left, top, bottom, contentWidth, rowHeight);
		this.rowPicked = Objects.requireNonNull(rowPicked, "row pick");
		for (Row row : Objects.requireNonNull(rows, "rows")) this.addEntry(new RowEntry(row));
	}

	/** Whether a click does anything here; a heading between the rows only names them. */
	protected boolean pickable(int index) {
		return true;
	}

	/** For rows that are paths: a long one loses its start, since its end tells it apart, and shows whole when hovered. */
	public void showPaths() {
		showsPaths = true;
	}

	public final class RowEntry extends UniformList.Row<RowEntry> {
		private final Row row;

		private RowEntry(Row row) {
			this.row = Objects.requireNonNull(row, "row");
		}

		private Row row() {
			return row;
		}

		@Override
		protected boolean lightsUp() {
			return pickable(RowListWidget.this.children().indexOf(this));
		}

		/** Pins the row's hit-test rectangle to its live position, so tooling can click a row that has not rendered yet. */
		private void layoutEntry(int x, int y, int width) {
			setBounds(x, y, width, rowHeight());
		}

		@Override
		public @NotNull Component getNarration() {
			return VersionedText.literal(row.text());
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
			boolean checkboxRow = row.state() != null;
			if (row.accentColor() != 0) {
				int top = y + ListChrome.CARD_MARGIN;
				matrices.fill(x, top, x + 2, top + ListChrome.cardHeight(rowHeight()), row.accentColor());
			}
			int badgeWidth = row.badge() == null ? 0 : minecraft.font.width(row.badge()) + 10;
			int leftPad;
			if (checkboxRow) {
				leftPad = CheckboxWidget.BOX_SIZE + CheckboxWidget.TEXT_SPACING + 4;
			} else {
				leftPad = TEXT_MARGIN + (row.accentColor() != 0 ? 4 : 2);
			}
			int lineWidth = Math.max(1, width - leftPad - TEXT_MARGIN - badgeWidth);
			int lines = row.lines().size();
			int textY = y + Math.max(0, (rowHeight() - lines * LINE_STEP) / 2) + 1;
			if (checkboxRow) {
				CheckboxWidget.drawBox(
						matrices, x + 4, y + Math.max(0, (rowHeight() - CheckboxWidget.BOX_SIZE) / 2), row.state());
			}
			for (MutableComponent line : row.lines()) {
				MutableComponent drawn = line;
				if (minecraft.font.width(line) > lineWidth) {
					drawn = VersionedText.literal(
							showsPaths
									? VersionedScreen.truncateStartToWidth(minecraft.font, line.getString(), lineWidth)
									: VersionedScreen.truncateToWidth(minecraft.font, line.getString(), lineWidth))
							.withStyle(line.getStyle());
					if (showsPaths && hovered) VersionedScreen.showComponentTooltip(line, mouseX, mouseY);
				}
				VersionedScreen
						.drawTextWithShadow(matrices, minecraft.font, drawn, x + leftPad, textY, TextColors.WHITE);
				textY += LINE_STEP;
			}
			if (row.badge() != null) {
				int badgeX = x + width - TEXT_MARGIN - minecraft.font.width(row.badge());
				int badgeY = y + Math.max(0, (rowHeight() - minecraft.font.lineHeight) / 2);
				VersionedScreen.drawTextWithShadow(
						matrices, minecraft.font, row.badge().copy(), badgeX, badgeY, TextColors.GRAY);
			}
			if (hovered && row.tooltip() != null) VersionedScreen.showComponentTooltip(row.tooltip(), mouseX, mouseY);
		}

		@Override
		protected boolean ticks() {
			return row.state() != null;
		}

		@Override
		protected boolean onRowClicked(boolean primaryButton) {
			activate(this);
			return true;
		}
	}

	private void activate(RowEntry entry) {
		this.setSelected(entry);
		rowPicked.accept(this.children().indexOf(entry));
	}

	@Override
	public RowView rowView(int index) {
		Row row = this.children().get(index).row();
		return new RowView(
				row.text(), pickable(index), row.state() == null ? null : row.state() == CheckboxWidget.State.CHECKED);
	}

	@Override
	protected void pinEntry(RowEntry entry, int index) {
		entry.layoutEntry(getRowLeft(), getRowTop(index), getRowWidth());
	}
}
