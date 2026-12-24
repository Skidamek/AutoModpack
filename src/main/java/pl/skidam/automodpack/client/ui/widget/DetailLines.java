package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;

import org.jetbrains.annotations.NotNull;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** What a details pane says about a file, one line per row; a line too long for the pane shows whole when hovered. */
public final class DetailLines extends UniformList<DetailLines.Entry> {
	public static final int ROW_HEIGHT = 11;
	/** Where the text of a line in the dark box starts, after its marker. */
	public static final int BOX_TEXT = 14;
	private static final int BOX_MARKER = 5;
	private static final int BOX_FILL = 0x5A000000;
	private static final int ADDED_FILL = 0x4055FF55;
	private static final int REMOVED_FILL = 0x40FF5555;
	private static final int TEXT_TOP = 2;

	public enum Mark {
		NONE(""), ADDED("+"), REMOVED("-"), CHANGED("~");

		private final String sign;

		Mark(String sign) {
			this.sign = sign;
		}
	}

	/**
	 * One line. {@code full} is what it says when nothing is cut. A {@code boxed} line belongs to a listing or a text on a
	 * dark ground, where {@code tinted} colors the whole line like its mark.
	 */
	public record Line(
			MutableComponent text,
			String full,
			int indent,
			String label,
			Mark mark,
			boolean boxed,
			boolean tinted) {
		public Line {
			Objects.requireNonNull(text, "line text");
			Objects.requireNonNull(full, "full line");
		}

		public static Line plain(MutableComponent text) {
			return new Line(text, text.getString(), 0, "", Mark.NONE, false, false);
		}

		public static Line blank() {
			return plain(VersionedText.literal(""));
		}

		/** "Version   0.6.13", the value {@code indent} pixels in. */
		public static Line fact(String label, String value, int indent) {
			return new Line(VersionedText.literal(value), value, indent, label, Mark.NONE, false, false);
		}

		public static Line boxed(MutableComponent text, String full, Mark mark, boolean tinted) {
			return new Line(text, full, BOX_TEXT, "", mark, true, tinted);
		}
	}

	private final int textLeft;
	private final int textRoom;

	/** Lines drawn from {@code textLeft} on, {@code textRoom} wide, in a window with {@code margin} more on both sides. */
	public DetailLines(Minecraft client, int height, int textLeft, int textRoom, int margin, int top, int bottom,
			List<Line> lines) {
		super(client, textRoom + 2 * margin, height, textLeft - margin, top, bottom, textRoom, ROW_HEIGHT);
		this.textLeft = textLeft;
		this.textRoom = textRoom;
		for (int index = 0; index < lines.size(); index++) {
			boolean overBox = index + 1 < lines.size() && lines.get(index + 1).boxed() && !lines.get(index).boxed();
			this.addEntry(new Entry(lines.get(index), overBox ? 0 : TEXT_TOP));
		}
	}

	@Override
	protected boolean interactiveRows() {
		return false;
	}

	@Override
	protected boolean transparentBackdrop() {
		return true;
	}

	@Override
	public RowView rowView(int index) {
		Line line = this.children().get(index).line;
		return new RowView((line.label() + " " + line.mark().sign + " " + line.full()).strip(), false, null);
	}

	public final class Entry extends Row<Entry> {
		private final Line line;

		/** Where the text starts in the row; a heading right over the box sits higher, to leave room between them. */
		private final int textTop;

		private Entry(Line line, int textTop) {
			this.line = line;
			this.textTop = textTop;
		}

		@Override
		public @NotNull Component getNarration() {
			return line.text();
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
			if (line.boxed()) {
				matrices.fill(textLeft, y, textLeft + textRoom, y + ROW_HEIGHT, BOX_FILL);
				if (line.tinted()) {
					matrices.fill(
							textLeft, y, textLeft + textRoom, y + ROW_HEIGHT,
							line.mark() == Mark.ADDED ? ADDED_FILL : REMOVED_FILL);
				}
				if (line.mark() != Mark.NONE) {
					VersionedScreen.drawTextWithShadow(
							matrices, font, VersionedText.literal(line.mark().sign).withStyle(color(line.mark())),
							textLeft + BOX_MARKER, y + textTop, TextColors.WHITE);
				}
			}
			if (!line.label().isEmpty()) {
				VersionedScreen.drawTextWithShadow(
						matrices, font, VersionedText.literal(line.label()).withStyle(ChatFormatting.GRAY), textLeft,
						y + textTop, TextColors.WHITE);
			}
			int room = Math.max(1, textRoom - line.indent() - (line.boxed() ? BOX_MARKER : 0));
			MutableComponent drawn = line.text();
			if (font.width(drawn) > room) {
				drawn = VersionedText.literal(VersionedScreen.truncateToWidth(font, drawn.getString(), room))
						.withStyle(line.text().getStyle());
			}
			VersionedScreen
					.drawTextWithShadow(matrices, font, drawn, textLeft + line.indent(), y + textTop, TextColors.WHITE);
			boolean over = mouseX >= textLeft && mouseX < textLeft + textRoom && mouseY >= y && mouseY < y + ROW_HEIGHT
					&& mouseY >= viewportTop() && mouseY < viewportBottom();
			if (over && !drawn.getString().equals(line.full())) {
				VersionedScreen.showComponentTooltip(VersionedText.literal(line.full()), mouseX, mouseY);
			}
		}
	}

	private static ChatFormatting color(Mark mark) {
		return switch (mark) {
			case ADDED -> ChatFormatting.GREEN;
			case REMOVED -> ChatFormatting.RED;
			default -> ChatFormatting.YELLOW;
		};
	}
}
