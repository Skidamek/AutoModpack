package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * A list row's project pages at its right edge. A published file always shows both tags in the same two places: an
 * underlined link in the brand color for each platform that has its page, a dimmed tag for the other. A mod or pack
 * that neither platform has shows one red {@code !} instead.
 */
public final class PlatformLinks {
	private static final int MODRINTH_COLOR = 0xFF00AF5C;
	private static final int CURSEFORGE_COLOR = 0xFFF16436;
	private static final int TAG_PADDING = 3;
	/** The gap between the tags and the row's text. */
	private static final int TEXT_GAP = 6;
	private static final int EDGE = 2;
	private final Font font;
	private final Chip modrinth;
	private final Chip curseforge;
	private final int tagHeight;
	private final boolean notFound;
	private int left;
	private int top;

	/** Either url may be null. With both null, {@code notFound} shows the red mark; otherwise the row shows nothing. */
	public PlatformLinks(Font font, int rowHeight, String modrinthUrl, String curseforgeUrl, boolean notFound) {
		this.font = font;
		this.tagHeight = rowHeight - 2 * EDGE;
		this.modrinth = modrinthUrl == null ? null : new Chip(this, "MR", MODRINTH_COLOR, "modrinth", modrinthUrl);
		this.curseforge = curseforgeUrl == null ? null
				: new Chip(this, "CF", CURSEFORGE_COLOR, "curseforge", curseforgeUrl);
		this.notFound = notFound && modrinth == null && curseforge == null;
	}

	/** The same link spelled out, for a details pane. */
	public static TextLink namedLink(Font font, String platform, String url) {
		return new TextLink(
				font, VersionedText.str("automodpack.browser." + platform),
				platform.equals("modrinth") ? MODRINTH_COLOR : CURSEFORGE_COLOR, true, press -> UriOpener.openUri(url));
	}

	/** The row's controls, for click, focus and narration routing; the not-found mark is not one. */
	public List<? extends VersionedControl> children() {
		return Stream.of(modrinth, curseforge).filter(Objects::nonNull).toList();
	}

	public boolean shown() {
		return modrinth != null || curseforge != null || notFound;
	}

	/** The width the tags take at a row's right edge, gap to the text included. */
	public static int reserve(Font font) {
		return EDGE + tagsWidth(font) + TEXT_GAP;
	}

	private static int tagWidth(Font font) {
		return Math.max(font.width("MR"), font.width("CF")) + 2 * TAG_PADDING;
	}

	private static int tagsWidth(Font font) {
		return 2 * tagWidth(font) + ActionAreaLayout.SEAM;
	}

	/** Places and draws the tags inside the row whose right edge is {@code rowRight} and top is {@code rowTop}. */
	public void render(VersionedMatrices matrices, int rowRight, int rowTop, int mouseX, int mouseY, float delta) {
		if (!shown()) return;
		left = rowRight - EDGE - tagsWidth(font);
		top = rowTop + EDGE;
		if (notFound) {
			drawTag(matrices, VersionedText.literal("!"), ListChrome.ACCENT_ATTENTION, left, tagsWidth(font));
			return;
		}
		renderTag(matrices, modrinth, "MR", left, mouseX, mouseY, delta);
		renderTag(matrices, curseforge, "CF", left + tagWidth(font) + ActionAreaLayout.SEAM, mouseX, mouseY, delta);
	}

	private void renderTag(
			VersionedMatrices matrices,
			Chip chip,
			String tag,
			int x,
			int mouseX,
			int mouseY,
			float delta) {
		if (chip == null) {
			drawTag(
					matrices, VersionedText.literal(tag).withStyle(ChatFormatting.DARK_GRAY), 0xFFFFFFFF, x,
					tagWidth(font));
			return;
		}
		VersionedScreen.positionWidget(chip, x, top);
		VersionedControl.renderChild(chip, matrices, mouseX, mouseY, delta);
	}

	/** The tooltip of the tag under the pointer, or null when no tag is hovered. */
	public Component hoveredTooltip(int mouseX, int mouseY) {
		if (notFound && mouseX >= left && mouseX < left + tagsWidth(font) && mouseY >= top
				&& mouseY < top + tagHeight) {
			return VersionedText.text("automodpack.browser.source.noPage");
		}
		if (modrinth != null && modrinth.isMouseOver(mouseX, mouseY)) return modrinth.tooltip;
		if (curseforge != null && curseforge.isMouseOver(mouseX, mouseY)) return curseforge.tooltip;
		return null;
	}

	/** Glyphs are 7px tall plus a 1px shadow, and font.width counts the shadow column. */
	private void drawTag(VersionedMatrices matrices, MutableComponent tag, int color, int x, int width) {
		VersionedScreen.drawTextWithShadow(
				matrices, font, tag, x + (width - font.width(tag)) / 2, top + (tagHeight - 8) / 2, color);
	}

	private static final class Chip extends VersionedControl {
		private final PlatformLinks owner;
		private final String tag;
		private final int color;
		private final Component tooltip;

		private Chip(PlatformLinks owner, String tag, int color, String platform, String url) {
			super(0, 0, tagWidth(owner.font), owner.tagHeight, VersionedText.text("automodpack.browser." + platform));
			setPressAction(press -> UriOpener.openUri(url));
			this.owner = owner;
			this.tag = tag;
			this.color = color;
			this.tooltip = VersionedText.text("automodpack.browser." + platform).append("\n" + url);
		}

		@Override
		protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
			owner.drawTag(
					matrices, VersionedText.literal(tag).withStyle(ChatFormatting.UNDERLINE),
					isControlHighlighted(mouseX, mouseY) ? 0xFFFFFFFF : color, controlX(), getWidth());
		}
	}
}
