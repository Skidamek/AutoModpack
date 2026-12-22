package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * A list row's source tags at the row's right edge: Modrinth and CurseForge links in brand colors, or one red {@code !}
 * when a mod has no source on either. Each kind keeps its own column down the list, Modrinth left of the others. They
 * are bare text at rest and light up under the pointer.
 */
public final class PlatformLinks {
	private static final int MODRINTH_COLOR = 0xFF00AF5C;
	private static final int CURSEFORGE_COLOR = 0xFFF16436;
	private static final String NOT_FOUND_TAG = "!";
	private static final int TAG_PADDING = 3;
	/** The gap between the tags and the row's text. */
	private static final int TEXT_GAP = 6;
	private static final int EDGE = 2;
	private final Font font;
	private final Chip modrinth;
	private final Chip curseforge;
	private final int badgeWidth;
	private final int badgeHeight;
	private final boolean notFound;
	private int notFoundLeft;
	private int notFoundTop;

	/**
	 * Either url may be null. With both null, {@code notFound} shows the red badge (a mod with no source); otherwise
	 * the row has no badges.
	 */
	public PlatformLinks(Font font, int rowHeight, String modrinthUrl, String curseforgeUrl, boolean notFound) {
		this.font = font;
		this.badgeHeight = rowHeight - 2 * EDGE;
		this.badgeWidth = Math.max(font.width("MR"), font.width("CF")) + 2 * TAG_PADDING;
		this.modrinth = modrinthUrl == null ? null : new Chip(this, "MR", MODRINTH_COLOR, "modrinth", modrinthUrl);
		this.curseforge = curseforgeUrl == null ? null
				: new Chip(this, "CF", CURSEFORGE_COLOR, "curseforge", curseforgeUrl);
		this.notFound = notFound && modrinth == null && curseforge == null;
	}

	/** The row's controls, for click, focus and narration routing; the not-found badge is not one. */
	public List<? extends VersionedControl> children() {
		return Stream.of(modrinth, curseforge).filter(Objects::nonNull).toList();
	}

	/** The tag columns these rows need: one for Modrinth, one for CurseForge and the not-found badge. */
	public static int columns(List<PlatformLinks> rows) {
		int left = rows.stream().anyMatch(row -> row.modrinth != null) ? 1 : 0;
		int right = rows.stream().anyMatch(row -> row.curseforge != null || row.notFound) ? 1 : 0;
		return left + right;
	}

	/** The width {@code columns} tag columns take at a row's right edge, gap to the text included. */
	public int reserve(int columns) {
		if (columns == 0) return 0;
		return EDGE + columns * badgeWidth + (columns - 1) * ActionAreaLayout.SEAM + TEXT_GAP;
	}

	/** Places and draws the badges in the list's {@code columns}, inside the row whose right edge is {@code rowRight} and top is {@code rowTop}. */
	public void render(
			VersionedMatrices matrices,
			int columns,
			int rowRight,
			int rowTop,
			int mouseX,
			int mouseY,
			float delta) {
		int top = rowTop + EDGE;
		int left = rowRight - EDGE - badgeWidth;
		if (notFound) {
			notFoundLeft = left;
			notFoundTop = top;
			drawTag(matrices, NOT_FOUND_TAG, ListChrome.ACCENT_ERROR, left, top);
			return;
		}
		if (curseforge != null) {
			VersionedScreen.positionWidget(curseforge, left, top);
			VersionedControl.renderChild(curseforge, matrices, mouseX, mouseY, delta);
		}
		if (modrinth != null) {
			int modrinthLeft = left - (columns - 1) * (badgeWidth + ActionAreaLayout.SEAM);
			VersionedScreen.positionWidget(modrinth, modrinthLeft, top);
			VersionedControl.renderChild(modrinth, matrices, mouseX, mouseY, delta);
		}
	}

	/** The tooltip of the badge under the pointer, or null when no badge is hovered. */
	public Component hoveredTooltip(int mouseX, int mouseY) {
		if (overNotFound(mouseX, mouseY)) return VersionedText.text("automodpack.browser.source.none");
		if (modrinth != null && modrinth.isMouseOver(mouseX, mouseY)) return modrinth.tooltip;
		if (curseforge != null && curseforge.isMouseOver(mouseX, mouseY)) return curseforge.tooltip;
		return null;
	}

	private boolean overNotFound(int mouseX, int mouseY) {
		return notFound && mouseX >= notFoundLeft && mouseX < notFoundLeft + badgeWidth && mouseY >= notFoundTop
				&& mouseY < notFoundTop + badgeHeight;
	}

	/** Glyphs are 7px tall plus a 1px shadow, and font.width counts the shadow column. */
	private void drawTag(VersionedMatrices matrices, String tag, int color, int left, int top) {
		VersionedScreen.drawTextWithShadow(
				matrices, font, VersionedText.literal(tag), left + (badgeWidth - font.width(tag)) / 2,
				top + (badgeHeight - 8) / 2, color);
	}

	private static final class Chip extends VersionedControl {
		private final PlatformLinks owner;
		private final String tag;
		private final int color;
		private final Component tooltip;

		private Chip(PlatformLinks owner, String tag, int color, String platform, String url) {
			super(0, 0, owner.badgeWidth, owner.badgeHeight, VersionedText.text("automodpack.browser." + platform));
			setPressAction(press -> UriOpener.openUri(url));
			this.owner = owner;
			this.tag = tag;
			this.color = color;
			this.tooltip = VersionedText.text("automodpack.browser." + platform).append("\n" + url);
		}

		@Override
		protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
			if (isControlHighlighted(mouseX, mouseY)) {
				ListChrome
						.drawSurface(matrices, controlX(), controlY(), getWidth(), getHeight(), ListChrome.Look.HOVER);
			}
			owner.drawTag(matrices, tag, color, controlX(), controlY());
		}
	}
}
