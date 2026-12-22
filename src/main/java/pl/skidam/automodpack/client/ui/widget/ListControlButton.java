package pl.skidam.automodpack.client.ui.widget;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;

/** A compact control for rows and quiet lines, in the looks {@link ListChrome} gives one. */
public abstract class ListControlButton extends VersionedControl {
	protected ListControlButton(int x, int y, int width, int height, Component message, OnPress onPress) {
		super(x, y, width, height, message);
		setPressAction(onPress);
	}

	/** Creates a compact button with centered label text. */
	public static ListControlButton label(
			Font font,
			int x,
			int y,
			int width,
			int height,
			Component message,
			OnPress onPress) {
		return new ListControlButton(x, y, width, height, message, onPress) {
			@Override
			protected void drawContent(
					VersionedMatrices matrices,
					int left,
					int top,
					int width,
					int height,
					boolean highlighted) {
				int color;
				if (!this.active) {
					color = ListChrome.TEXT_MUTED;
				} else if (highlighted) {
					color = TextColors.WHITE;
				} else {
					color = ListChrome.TEXT_READONLY_TITLE;
				}
				int textY = top + (height - font.lineHeight) / 2;
				VersionedScreen.drawCenteredTextWithShadow(
						matrices, font, getMessage().copy(), left + width / 2, textY, color);
			}
		};
	}

	/** Draws the control's content over its fill. */
	protected abstract void drawContent(
			VersionedMatrices matrices,
			int left,
			int top,
			int width,
			int height,
			boolean highlighted);

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = controlX();
		int top = controlY();
		int width = getWidth();
		int height = getHeight();
		boolean highlighted = isControlHighlighted(mouseX, mouseY);
		ListChrome.drawControl(matrices, left, top, width, height, ListChrome.Look.of(this.active, highlighted, false));
		drawContent(matrices, left, top, width, height, highlighted);
	}
}
