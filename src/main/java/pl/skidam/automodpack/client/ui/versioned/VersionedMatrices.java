package pl.skidam.automodpack.client.ui.versioned;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/*? if >=26.1 {*/
import net.minecraft.client.gui.GuiGraphicsExtractor;
/*?} elif >=1.20 {*/
/*import net.minecraft.client.gui.GuiGraphics;
*//*?} else {*/
/*import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.GuiComponent;
*//*?}*/

/*? if >=1.21.6 {*/
import net.minecraft.client.gui.GuiPipeline;
/*?} elif >=1.21.2 {*/
/*import net.minecraft.client.renderer.RenderType;
*//*?}*/

import pl.skidam.automodpack.client.ClientTextures;
import pl.skidam.automodpack.client.ui.TextColors;

public class VersionedMatrices  /*? if <1.20 {*/ /*extends PoseStack *//*?}*/   {

/*? if >=26.1 {*/
	private final GuiGraphicsExtractor context;

	public VersionedMatrices(GuiGraphicsExtractor context) {
		this.context = context;
	}

	public GuiGraphicsExtractor getContext() {
		return context;
	}
	/*?} elif >=1.20 {*/
	/*private final GuiGraphics context;

	public VersionedMatrices(GuiGraphics context) {
		this.context = context;
	}

	public GuiGraphics getContext() {
		return context;
	}
*//*?} else {*/
	/*public PoseStack getContext() {
		return this;
	}
	*//*?}*/

	/** Fills a gui-coordinate rectangle with a solid color. */
	public void fill(int x0, int y0, int x1, int y1, int color) {
		/*? if <1.20 {*/
		/*GuiComponent.fill(getContext(), x0, y0, x1, y1, color);
		*//*?} else {*/
		getContext().fill(x0, y0, x1, y1, color);
		/*?}*/
	}

	/** Draws shadowed text in the game's font. */
	public void text(Component text, int x, int y) {
		text(text, x, y, TextColors.WHITE);
	}

	public void text(Component text, int x, int y, int color) {
		Font font = Minecraft.getInstance().font;
		/*? if >=26.1 {*/
		context.text(font, text, x, y, color, true);
		/*?} elif >=1.20 {*/
		/*context.drawString(font, text, x, y, color, true);
		*//*?} else {*/
		/*font.drawShadow(this, text, (float) x, (float) y, color);
		*//*?}*/
	}

	public void centeredText(Component text, int centerX, int y) {
		centeredText(text, centerX, y, TextColors.WHITE);
	}

	public void centeredText(Component text, int centerX, int y, int color) {
		text(text, centerX - Minecraft.getInstance().font.width(text) / 2, y, color);
	}

	/** Draws the texture at its own size, from its top left corner. */
	public void blit(Identifier texture, int x, int y, int width, int height) {
		blit(texture, x, y, width, height, 0, 0, width, height, width, height);
	}

	/** Stretches the texture region (u, v, srcWidth, srcHeight) into the rectangle (x, y, width, height). */
	public void blit(Identifier texture, int x, int y, int width, int height, int u, int v, int srcWidth, int srcHeight, int textureWidth, int textureHeight) {
		ClientTextures.ensureRegistered();
		/*? if <1.20 {*/
		/*RenderSystem.setShaderTexture(0, texture);
		GuiComponent.blit(getContext(), x, y, width, height, (float) u, (float) v, srcWidth, srcHeight, textureWidth, textureHeight);
		*//*?} elif <1.21.2 {*/
		/*context.blit(texture, x, y, width, height, (float) u, (float) v, srcWidth, srcHeight, textureWidth, textureHeight);
		*//*?} elif <1.21.6 {*/
		/*context.blit(RenderType::guiTextured, texture, x, y, (float) u, (float) v, width, height, srcWidth, srcHeight, textureWidth, textureHeight);
		*//*?} else {*/
		context.blit(GuiPipeline.TEXTURED, texture, x, y, (float) u, (float) v, width, height, srcWidth, srcHeight, textureWidth, textureHeight);
		/*?}*/
	}
}
