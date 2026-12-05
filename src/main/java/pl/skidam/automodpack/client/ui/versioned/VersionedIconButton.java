package pl.skidam.automodpack.client.ui.versioned;

import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.init.Common;

/*? if >=26.1 {*/
import net.minecraft.client.gui.GuiGraphicsExtractor;
/*?} elif >=1.20 {*/
/*import net.minecraft.client.gui.GuiGraphics;
*//*?} else {*/
/*import com.mojang.blaze3d.vertex.PoseStack;
*//*?}*/

/** The vanilla icon-only look, with the icon from our own texture through the TextureManager rather than the gui atlas, so no server-pushed pack can replace it. */
public final class VersionedIconButton extends Button {
	private String sprite;
	private Component narration;
	private final int spriteWidth;

	public VersionedIconButton(int x, int y, int size, int spriteWidth, OnPress onPress, String sprite, Component message) {
		/*? if <1.19.3 {*/
		/*super(x, y, size, size, message, onPress);
		*//*?} else {*/
		super(x, y, size, size, message, onPress, DEFAULT_NARRATION);
		/*?}*/
		this.sprite = sprite;
		this.narration = message;
		this.spriteWidth = spriteWidth;
	}

	public void setSprite(String sprite) {
		this.sprite = sprite;
	}

	/** The drawn message stays empty - a label inside a 20px button clips mid-word - so the name a screen reader gets is carried here instead. */
	public void setNarration(Component narration) {
		this.narration = narration;
	}

	/*? if <1.19.4 {*/
/*@Override
	public void updateNarration(NarrationElementOutput output) {
		output.add(NarratedElementType.TITLE, narration);
	}
*//*?} else {*/
	@Override
	public void updateWidgetNarration(NarrationElementOutput output) {
		output.add(NarratedElementType.TITLE, narration);
	}
/*?}*/

	/*? if >=26.1 {*/
	@Override
	protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(graphics);
		if (this.active) this.extractDefaultSprite(graphics);
		else ListChrome.drawControl(matrices, getX(), getY(), this.width, this.height, false, false);
		VersionedScreen.drawTexture(texture(), matrices, iconLeft(), iconTop(), 0, 0, spriteWidth, spriteWidth, spriteWidth, spriteWidth);
	}
	/*?} elif >=1.21.11 {*/
	/*@Override
	public void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(graphics);
		if (this.active) this.renderDefaultSprite(graphics);
		else ListChrome.drawControl(matrices, getX(), getY(), this.width, this.height, false, false);
		VersionedScreen.drawTexture(texture(), matrices, iconLeft(), iconTop(), 0, 0, spriteWidth, spriteWidth, spriteWidth, spriteWidth);
	}
	*//*?} elif >=1.20 {*/
	/*@Override
	protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(graphics);
		if (this.active) super.renderWidget(graphics, mouseX, mouseY, delta);
		else ListChrome.drawControl(matrices, getX(), getY(), this.width, this.height, false, false);
		VersionedScreen.drawTexture(texture(), matrices, iconLeft(), iconTop(), 0, 0, spriteWidth, spriteWidth, spriteWidth, spriteWidth);
	}
	*//*?} else {*/
	/*@Override
	public void renderButton(PoseStack matrices, int mouseX, int mouseY, float delta) {
		VersionedMatrices vm = new VersionedMatrices();
		if (this.active) super.renderButton(matrices, mouseX, mouseY, delta);
		else ListChrome.drawControl(vm, this.x, this.y, this.width, this.height, false, false);
		VersionedScreen.drawTexture(texture(), vm, iconLeft(), iconTop(), 0, 0, spriteWidth, spriteWidth, spriteWidth, spriteWidth);
	}
	*//*?}*/

	/** Icons come from the mod's own assets, never a sprite a server pack could replace. */
	public static Identifier spriteTexture(String sprite) {
		return Common.id("textures/gui/sprites/" + sprite + ".png");
	}

	private Identifier texture() {
		return spriteTexture(sprite);
	}

	private int iconLeft() {
		return VersionedScreen.widgetX(this) + (this.width - spriteWidth) / 2;
	}

	private int iconTop() {
		return VersionedScreen.widgetY(this) + (this.height - spriteWidth) / 2;
	}
}
