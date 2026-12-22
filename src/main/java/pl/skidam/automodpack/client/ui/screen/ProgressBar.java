package pl.skidam.automodpack.client.ui.screen;

import net.minecraft.resources.Identifier;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.init.Common;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** The one progress bar of the wait screens. */
final class ProgressBar {
	private static final Identifier EMPTY_TEXTURE = Common.id("textures/gui/sprites/progress_background.png");
	private static final Identifier FULL_TEXTURE = Common.id("textures/gui/sprites/green_progress.png");
	/** Centered over Cancel and reaching the music button's far edge on both sides: 200 + 2 * (4 + 20) = 248, the width of the textures. */
	static final int WIDTH = ActionAreaLayout.LONE_BUTTON
			+ 2 * (ActionAreaLayout.SEAM + ActionAreaLayout.BUTTON_HEIGHT);
	static final int HEIGHT = 5;
	private static final int SEGMENT = 46;

	private ProgressBar() {}

	/** Draws the bar centered on {@code centerX}, filled to {@code fraction}. */
	static void draw(VersionedMatrices matrices, int centerX, int y, double fraction) {
		drawEmpty(matrices, centerX, y);
		fill(matrices, centerX - WIDTH / 2, y, (int) (WIDTH * Math.max(0, Math.min(1, fraction))));
	}

	/** Work of unknown length gets a slow moving segment, never a made-up percentage. */
	static void drawMoving(VersionedMatrices matrices, int centerX, int y) {
		drawEmpty(matrices, centerX, y);
		int travel = WIDTH - SEGMENT;
		long position = (System.currentTimeMillis() / 8) % (travel * 2L);
		int offset = (int) (position <= travel ? position : travel * 2L - position);
		fill(matrices, centerX - WIDTH / 2 + offset, y, SEGMENT);
	}

	private static void drawEmpty(VersionedMatrices matrices, int centerX, int y) {
		VersionedScreen
				.drawTexture(EMPTY_TEXTURE, matrices, centerX - WIDTH / 2, y, 0, 0, WIDTH, HEIGHT, WIDTH, HEIGHT);
	}

	private static void fill(VersionedMatrices matrices, int x, int y, int width) {
		VersionedScreen.drawTexture(FULL_TEXTURE, matrices, x, y, 0, 0, width, HEIGHT, WIDTH, HEIGHT);
	}
}
