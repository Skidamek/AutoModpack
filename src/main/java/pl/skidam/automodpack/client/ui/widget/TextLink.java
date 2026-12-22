package pl.skidam.automodpack.client.ui.widget;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** A run of underlined text that acts as a button: it turns white under the pointer or focus and runs its action on press. */
public final class TextLink extends VersionedControl {
	private final Font font;
	private final int color;

	public TextLink(Font font, String text, int color, OnPress onPress) {
		super(0, 0, font.width(text), font.lineHeight + 1, VersionedText.literal(text));
		this.font = font;
		this.color = color;
		setPressAction(onPress);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		VersionedScreen.drawTextWithShadow(
				matrices, font, getMessage().copy().withStyle(ChatFormatting.UNDERLINE), controlX(), controlY() + 1,
				isControlHighlighted(mouseX, mouseY) ? TextColors.WHITE : color);
	}
}
