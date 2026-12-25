package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.UiText;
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

		@Override
		protected boolean lightsUp() {
			return pickable(index());
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, Slot at) {
			boolean checkboxRow = row.state() != null;
			if (row.accentColor() != 0) {
				int top = at.y() + ListChrome.CARD_MARGIN;
				matrices.fill(at.x(), top, at.x() + 2, top + ListChrome.cardHeight(rowHeight()), row.accentColor());
			}
			int badgeWidth = row.badge() == null ? 0 : minecraft.font.width(row.badge()) + 10;
			int leftPad = TEXT_MARGIN + (row.accentColor() != 0 ? 4 : 2);
			if (checkboxRow) leftPad = CHECKBOX_RESERVE + 4;
			int lineWidth = Math.max(1, at.width() - leftPad - TEXT_MARGIN - badgeWidth);
			int lines = row.lines().size();
			int textY = at.y() + Math.max(0, (rowHeight() - lines * LINE_STEP) / 2) + 1;
			if (checkboxRow) {
				CheckboxWidget.drawBox(
						matrices, at.x() + 4, at.y() + Math.max(0, (rowHeight() - CheckboxWidget.BOX_SIZE) / 2),
						row.state());
			}
			for (MutableComponent line : row.lines()) {
				MutableComponent drawn = UiText.cut(minecraft.font, line, lineWidth);
				if (showsPaths && minecraft.font.width(line) > lineWidth) {
					drawn = VersionedText
							.literal(UiText.truncateStartToWidth(minecraft.font, line.getString(), lineWidth))
							.withStyle(line.getStyle());
					if (at.hovered()) VersionedScreen.showComponentTooltip(line, at.mouseX(), at.mouseY());
				}
				matrices.text(drawn, at.x() + leftPad, textY);
				textY += LINE_STEP;
			}
			if (row.badge() != null) {
				int badgeX = at.x() + at.width() - TEXT_MARGIN - minecraft.font.width(row.badge());
				int badgeY = at.y() + Math.max(0, (rowHeight() - minecraft.font.lineHeight) / 2);
				matrices.text(row.badge().copy(), badgeX, badgeY, TextColors.GRAY);
			}
			if (at.hovered() && row.tooltip() != null) {
				VersionedScreen.showComponentTooltip(row.tooltip(), at.mouseX(), at.mouseY());
			}
		}

		@Override
		protected boolean ticks() {
			return row.state() != null;
		}

		@Override
		protected boolean onRowClicked(boolean primaryButton) {
			RowListWidget.this.setSelected(this);
			rowPicked.accept(index());
			return true;
		}

		private int index() {
			return RowListWidget.this.children().indexOf(this);
		}

		@Override
		protected RowView view() {
			Boolean checked = row.state() == null ? null : row.state() == CheckboxWidget.State.CHECKED;
			return new RowView(row.text(), pickable(index()), checked);
		}
	}
}
