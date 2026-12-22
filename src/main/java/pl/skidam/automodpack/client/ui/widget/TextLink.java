package pl.skidam.automodpack.client.ui.widget;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/** A run of text that acts as a button: it turns white under the pointer or focus. Only one that opens a web page is underlined. */
public final class TextLink extends VersionedControl {
	private final Font font;
	private final int color;
	private final boolean opensPage;

	public TextLink(Font font, String text, int color, boolean opensPage, OnPress onPress) {
		super(0, 0, font.width(text), font.lineHeight + 1, VersionedText.literal(text));
		this.font = font;
		this.color = color;
		this.opensPage = opensPage;
		setPressAction(onPress);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		VersionedScreen.drawTextWithShadow(
				matrices, font, opensPage ? getMessage().copy().withStyle(ChatFormatting.UNDERLINE) : getMessage(),
				controlX(), controlY() + 1, isControlHighlighted(mouseX, mouseY) ? TextColors.WHITE : color);
	}
}
