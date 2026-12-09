package pl.skidam.automodpack.client.ui.widget;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** A run of gray text that acts as a button: it turns white under the pointer or focus and runs its action on press. */
public final class TextLink extends VersionedControl {
	private final Font font;

	public TextLink(Font font, String text, OnPress onPress) {
		super(0, 0, font.width(text), font.lineHeight + 1, VersionedText.literal(text));
		this.font = font;
		setPressAction(onPress);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		ChatFormatting style = isControlHighlighted(mouseX, mouseY) ? ChatFormatting.WHITE : ChatFormatting.GRAY;
		VersionedScreen.drawTextWithShadow(
				matrices, font, getMessage().copy().withStyle(style), controlX(), controlY() + 1, TextColors.WHITE);
	}
}
