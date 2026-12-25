package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.UiText;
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

	public final class Entry extends Row<Entry> {
		private final MutableComponent line;

		private Entry(MutableComponent line) {
			this.line = line;
		}

		@Override
		protected RowView view() {
			// Text rows are never interactive: enabled stays false, so click-style selectors cannot land on a body line.
			return new RowView(line.getString(), false, null);
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, Slot at) {
			if (center) {
				matrices.centeredText(line, TextScrollWidget.this.width / 2, at.y());
				return;
			}
			int maxWidth = Math.max(1, textLeft < 0 ? at.width() - 4 : textRoom);
			MutableComponent drawn = UiText.cut(minecraft.font, line, maxWidth);
			matrices.text(drawn, textLeft < 0 ? at.x() + 2 : textLeft, at.y());
		}
	}
}
