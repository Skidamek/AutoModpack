package pl.skidam.automodpack.client.ui.widget;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;

/** A compact control for rows and quiet lines, in the looks {@link ListChrome} gives one. */
public abstract class ListControlButton extends VersionedControl {
	private static final int ICON_SIZE = 16;

	private ListControlButton(int x, int y, int width, int height, Component message, OnPress onPress) {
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
			protected void drawContent(VersionedMatrices matrices, boolean highlighted) {
				int color = highlighted ? TextColors.WHITE : ListChrome.TEXT_READONLY_TITLE;
				if (!this.active) color = ListChrome.TEXT_MUTED;
				int textY = controlY() + (getHeight() - font.lineHeight) / 2;
				matrices.centeredText(getMessage().copy(), controlX() + getWidth() / 2, textY, color);
			}
		};
	}

	/** Creates a square button with one of our icons; its name is the tooltip. */
	static ListControlButton icon(int size, String sprite, Component name, Runnable onPress) {
		ListControlButton button = new ListControlButton(0, 0, size, size, name, pressed -> onPress.run()) {
			@Override
			protected void drawContent(VersionedMatrices matrices, boolean highlighted) {
				matrices.blit(
						VersionedIconButton.spriteTexture(sprite), controlX() + (size - ICON_SIZE) / 2,
						controlY() + (size - ICON_SIZE) / 2, ICON_SIZE, ICON_SIZE);
			}
		};
		VersionedScreen.setTooltip(button, name);
		return button;
	}

	/** Draws the control's content over its fill. */
	protected abstract void drawContent(VersionedMatrices matrices, boolean highlighted);

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		boolean highlighted = isControlHighlighted(mouseX, mouseY);
		ListChrome.drawControl(
				matrices, controlX(), controlY(), getWidth(), getHeight(),
				ListChrome.Look.of(this.active, highlighted, false));
		drawContent(matrices, highlighted);
	}
}
