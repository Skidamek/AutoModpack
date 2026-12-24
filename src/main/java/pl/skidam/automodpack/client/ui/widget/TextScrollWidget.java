package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;

import org.jetbrains.annotations.NotNull;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** One ObjectSelectionList of already-wrapped text lines for a pinned-title / pinned-footer dialog body. */
public final class TextScrollWidget extends UniformList<TextScrollWidget.Entry> {
	private final boolean center;
	private int textLeft = -1;
	private int textRoom;

	public TextScrollWidget(Minecraft client, int width, int height, int contentWidth, int top, int bottom,
			List<? extends Component> lines, boolean center) {
		this(client, 0, width, height, contentWidth, top, bottom, lines, center);
	}

	/** Left-aligned lines in a window that starts at {@code left}. */
	public TextScrollWidget(Minecraft client, int left, int width, int height, int contentWidth, int top, int bottom,
			List<? extends Component> lines) {
		this(client, left, width, height, contentWidth, top, bottom, lines, false);
	}

	private TextScrollWidget(Minecraft client, int left, int width, int height, int contentWidth, int top, int bottom,
			List<? extends Component> lines, boolean center) {
		super(client, width, height, left, top, bottom, contentWidth, VersionedScreen.LINE_HEIGHT);
		this.center = center;
		for (Component line : Objects.requireNonNull(lines, "lines")) this.addEntry(new Entry(mutableLine(line)));
	}

	/** Draws every line from {@code left} on, {@code room} wide, wherever this version puts a row's edge. */
	public void textColumn(int left, int room) {
		this.textLeft = left;
		this.textRoom = room;
	}

	@Override
	protected boolean interactiveRows() {
		return false;
	}

	@Override
	protected boolean transparentBackdrop() {
		return true;
	}

	private static MutableComponent mutableLine(Component line) {
		if (line == null) return VersionedText.literal("");
		if (line instanceof MutableComponent mutable) return mutable;
		return VersionedText.literal(line.getString());
	}

	@Override
	public RowView rowView(int index) {
		// Text rows are never interactive: enabled stays false, so click-style selectors cannot land on a body line.
		return new RowView(this.children().get(index).line().getString(), false, null);
	}

	public final class Entry extends Row<Entry> {
		private final MutableComponent line;

		private Entry(MutableComponent line) {
			this.line = line;
		}

		Component line() {
			return line;
		}

		@Override
		public @NotNull Component getNarration() {
			return line;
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
			if (center) {
				VersionedScreen.drawCenteredTextWithShadow(
						matrices, minecraft.font, line, TextScrollWidget.this.width / 2, y, TextColors.WHITE);
				return;
			}
			int maxWidth = Math.max(1, textLeft < 0 ? width - 4 : textRoom);
			MutableComponent drawn = line;
			if (minecraft.font.width(line) > maxWidth) {
				drawn = VersionedText
						.literal(VersionedScreen.truncateToWidth(minecraft.font, line.getString(), maxWidth));
			}
			VersionedScreen.drawTextWithShadow(
					matrices, minecraft.font, drawn, textLeft < 0 ? x + 2 : textLeft, y, TextColors.WHITE);
		}
	}
}
