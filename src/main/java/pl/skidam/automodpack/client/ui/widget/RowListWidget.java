package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.Util;
import org.jetbrains.annotations.NotNull;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/*? if >= 1.21.9 {*/
import net.minecraft.client.input.MouseButtonEvent;
/*?}*/

/** One scrollable vanilla list of pre-styled text rows; screens own the content, this owns scrolling, hit-testing and row picks. */
public final class RowListWidget extends UniformList<RowListWidget.RowEntry> implements RowViewport {
	public static final int LINE_STEP = 10;
	private static final int TEXT_MARGIN = 6;
	/** Left-side space a checkbox row reserves for the box, so screen-side pre-wrapping clears it. */
	public static final int CHECKBOX_RESERVE = CheckboxWidget.BOX_SIZE + CheckboxWidget.TEXT_SPACING;
	/** Vanilla's double-click window; only lists built with a double-pick consumer can ever see a second click land. */
	private static final long DOUBLE_PICK_MILLIS = 250;
	private final IntConsumer rowPicked;
	private final IntConsumer rowDoublePicked;
	private RowEntry lastPicked;
	private long lastPickMillis;

	/** One row: pre-wrapped, pre-styled lines plus an optional hover tooltip, checkbox state, right-aligned badge, and 2px left accent color. */
	public record Row(List<MutableComponent> lines, Component tooltip, CheckboxWidget.State state, Component badge, int accentColor) {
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

	public RowListWidget(Minecraft client, int width, int screenHeight, int contentWidth, int left, int top, int bottom, int rowHeight, List<Row> rows, IntConsumer rowPicked) {
		this(client, width, screenHeight, contentWidth, left, top, bottom, rowHeight, rows, rowPicked, null);
	}

	public RowListWidget(Minecraft client, int width, int screenHeight, int contentWidth, int left, int top, int bottom, int rowHeight, List<Row> rows, IntConsumer rowPicked,
			IntConsumer rowDoublePicked) {
		super(client, width, screenHeight, left, top, bottom, contentWidth, rowHeight);
		this.rowPicked = Objects.requireNonNull(rowPicked, "row pick");
		this.rowDoublePicked = rowDoublePicked;
		for (Row row : Objects.requireNonNull(rows, "rows")) this.addEntry(new RowEntry(row));
	}

	public final class RowEntry extends UniformList.Row<RowEntry> {
		private final Row row;

		private RowEntry(Row row) {
			this.row = Objects.requireNonNull(row, "row");
		}

		private Row row() {
			return row;
		}

		/** Pins the row's hit-test rectangle to its live position, so tooling can click a row that has not rendered yet. */
		private void layoutEntry(int x, int y, int width) {
			/*? if >=1.21.9 {*/
			this.setX(x);
			this.setY(y);
			this.setWidth(width);
			this.setHeight(rowHeight());
			/*?}*/
		}

		@Override
		public @NotNull Component getNarration() {
			return VersionedText.literal(row.text());
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, int x, int y, int width, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			boolean checkboxRow = row.state() != null;
			if (row.accentColor() != 0) matrices.fill(x + 1, y + 2, x + 3, y + rowHeight() - 2, row.accentColor());
			int badgeWidth = row.badge() == null ? 0 : minecraft.font.width(row.badge()) + 10;
			int leftPad = checkboxRow ? CheckboxWidget.BOX_SIZE + CheckboxWidget.TEXT_SPACING + 4 : TEXT_MARGIN + (row.accentColor() != 0 ? 4 : 2);
			int lineWidth = Math.max(1, width - leftPad - TEXT_MARGIN - badgeWidth);
			int lines = row.lines().size();
			int textY = y + Math.max(0, (rowHeight() - lines * LINE_STEP) / 2) + 1;
			if (checkboxRow) CheckboxWidget.drawBox(matrices, x + 4, y + Math.max(0, (rowHeight() - CheckboxWidget.BOX_SIZE) / 2), row.state());
			for (MutableComponent line : row.lines()) {
				MutableComponent drawn = line;
				if (minecraft.font.width(line) > lineWidth) drawn = VersionedText.literal(VersionedScreen.truncateToWidth(minecraft.font, line.getString(), lineWidth)).withStyle(line.getStyle());
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, drawn, x + leftPad, textY, TextColors.WHITE);
				textY += LINE_STEP;
			}
			if (row.badge() != null) {
				int badgeX = x + width - TEXT_MARGIN - minecraft.font.width(row.badge());
				int badgeY = y + Math.max(0, (rowHeight() - minecraft.font.lineHeight) / 2);
				VersionedScreen.drawTextWithShadow(matrices, minecraft.font, row.badge().copy(), badgeX, badgeY, TextColors.GRAY);
			}
			if (hovered && row.tooltip() != null) VersionedScreen.showComponentTooltip(row.tooltip(), mouseX, mouseY);
		}

		/*? if >= 1.21.9 {*/
		@Override
		public boolean mouseClicked(MouseButtonEvent mouseButtonEvent, boolean bl) {
			activate(this);
			return true;
		}
		/*?} else {*/
		/*@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			activate(this);
			return true;
		}
		*//*?}*/
	}

	private void activate(RowEntry entry) {
		this.setSelected(entry);
		int index = this.children().indexOf(entry);
		long now = Util.getMillis();
		if (rowDoublePicked != null && entry == lastPicked && now - lastPickMillis <= DOUBLE_PICK_MILLIS) {
			lastPicked = null;
			rowDoublePicked.accept(index);
			return;
		}
		lastPicked = entry;
		lastPickMillis = now;
		rowPicked.accept(index);
	}

	@Override
	public RowView rowView(int index) {
		Row row = this.children().get(index).row();
		return new RowView(row.text(), true, row.state() == null ? null : row.state() == CheckboxWidget.State.CHECKED, row.state() == CheckboxWidget.State.PARTIAL);
	}

	@Override
	protected void pinEntry(RowEntry entry, int index) {
		entry.layoutEntry(getRowLeft(), getRowTop(index), getRowWidth());
	}
}
