package pl.skidam.automodpack.client.ui.versioned;

import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.init.Common;

/** The vanilla icon-only look, with the icon from our own texture through the TextureManager rather than the gui atlas, so no server-pushed pack can replace it. */
public final class VersionedIconButton extends VersionedControl {
	private String sprite;
	private Component narration;
	private final int spriteWidth;

	public VersionedIconButton(int x, int y, int size, int spriteWidth, OnPress onPress, String sprite,
			Component message) {
		// Below 1.21.11 the vanilla button pass also draws the label, so the label stays empty and the name rides on the narration.
		super(x, y, size, size, VersionedText.literal(""));
		this.sprite = sprite;
		this.narration = message;
		this.spriteWidth = spriteWidth;
		setPressAction(onPress);
	}

	public void setSprite(String sprite) {
		this.sprite = sprite;
	}

	/** The drawn message stays empty - a label inside a 20px button clips mid-word - so the name a screen reader gets is carried here instead. */
	public void setNarration(Component narration) {
		this.narration = narration;
	}

	@Override
	protected void narrate(NarrationElementOutput output) {
		output.add(NarratedElementType.TITLE, narration);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		if (this.active) {
			drawDefaultSprite(matrices, mouseX, mouseY, delta);
		} else {
			ListChrome.drawSurface(matrices, controlX(), controlY(), this.width, this.height, ListChrome.Look.DISABLED);
		}
		VersionedScreen.drawTexture(
				texture(), matrices, iconLeft(), iconTop(), 0, 0, spriteWidth, spriteWidth, spriteWidth, spriteWidth);
	}

	/** Icons come from the mod's own assets, never a sprite a server pack could replace. */
	public static Identifier spriteTexture(String sprite) {
		return Common.id("textures/gui/sprites/" + sprite + ".png");
	}

	private Identifier texture() {
		return spriteTexture(sprite);
	}

	private int iconLeft() {
		return controlX() + (this.width - spriteWidth) / 2;
	}

	private int iconTop() {
		return controlY() + (this.height - spriteWidth) / 2;
	}
}
