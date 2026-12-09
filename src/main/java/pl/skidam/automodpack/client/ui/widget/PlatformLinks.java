package pl.skidam.automodpack.client.ui.widget;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.gui.Font;

import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.net.UriOpener;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/**
 * A list row's source badges, nested inside the right end of the row's card at {@link ListChrome#INSET} like every
 * in-row control and packed against its right edge: Modrinth and CurseForge buttons in brand colors, or one red
 * {@code !} badge when a mod has no source on either.
 */
public final class PlatformLinks {
	private static final int MODRINTH_COLOR = 0xFF00AF5C;
	private static final int CURSEFORGE_COLOR = 0xFFF16436;
	private static final String NOT_FOUND_TAG = "!";
	/** Room on each side of the widest tag when a short card makes the badge narrower than its text. */
	private static final int TAG_PADDING = 4;
	/** The gap between the badges and the row's text. */
	private static final int TEXT_GAP = 4;
	private final Font font;
	private final List<Chip> chips;
	private final int badgeWidth;
	private final int badgeHeight;
	private final boolean notFound;
	private int notFoundLeft;
	private int notFoundTop;

	/**
	 * Either url may be null. With both null, {@code notFound} shows the red badge (a mod with no source); otherwise
	 * the row has no badges and reserves no space.
	 */
	public PlatformLinks(Font font, int cardHeight, String modrinthUrl, String curseforgeUrl, boolean notFound) {
		this.font = font;
		this.badgeHeight = ListChrome.insetSize(cardHeight);
		this.badgeWidth = Math.max(badgeHeight, Math.max(font.width("MR"), font.width("CF")) + 2 * TAG_PADDING);
		List<Chip> built = new ArrayList<>();
		if (modrinthUrl != null) built.add(new Chip(this, "MR", MODRINTH_COLOR, "modrinth", modrinthUrl));
		if (curseforgeUrl != null) built.add(new Chip(this, "CF", CURSEFORGE_COLOR, "curseforge", curseforgeUrl));
		this.chips = List.copyOf(built);
		this.notFound = notFound && chips.isEmpty();
	}

	/** The row's controls, for click, focus and narration routing; the not-found badge is not one. */
	public List<? extends VersionedControl> children() {
		return chips;
	}

	/** The width the badges take at a card's right edge, inset and gap to the text included; 0 without badges. */
	public int reserve() {
		int count = notFound ? 1 : chips.size();
		if (count == 0) return 0;
		return ListChrome.INSET + count * badgeWidth + (count - 1) * ActionAreaLayout.SEAM + TEXT_GAP;
	}

	/** Places and draws the badges inside the card whose right edge is {@code cardRight} and top is {@code cardTop}. */
	public void render(VersionedMatrices matrices, int cardRight, int cardTop, int mouseX, int mouseY, float delta) {
		int top = cardTop + ListChrome.INSET;
		int left = cardRight - ListChrome.INSET - badgeWidth;
		if (notFound) {
			notFoundLeft = left;
			notFoundTop = top;
			ListChrome.drawSurface(matrices, left, top, badgeWidth, badgeHeight, ListChrome.Look.IDLE);
			drawTag(matrices, NOT_FOUND_TAG, ListChrome.ACCENT_ERROR, left, top);
			return;
		}
		for (int i = chips.size() - 1; i >= 0; i--) {
			Chip chip = chips.get(i);
			VersionedScreen.positionWidget(chip, left, top);
			VersionedControl.renderChild(chip, matrices, mouseX, mouseY, delta);
			left -= badgeWidth + ActionAreaLayout.SEAM;
		}
	}

	/** Whether the pointer is on a badge, so the row can keep its own tooltip out of the badge's way. */
	public boolean isMouseOver(int mouseX, int mouseY) {
		return overNotFound(mouseX, mouseY) || chips.stream().anyMatch(chip -> chip.isMouseOver(mouseX, mouseY));
	}

	/** Shows the not-found badge's tooltip while the pointer is on it; the buttons carry their own. */
	public void showTooltip(int mouseX, int mouseY) {
		if (overNotFound(mouseX, mouseY)) {
			VersionedScreen
					.showComponentTooltip(VersionedText.text("automodpack.browser.source.custom"), mouseX, mouseY);
		}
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

	private static final class Chip extends ListControlButton {
		private final PlatformLinks owner;
		private final String tag;
		private final int color;

		private Chip(PlatformLinks owner, String tag, int color, String platform, String url) {
			super(0, 0, owner.badgeWidth, owner.badgeHeight, VersionedText.text("automodpack.browser." + platform),
					press -> UriOpener.openUri(url));
			this.owner = owner;
			this.tag = tag;
			this.color = color;
			VersionedScreen.setTooltip(this, VersionedText.text("automodpack.browser." + platform).append("\n" + url));
		}

		@Override
		protected void drawContent(
				VersionedMatrices matrices,
				int left,
				int top,
				int width,
				int height,
				boolean highlighted) {
			owner.drawTag(matrices, tag, color, left, top);
		}
	}
}
