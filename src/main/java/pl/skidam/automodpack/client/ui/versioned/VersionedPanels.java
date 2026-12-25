package pl.skidam.automodpack.client.ui.versioned;

/*? if <1.20 {*/
/*import net.minecraft.client.Minecraft;
*//*?}*/

import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.init.Common;

/** Draws the tooltip panel - the dark sprite with the purple frame - nine-sliced over any rectangle, and owns the
 * overlay frame recipe (flush, one z layer up on the versions with a gui depth, draw, flush) that makes panels paint
 * over screen text on the versions whose gui batching would otherwise order them differently. The panel sprites are
 * our bundled copies of the vanilla panels, drawn through the TextureManager on every version, where no pushed
 * resource pack can stand in for them.
 */
public final class VersionedPanels {
	private VersionedPanels() {}

	/**
	 * Begins a top-most overlay layer (dropdown menus, tooltips): everything until {@link #endOverlay} paints above
	 * all screen content. This is the vanilla drawManaged recipe for tooltips - flush what is pending, step up one
	 * z layer, draw, flush - because a plain later draw loses the race against the gui batch ordering on some
	 * versions. 26.x gets a fresh stratum instead, which is its own version of the same guarantee.
	 */
	public static void beginOverlay(VersionedMatrices matrices) {
		/*? if <1.20 {*/
		/*Minecraft.getInstance().renderBuffers().bufferSource().endBatch();
		matrices.translate(0, 0, 400);
		*//*?} elif <1.21.6 {*/
		/*matrices.getContext().flush();
		matrices.getContext().pose().translate(0.0F, 0.0F, 400.0F);
		*//*?} elif >=26.1 {*/
		matrices.getContext().nextStratum();
		/*?}*/
	}

	public static void endOverlay(VersionedMatrices matrices) {
		/*? if <1.20 {*/
		/*matrices.translate(0, 0, -400);
		Minecraft.getInstance().renderBuffers().bufferSource().endBatch();
		*//*?} elif <1.21.6 {*/
		/*matrices.getContext().pose().translate(0.0F, 0.0F, -400.0F);
		matrices.getContext().flush();
		*//*?}*/
	}

	public static void drawTooltipPanel(VersionedMatrices matrices, int x, int y, int width, int height) {
		drawNineSlice(panelSprite(true), matrices, x, y, width, height, 10);
		drawNineSlice(panelSprite(false), matrices, x, y, width, height, 9);
	}

	private static Identifier panelSprite(boolean frame) {
		return Common.id("textures/gui/sprites/tooltip/" + (frame ? "frame" : "background") + ".png");
	}

	/** Draws the panel sprite nine-sliced over the rectangle: four crisp corners, stretched edges and center, from the bundled 100x100 texture. */
	private static void drawNineSlice(Identifier texture, VersionedMatrices matrices, int x, int y, int width, int height, int border) {
		int b = Math.min(border, Math.min(width, height) / 2);
		int[] xs = {x, x + b, x + width - b, x + width};
		int[] ys = {y, y + b, y + height - b, y + height};
		int[] cuts = {0, b, 100 - b, 100};
		for (int row = 0; row < 3; row++) {
			for (int column = 0; column < 3; column++) {
				matrices.blit(texture, xs[column], ys[row], xs[column + 1] - xs[column], ys[row + 1] - ys[row],
						cuts[column], cuts[row], cuts[column + 1] - cuts[column], cuts[row + 1] - cuts[row], 100, 100);
			}
		}
	}
}
