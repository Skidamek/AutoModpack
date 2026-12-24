package pl.skidam.automodpack.client.ui.versioned;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;

/*? if <1.19.4 {*/
/*import net.minecraft.client.gui.components.Widget;
*//*?} elif <26.1 {*/
/*import net.minecraft.client.gui.components.Renderable;
*//*?}*/

import pl.skidam.automodpack.client.ui.widget.DropdownWidget;
import pl.skidam.automodpack.client.ui.widget.ListChrome;
import pl.skidam.automodpack.client.ui.widget.RowListWidget;
import pl.skidam.automodpack.client.ui.widget.CheckboxWidget;
import pl.skidam.automodpack.client.ui.widget.TextScrollWidget;

/*? if >= 1.21.9 {*/
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
/*?}*/

/*? if >=1.21.6 {*/
import net.minecraft.client.gui.GuiPipeline;
/*?} else if >=1.21.2 {*/
/*import net.minecraft.client.renderer.RenderType;
import java.util.function.Function;
*//*?}*/

/*? if <1.20 {*/
/*import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.GuiComponent;
*//*?} elif >=26.1 {*/
import net.minecraft.client.gui.GuiGraphicsExtractor;
/*?} else {*/
/*import net.minecraft.client.gui.GuiGraphics;
*//*?}*/

import pl.skidam.automodpack.client.ClientTextures;
import pl.skidam.automodpack.client.ScreenImpl;
import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.net.UriOpener;

public class VersionedScreen extends Screen {
	private static final Logger LOGGER = LogManager.getLogger(VersionedScreen.class);

	private static final long BUSY_DEFER_MILLIS = 500L;

	/** True from {@link #removed()} until the next {@link #init()}; task deliveries are dropped while it is set. */
	private boolean closed;
	private int tasksInFlight;
	private boolean busyPending;
	private boolean busyShown;
	private long busyStartedAt;

	/** True while the screen has been removed and not reopened yet; subclasses read it but never change it. */
	protected final boolean isScreenClosed() {
		return closed;
	}

	protected VersionedScreen(Component title) {
		super(title);
	}

	/**
	 * Runs {@code work} off the player thread and delivers its result on the client thread, only while this screen is
	 * still open. The background work itself always finishes, so a write started just before closing is never lost.
	 */
	protected final <T> Future<?> task(Callable<T> work, Consumer<T> onResult) {
		return task(work, onResult, failure -> LOGGER.error("A screen task failed", failure));
	}

	/** The error path is only delivered while the screen is open too; a close drops the screen's reaction, not the work. */
	protected final <T> Future<?> task(Callable<T> work, Consumer<T> onResult, Consumer<Throwable> onError) {
		tasksInFlight++;
		try {
			return ScreenManager.background(() -> {
				T result;
				try {
					result = work.call();
				} catch (Throwable failure) {
					deliver(() -> onError.accept(failure));
					return;
				}
				deliver(() -> onResult.accept(result));
			});
		} catch (RuntimeException rejected) {
			// The executor refused the work, so nothing will ever deliver and clear the counter.
			tasksInFlight--;
			throw rejected;
		}
	}

	private void deliver(Runnable delivery) {
		ScreenManager.clientThread(() -> {
			if (tasksInFlight > 0) tasksInFlight--;
			if (closed) return;
			delivery.run();
		});
	}

	/** True while at least one task started by {@link #task} has not delivered yet; screens use it to stop re-entry. */
	protected final boolean taskBusy() {
		return tasksInFlight > 0;
	}

	/**
	 * Runs work off the player thread for a controller or helper that has no screen lifecycle of its own. Unlike
	 * {@link #task}, nobody is waiting on a result: the block owns its own client-thread delivery, and an escaped
	 * failure is logged instead of disappearing into the executor.
	 */
	public static Future<?> backgroundTask(Runnable work) {
		return ScreenManager.background(() -> {
			try {
				work.run();
			} catch (Throwable failure) {
				LOGGER.error("A screen background task failed", failure);
			}
		});
	}

	// Vanilla keeps its render list private on every version, so the screen mirrors it to control when widgets draw.
	/*? if <1.19.4 {*/
	/*private final List<Widget> renderOrder = new ArrayList<>();
	*//*?} elif <26.1 {*/
	/*private final List<Renderable> renderOrder = new ArrayList<>();
	*//*?}*/

	/*? if <1.19.4 {*/
	/*@Override
	protected <T extends GuiEventListener & Widget & NarratableEntry> T addRenderableWidget(T widget) {
		T added = super.addRenderableWidget(widget);
		renderOrder.add(widget);
		return added;
	}

	private void renderWidgets(PoseStack matrices, int mouseX, int mouseY, float delta) {
		for (Widget widget : renderOrder) widget.render(matrices, mouseX, mouseY, delta);
	}
	*//*?} elif <26.1 {*/
	/*@Override
	protected <T extends GuiEventListener & Renderable & NarratableEntry> T addRenderableWidget(T widget) {
		T added = super.addRenderableWidget(widget);
		renderOrder.add(widget);
		return added;
	}

	private void renderWidgets(GuiGraphics matrices, int mouseX, int mouseY, float delta) {
		for (Renderable renderable : renderOrder) renderable.render(matrices, mouseX, mouseY, delta);
	}
	*//*?}*/

	// The mirror only exists where the frame runs the widget pass itself; 26.x walks the vanilla list.
	// Every version disposes a detached widget's tooltip so a replaced row cannot answer for its successor.
	/*? if <26.1 {*/
	/*@Override
	protected void removeWidget(GuiEventListener listener) {
		super.removeWidget(listener);
		renderOrder.remove(listener);
		widgetTooltips.remove(listener);
	}

	@Override
	protected void clearWidgets() {
		super.clearWidgets();
		renderOrder.clear();
		widgetTooltips.clear();
	}
	*//*?} else {*/
	@Override
	protected void removeWidget(GuiEventListener listener) {
		super.removeWidget(listener);
		widgetTooltips.remove(listener);
	}

	@Override
	protected void clearWidgets() {
		super.clearWidgets();
		widgetTooltips.clear();
	}
	/*?}*/

	/**
	 * The one frame order on every version: background, content behind widgets, widgets, the screen's own content over
	 * them, then the tooltip on top. Vanilla splits these phases differently per version (widgets over custom content on the
	 * legacy render, custom content over widgets since 1.20.6), which made every overlay's stacking a gamble.
	 * Since 1.21.8 vanilla draws the background itself before {@code render} (its blur budget allows exactly one
	 * blur per frame), so there we must not touch the background again.
	 */
	/*? if <1.20 {*/
	/*@Override
	public void render(PoseStack matrix, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices();
		super.renderBackground(matrix);
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		this.renderWidgets(matrix, mouseX, mouseY, delta);
	*//*?} elif >=26.4 {*/
	@Override
	public void extractRenderState(GuiGraphicsExtractor matrix) {
		VersionedMatrices matrices = new VersionedMatrices(matrix);
		int mouseX = matrix.mouseX();
		int mouseY = matrix.mouseY();
		float delta = matrix.partialTicks();
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		super.extractRenderState(matrix);
	/*?} elif >=26.1 {*/
	/*@Override
	public void extractRenderState(GuiGraphicsExtractor matrix, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(matrix);
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		super.extractRenderState(matrix, mouseX, mouseY, delta);
	*//*?} elif <1.20.2 {*/
	/*@Override
	public void render(GuiGraphics matrix, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(matrix);
		super.renderBackground(matrices.getContext());
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		this.renderWidgets(matrices.getContext(), mouseX, mouseY, delta);
	*//*?} elif <1.21.8 {*/
	/*@Override
	public void render(GuiGraphics matrix, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(matrix);
		super.renderBackground(matrices.getContext(), mouseX, mouseY, delta);
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		this.renderWidgets(matrices.getContext(), mouseX, mouseY, delta);
	*//*?} else {*/
	/*@Override
	public void render(GuiGraphics matrix, int mouseX, int mouseY, float delta) {
		VersionedMatrices matrices = new VersionedMatrices(matrix);
		versionedRenderBehind(matrices, mouseX, mouseY, delta);
		this.renderWidgets(matrices.getContext(), mouseX, mouseY, delta);
	*//*?}*/
		versionedRender(matrices, mouseX, mouseY, delta);
		renderMenus(matrices, mouseX, mouseY, delta);
		renderTooltips(matrices, mouseX, mouseY);
	}

	/** The one dropdown factory; registered so the frame can render its menu on top and close it on outside clicks. */
	protected final DropdownWidget dropdownWidget(int x, int y, int width, int height, Component message) {
		DropdownWidget dropdown = new DropdownWidget(this.minecraft, this.font, x, y, width, height, message);
		this.dropdowns.add(dropdown);
		this.addRenderableWidget(dropdown);
		return dropdown;
	}

	/** True while any dropdown menu is open; screens gate the UI underneath on it. */
	protected final boolean menuOpen() {
		for (DropdownWidget dropdown : dropdowns) {
			if (dropdown.isMenuOpen()) return true;
		}
		return false;
	}

	/** Closes every open dropdown menu; true when something was open, so onClose can close the menu before the screen. */
	protected final boolean closeOpenMenus() {
		boolean open = menuOpen();
		for (DropdownWidget dropdown : dropdowns) dropdown.closeMenu();
		return open;
	}

	/** The open menu panels, for the test bridge. */
	public final List<RowListWidget> openMenus() {
		List<RowListWidget> menus = new ArrayList<>();
		for (DropdownWidget dropdown : dropdowns) {
			if (dropdown.isMenuOpen()) menus.add(dropdown.menu());
		}
		return menus;
	}

	private void renderMenus(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		/*? if <1.21.8 {*/
		/*// Pending screen text must rasterize before the menu panel fills, or the later batch flush paints the panel under it.
		Minecraft.getInstance().renderBuffers().bufferSource().endBatch();
		*//*?}*/
		for (DropdownWidget dropdown : dropdowns) dropdown.renderMenu(matrices, mouseX, mouseY, delta);
	}

	/*? if >= 1.21.9 {*/
	@Override
	public boolean mouseClicked(MouseButtonEvent event, boolean bl) {
		/*? if >= 26.3 {*/
		int primaryButton = 1;
		/*?} else {*/
		/*int primaryButton = 0;
		*//*?}*/
		if (event.button() == primaryButton) {
			for (DropdownWidget dropdown : dropdowns) {
				if (dropdown.consumeMenuClick(event.x(), event.y(), event.button())) return true;
			}
		}
		return super.mouseClicked(event, bl);
	}
	/*?} else {*/
	/*@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		if (button == 0) for (DropdownWidget dropdown : dropdowns) if (dropdown.consumeMenuClick(mouseX, mouseY, button)) return true;
		return super.mouseClicked(mouseX, mouseY, button);
	}
	*//*?}*/

	/*? if <1.20.2 {*/
	/*@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
		for (DropdownWidget dropdown : dropdowns) if (dropdown.consumeMenuScroll(mouseX, mouseY, delta)) return true;
		return super.mouseScrolled(mouseX, mouseY, delta);
	}
	*//*?} else {*/
	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double xDelta, double yDelta) {
		for (DropdownWidget dropdown : dropdowns) {
			if (dropdown.consumeMenuScroll(mouseX, mouseY, yDelta)) return true;
		}
		return super.mouseScrolled(mouseX, mouseY, xDelta, yDelta);
	}
	/*?}*/

	public void versionedRender(VersionedMatrices matrices, int mouseX, int mouseY, float delta) { }

	/** The screen's own content under its widgets, such as the card behind a checkbox; {@link #versionedRender} draws over them. */
	protected void versionedRenderBehind(VersionedMatrices matrices, int mouseX, int mouseY, float delta) { }

	/** Re-runs init so every widget reflects the current fields; for when one change reshapes the whole screen. */
	protected void rebuild() {
		/*? if >=1.19.2 {*/
		this.rebuildWidgets();
		/*?} else {*/

		/*this.init(this.minecraft, this.width, this.height);
		*//*?}*/
	}


	/*? if >=1.20 {*/
	public static void drawCenteredTextWithShadow(VersionedMatrices matrices, Font textRenderer, Component text, int centerX, int y, int color) {
		/*? if >=26.1 {*/
		matrices.getContext().text(textRenderer, text, centerX - textRenderer.width(text) / 2, y, color, true);
		/*?} else {*/
		/*matrices.getContext().drawCenteredString(textRenderer, text, centerX, y, color);
		*//*?}*/
	}
	/*?} else {*/
	/*public static void drawCenteredTextWithShadow(VersionedMatrices matrices, Font textRenderer, Component text, int centerX, int y, int color) {
		textRenderer.drawShadow(matrices.getContext(), text, (float)(centerX - textRenderer.width(text) / 2), (float)y, color);
	}
	*//*?}*/

	/*? if >=1.20 {*/
	public static void drawTextWithShadow(VersionedMatrices matrices, Font textRenderer, Component text, int x, int y, int color) {
		/*? if >=26.1 {*/
		matrices.getContext().text(textRenderer, text, x, y, color, true);
		/*?} else {*/
		/*matrices.getContext().drawString(textRenderer, text, x, y, color, true);
		*//*?}*/
	}
	/*?} else {*/
	/*public static void drawTextWithShadow(VersionedMatrices matrices, Font textRenderer, Component text, int x, int y, int color) {
		textRenderer.drawShadow(matrices.getContext(), text, (float)x, (float)y, color);
	}
	*//*?}*/

	protected final int panelWidth(int preferredWidth) {
		return Math.min(preferredWidth, Math.max(1, this.width - 24));
	}

	protected final int panelLeft(int preferredWidth) {
		return (this.width - panelWidth(preferredWidth)) / 2;
	}

	protected final ActionDefinition secondaryAction(Component message, Button.OnPress onPress) {
		return action(message, onPress, ActionAreaLayout.Role.SECONDARY, true);
	}

	protected final ActionDefinition optionalAction(Component message, Button.OnPress onPress) {
		return action(message, onPress, ActionAreaLayout.Role.OPTIONAL, true);
	}

	protected final ActionDefinition primaryAction(Component message, Button.OnPress onPress) {
		return action(message, onPress, ActionAreaLayout.Role.PRIMARY, true);
	}

	protected final ActionDefinition disabledAction(Component message) {
		return action(message, button -> {}, ActionAreaLayout.Role.OPTIONAL, false);
	}

	private ActionDefinition action(Component message, Button.OnPress onPress, ActionAreaLayout.Role role, boolean enabled) {
		return new ActionDefinition(message, onPress, role, enabled);
	}

	protected final ActionRow actionRow(ActionAreaLayout.RowKind kind, ActionDefinition... actions) {
		return new ActionRow(kind, List.of(actions));
	}

	/** The height the rows take once laid out. */
	protected final int actionAreaHeight(ActionRow... rows) {
		return this.height - actionAreaTop(this.height - ActionAreaLayout.BUTTON_HEIGHT, rows);
	}

	protected final List<AbstractWidget> addActionArea(int bottomY, ActionRow... rows) {
		return addActionArea(bottomY, false, rows);
	}

	protected final List<AbstractWidget> addActionAreaAt(int topY, ActionRow... rows) {
		return addActionArea(topY, true, rows);
	}

	protected final int actionAreaTop(int bottomY, ActionRow... rows) {
		return buildActionArea(bottomY, false, rows).layout().top();
	}

	/** Page lists and cards span min(screen - 20, 440), so a row never leaves the screen. */
	public static final int PAGE_WIDTH = 440;
	/** The page header band: the title line, one muted subtitle line, then content from PAGE_TOP down. */
	public static final int PAGE_TITLE_Y = 10;
	public static final int PAGE_SUBTITLE_Y = 22;
	public static final int PAGE_TOP = 36;

	protected final int pageWidth() {
		return Math.max(1, Math.min(PAGE_WIDTH, this.width - 20));
	}

	protected final int pageLeft() {
		return (this.width - pageWidth()) / 2;
	}

	/** Receives the header text cut to fit; the test bridge installs its recorder. */
	public interface HeaderCutListener {
		void headerCut(VersionedScreen screen, List<String> cut);
	}

	private static volatile HeaderCutListener headerCutListener;

	public static void listenHeaderCuts(HeaderCutListener listener) {
		headerCutListener = listener;
	}

	/**
	 * The page header: a bold title and at most one gray subtitle line, both centered on the page. Text that does not
	 * fit is cut, and hovering the cut subtitle shows it whole; {@code reserve} keeps the title clear of header controls.
	 */
	protected final void drawPageHeader(VersionedMatrices matrices, Component title, Component subtitle, int reserve, int mouseX, int mouseY) {
		int titleWidth = Math.max(1, pageWidth() - 2 * reserve);
		String titleText = title.getString();
		String titleShown = truncateToWidth(this.font, titleText, titleWidth);
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(titleShown).withStyle(ChatFormatting.BOLD), this.width / 2, PAGE_TITLE_Y, TextColors.WHITE);
		HeaderCutListener listener = headerCutListener;
		List<String> cut = listener == null ? null : new ArrayList<>(2);
		if (cut != null && !titleShown.equals(titleText)) cut.add(titleText);
		if (subtitle == null) {
			reportHeaderCut(listener, cut);
			return;
		}
		String full = subtitle.getString();
		String shown = truncateToWidth(this.font, full, pageWidth());
		if (cut != null && !shown.equals(full)) cut.add(full);
		reportHeaderCut(listener, cut);
		drawCenteredTextWithShadow(matrices, this.font, VersionedText.literal(shown).withStyle(ChatFormatting.GRAY).withStyle(subtitle.getStyle()), this.width / 2, PAGE_SUBTITLE_Y, TextColors.WHITE);
		int shownWidth = this.font.width(shown);
		if (!shown.equals(full) && mouseY >= PAGE_SUBTITLE_Y && mouseY < PAGE_SUBTITLE_Y + LINE_HEIGHT && Math.abs(mouseX - this.width / 2) <= shownWidth / 2) {
			showComponentTooltip(VersionedText.literal(String.join("\n", wrapToWidth(this.font, full, 240))), mouseX, mouseY);
		}
	}

	/** The page header at the left edge, for a page with controls at the right; hovering a cut line shows it whole. */
	protected final void drawPageHeaderAt(VersionedMatrices matrices, String title, Component subtitle, int left, int room, int mouseX, int mouseY) {
		String titleShown = title;
		if (this.font.width(VersionedText.literal(title).withStyle(ChatFormatting.BOLD)) > room) {
			titleShown = truncateToWidth(this.font, title, Math.max(1, room * 5 / 6));
		}
		drawTextWithShadow(matrices, this.font, VersionedText.literal(titleShown).withStyle(ChatFormatting.BOLD), left, PAGE_TITLE_Y, TextColors.WHITE);
		String full = subtitle.getString();
		String shown = truncateToWidth(this.font, full, room);
		drawTextWithShadow(matrices, this.font, VersionedText.literal(shown).withStyle(ChatFormatting.GRAY).withStyle(subtitle.getStyle()), left, PAGE_SUBTITLE_Y, TextColors.WHITE);
		if (mouseX < left || mouseX >= left + room) return;
		if (!titleShown.equals(title) && mouseY >= PAGE_TITLE_Y && mouseY < PAGE_TITLE_Y + LINE_HEIGHT) {
			showComponentTooltip(VersionedText.literal(title), mouseX, mouseY);
		} else if (!shown.equals(full) && mouseY >= PAGE_SUBTITLE_Y && mouseY < PAGE_SUBTITLE_Y + LINE_HEIGHT) {
			showComponentTooltip(VersionedText.literal(full), mouseX, mouseY);
		}
	}

	private void reportHeaderCut(HeaderCutListener listener, List<String> cut) {
		if (listener != null && cut != null) listener.headerCut(this, List.copyOf(cut));
	}

	/** Dialog paragraphs wrap in min(screen - 40, 360): vanilla confirm text width, with room for a scrollbar. */
	public static final int DIALOG_WIDTH = 360;
	/** Vanilla ConfirmScreen pads its buttons 16px under the message. */
	private static final int DIALOG_BUTTON_GAP = 16;
	/** Vanilla header title line, and the footer button line 28px above the bottom edge. */
	private static final int DIALOG_TOP = 12;
	private static final int DIALOG_BOTTOM = 8;
	/** The space between our own body lines and the server notes box under them. */
	private static final int NOTES_GAP = 6;
	/** The notes box is never shorter than this while the screen has room, however short our own lines are. */
	private static final int NOTES_MIN_LINES = 6;

	protected final int dialogWidth() {
		return Math.max(1, Math.min(DIALOG_WIDTH, this.width - 40));
	}

	protected final int dialogLeft() {
		return (this.width - dialogWidth()) / 2;
	}

	/** The space between a card's edge and what it holds. */
	private static final int CARD_PADDING = 10;
	private static final int CARD_FILL = 0x96000000;
	/** A thin line between the parts of a card or a page. */
	protected static final int DIVIDER = 0x32FFFFFF;
	private static final int CARD_SUBTITLE_Y = 12;
	private static final int CARD_BUTTON_GAP = 12;
	/** What a list inside a card leaves free at its right for its scrollbar; its window is that much narrower too, so its left edge stays. */
	protected static final int CARD_SCROLLBAR = 12;
	/** The one accent a card uses, for a fact or a sentence the player must not miss. */
	protected static final int CARD_ACCENT = ListChrome.ACCENT_ATTENTION;
	private int cardTop;
	private int cardBottom;

	/** How wide text in a scrolling part of a card can be. */
	protected final int cardScrollWidth() {
		return dialogWidth() - CARD_SCROLLBAR;
	}

	/** Whether the dialog is a dark card: a left-aligned header over a thin line, left-aligned text, and buttons as wide as the text. */
	protected boolean card() {
		return false;
	}

	/** The height of a card's header, from its title to the line under it. */
	protected static int cardHeaderHeight(boolean subtitle) {
		return (subtitle ? CARD_SUBTITLE_Y : 0) + LINE_HEIGHT + 6;
	}

	/** The card and the line under its header; a card screen calls it from {@link #versionedRenderBehind}. */
	protected final void drawCard(VersionedMatrices matrices, boolean subtitle) {
		int left = dialogLeft();
		int right = left + dialogWidth();
		matrices.fill(left - CARD_PADDING, cardTop, right + CARD_PADDING, cardBottom, CARD_FILL);
		int line = cardTop + CARD_PADDING + cardHeaderHeight(subtitle) - 1;
		matrices.fill(left, line, right, line + 1, DIVIDER);
	}

	/**
	 * A card's header: the bold title, a gray subtitle and a gray note at the right. {@code reserve} is the width of a
	 * control at the right of the title row; the note then sits on the subtitle row.
	 */
	protected final void drawCardHeader(VersionedMatrices matrices, String title, String subtitle, String note, int reserve) {
		int left = dialogLeft();
		int width = dialogWidth();
		int top = cardTop + CARD_PADDING;
		int noteWidth = note.isEmpty() ? 0 : this.font.width(note) + GAP_TEXT;
		boolean noteBelow = reserve > 0;
		int titleRoom = Math.max(1, width - (noteBelow ? reserve + GAP_TEXT : noteWidth));
		Component bold = VersionedText.literal(title).withStyle(ChatFormatting.BOLD);
		if (this.font.width(bold) > titleRoom) {
			// Bold letters are a pixel wider each, so the cut leaves room for them.
			String cut = truncateToWidth(this.font, title, Math.max(1, titleRoom - titleRoom / 6));
			bold = VersionedText.literal(cut).withStyle(ChatFormatting.BOLD);
		}
		drawTextWithShadow(matrices, this.font, bold, left, top, TextColors.WHITE);
		if (!note.isEmpty()) {
			drawTextWithShadow(matrices, this.font, VersionedText.literal(note).withStyle(ChatFormatting.GRAY),
					left + width - noteWidth + GAP_TEXT, top + (noteBelow ? CARD_SUBTITLE_Y : 0), TextColors.WHITE);
		}
		if (subtitle.isEmpty()) return;
		String shown = truncateToWidth(this.font, subtitle, Math.max(1, width - (noteBelow ? noteWidth : 0)));
		drawTextWithShadow(matrices, this.font, VersionedText.literal(shown).withStyle(ChatFormatting.GRAY), left, top + CARD_SUBTITLE_Y, TextColors.WHITE);
	}

	/** The space between two texts on one card row. */
	protected static final int GAP_TEXT = 8;

	protected static MutableComponent accented(MutableComponent text) {
		return text.withStyle(style -> style.withColor(TextColor.fromRgb(CARD_ACCENT & 0xFFFFFF)));
	}

	/** Wrapped lines in the card's accent color. */
	protected static List<MutableComponent> accentParagraph(Font font, String text, int maxWidth) {
		List<MutableComponent> lines = new ArrayList<>();
		for (MutableComponent line : wrapParagraph(font, text, maxWidth)) lines.add(accented(line));
		return lines;
	}

	/** How much height a dialog's own parts can share on this screen, before its body has to scroll. */
	protected final int dialogRoom() {
		return this.height - DIALOG_TOP - (card() ? DIALOG_TOP : DIALOG_BOTTOM);
	}

	/** Everything a dialog takes besides its header content and body: the gaps and the stack and buttons under them. */
	protected final int dialogFrameHeight(int stackHeight, ActionRow... rows) {
		return LINE_HEIGHT + buttonGap() + stackHeight + (stackHeight > 0 ? ActionAreaLayout.GAP : 0) + actionAreaHeight(rows);
	}

	/** The space between a dialog's body and the checkboxes or buttons under it. */
	protected int buttonGap() {
		return card() ? CARD_BUTTON_GAP : DIALOG_BUTTON_GAP;
	}

	/** Where a laid-out dialog draws its title, the body window, the stack under it and the action rows. */
	protected record Dialog(int titleTop, int bodyTop, int bodyBottom, int stackTop, int actionsTop) {}

	/**
	 * The dialog rule, after vanilla ConfirmScreen: title, body, an optional stack (checkboxes, a field) and the
	 * action rows form one block centered on the screen, 16px under the body. The stack belongs to the buttons, one
	 * row gap above them. A block too tall for the screen pins the title to the header line and the buttons to the
	 * footer line, and only the body scrolls.
	 */
	protected final Dialog layoutDialog(int titleHeight, int bodyHeight, int stackHeight, ActionRow... rows) {
		Dialog dialog = placeDialog(titleHeight, bodyHeight, stackHeight, rows);
		cardTop = dialog.titleTop() - CARD_PADDING;
		cardBottom = dialog.actionsTop() + actionAreaHeight(rows) + CARD_PADDING;
		return dialog;
	}

	private Dialog placeDialog(int titleHeight, int bodyHeight, int stackHeight, ActionRow... rows) {
		int header = titleHeight > 0 ? titleHeight + LINE_HEIGHT : 0;
		int stackGap = stackHeight > 0 ? ActionAreaLayout.GAP : 0;
		int actions = stackHeight + stackGap + actionAreaHeight(rows);
		int block = header + bodyHeight + buttonGap() + actions;
		int top = (this.height - block) / 2;
		if (top >= DIALOG_TOP) {
			int bodyBottom = top + header + bodyHeight;
			int stackTop = bodyBottom + buttonGap();
			return new Dialog(top, top + header, bodyBottom, stackTop, stackTop + stackHeight + stackGap);
		}
		int stackTop = this.height - (card() ? DIALOG_TOP : DIALOG_BOTTOM) - actions;
		int bodyBottom = Math.max(DIALOG_TOP + header + LINE_HEIGHT, stackTop - buttonGap());
		return new Dialog(DIALOG_TOP, DIALOG_TOP + header, bodyBottom, stackTop, stackTop + stackHeight + stackGap);
	}

	/** The height a stack of checkboxes takes, 4px apart. */
	protected static int checkboxStackHeight(List<CheckboxWidget> boxes) {
		int height = 0;
		for (CheckboxWidget box : boxes) height += (height > 0 ? ActionAreaLayout.SEAM : 0) + box.boxHeight();
		return height;
	}

	/** Checkboxes sit on the button rail, so their boxes line up with the left edge of the buttons under them. */
	protected final int checkboxLeft() {
		return card() ? dialogLeft() : panelLeft(ActionAreaLayout.RAIL);
	}

	protected final int checkboxWidth() {
		return card() ? dialogWidth() : panelWidth(ActionAreaLayout.RAIL);
	}

	/** Adds the checkboxes under each other on the rail's left edge. */
	protected final void addCheckboxStack(List<CheckboxWidget> boxes, int top) {
		int y = top;
		for (CheckboxWidget box : boxes) {
			box.moveTo(checkboxLeft(), y);
			this.addRenderableWidget(box);
			y += box.boxHeight() + ActionAreaLayout.SEAM;
		}
	}

	/**
	 * Lays out and adds a dialog body whose last part is server-written notes in their own left-aligned scroll box, the
	 * way Pack history shows them, so lists and code keep their shape. The box is at most as tall as our lines (never
	 * under {@link #NOTES_MIN_LINES}) and scrolls past that, so long notes never grow the dialog and push our lines off
	 * center. On a short screen our lines take the height they need first, but the notes keep 40% of the body room.
	 */
	protected final Dialog addDialogWithNotes(int titleHeight, int width, List<? extends Component> body,
			List<? extends Component> notes, int stackHeight, ActionRow... rows) {
		int bodyHeight = body.size() * LINE_HEIGHT;
		if (notes.isEmpty()) {
			Dialog dialog = layoutDialog(titleHeight, bodyHeight, stackHeight, rows);
			addOwnLines(width, dialog.bodyTop(), dialog.bodyBottom(), body);
			return dialog;
		}
		int notesHeight = Math.min(notes.size() * LINE_HEIGHT, Math.max(bodyHeight, NOTES_MIN_LINES * LINE_HEIGHT));
		Dialog dialog = layoutDialog(titleHeight, bodyHeight + NOTES_GAP + notesHeight, stackHeight, rows);
		int room = Math.max(0, dialog.bodyBottom() - dialog.bodyTop() - NOTES_GAP);
		int notesRoom = Math.max(LINE_HEIGHT, Math.min(notesHeight, Math.max(room - bodyHeight, room * 2 / 5)));
		// Our box ends at its last line, so the notes start exactly one gap under it and take the rest.
		int bodyWindow = Math.min(bodyHeight, Math.max(0, room - notesRoom) / LINE_HEIGHT * LINE_HEIGHT);
		int notesTop = dialog.bodyTop() + bodyWindow + NOTES_GAP;
		addOwnLines(width, dialog.bodyTop(), dialog.bodyTop() + bodyWindow, body);
		int notesBottom = Math.min(dialog.bodyBottom(), notesTop + notesHeight);
		if (card()) {
			addScrollBodyAt(this.width - CARD_SCROLLBAR, width - CARD_SCROLLBAR, notesTop, notesBottom, notes, false)
					.textColumn(dialogLeft(), cardScrollWidth());
		} else {
			addScrollBodyAt(width, notesTop, notesBottom, notes, false);
		}
		return dialog;
	}

	private void addOwnLines(int width, int top, int bottom, List<? extends Component> lines) {
		if (card()) addCardLines(0, top, bottom, lines);
		else addScrollBodyAt(width, top, bottom, lines, true);
	}

	/** Left-aligned card lines, {@code indent} pixels in from both sides. */
	protected final void addCardLines(int indent, int top, int bottom, List<? extends Component> lines) {
		int room = dialogWidth() - 2 * indent;
		addScrollBodyAt(room, top, bottom, lines, false).textColumn(dialogLeft() + indent, room);
	}

	/** The dialog body: centered lines in the dialog column, scrolling only when the window is shorter than the text. */
	protected final TextScrollWidget addDialogBody(Dialog dialog, List<? extends Component> lines) {
		return addScrollBodyAt(dialogWidth(), dialog.bodyTop(), dialog.bodyBottom(), lines, true);
	}

	/** The widest a button row gets; a page with four long labels widens it. */
	protected int actionRail() {
		return card() ? DIALOG_WIDTH : ActionAreaLayout.RAIL;
	}

	private List<AbstractWidget> addActionArea(int anchorY, boolean fromTop, ActionRow... rows) {
		ActionArea area = buildActionArea(anchorY, fromTop, rows);
		List<AbstractWidget> widgets = new ArrayList<>(area.layout().placements().size());
		for (ActionAreaLayout.Placement placement : area.layout().placements()) {
			ActionDefinition definition = area.definitions().get(placement.id());
			AbstractWidget widget = buttonWidget(placement.x(), placement.y(), placement.width(), placement.height(), definition.message, definition.onPress);
			widget.active = definition.enabled;
			definition.widget = widget;
			this.addRenderableWidget(widget);
			widgets.add(widget);
		}
		return widgets;
	}

	private ActionArea buildActionArea(int anchorY, boolean fromTop, ActionRow... rows) {
		List<ActionAreaLayout.Row> geometryRows = new ArrayList<>();
		Map<String, ActionDefinition> definitions = new HashMap<>();
		for (int rowIndex = 0; rowIndex < rows.length; rowIndex++) {
			ActionRow row = rows[rowIndex];
			List<ActionAreaLayout.Action> geometryActions = new ArrayList<>();
			for (int actionIndex = 0; actionIndex < row.actions().size(); actionIndex++) {
				String id = rowIndex + ":" + actionIndex;
				ActionDefinition definition = row.actions().get(actionIndex);
				geometryActions.add(new ActionAreaLayout.Action(id, definition.role));
				definitions.put(id, definition);
			}
			geometryRows.add(new ActionAreaLayout.Row(row.kind(), geometryActions));
		}

		int rail = actionRail();
		int left = card() ? dialogLeft() : panelLeft(rail);
		int width = card() ? dialogWidth() : panelWidth(rail);
		ActionAreaLayout.Layout layout = fromTop
				? ActionAreaLayout.fromTop(left, anchorY, width, rail, ActionAreaLayout.GAP, geometryRows)
				: ActionAreaLayout.fromBottom(left, anchorY + ActionAreaLayout.BUTTON_HEIGHT, width, rail, ActionAreaLayout.GAP, geometryRows);
		return new ActionArea(layout, definitions);
	}

	/** Claims the frame's tooltip at the pointer; works as a static twin too, so list rows outside the screen hierarchy can call it. */
	public static void showComponentTooltip(Component tooltip, int mouseX, int mouseY) {
		VersionedScreen versioned = currentScreen();
		if (versioned != null) versioned.frameTooltip = tooltip;
	}

	public static void setTooltip(AbstractWidget widget, Component tooltip) {
		Objects.requireNonNull(widget, "tooltip widget");
		Objects.requireNonNull(tooltip, "tooltip");
		VersionedScreen versioned = currentScreen();
		if (versioned != null) versioned.widgetTooltips.put(widget, tooltip);
	}

	public static int widgetX(AbstractWidget widget) {
		/*? if >=1.19.4 {*/
		return widget.getX();
		/*?} else {*/
		/*return widget.x;
		*//*?}*/
	}

	public static int widgetY(AbstractWidget widget) {
		/*? if >=1.19.4 {*/
		return widget.getY();
		/*?} else {*/
		/*return widget.y;
		*//*?}*/
	}

	public static void positionWidget(AbstractWidget widget, int x, int y) {
		/*? if >=1.19.4 {*/
		widget.setX(x);
		widget.setY(y);
		/*?} else {*/
		/*widget.x = x;
		widget.y = y;
		*//*?}*/
	}

	/** The screen the game currently shows when it is one of ours. */
	protected static VersionedScreen currentScreen() {
		return ScreenImpl.getScreen() instanceof VersionedScreen versioned ? versioned : null;
	}

	// One tooltip per frame: a row or list hover claims it first, else the first hovered widget with a registered tooltip draws.
	// Vanilla attaches tooltips to widgets and paints them per version; here the screen owns both, so the look cannot fork.
	private Component frameTooltip;
	private final Map<AbstractWidget, Component> widgetTooltips = new LinkedHashMap<>();
	private final List<DropdownWidget> dropdowns = new ArrayList<>();

	@Override
	protected void init() {
		super.init();
		// A screen can come back after a temporary replacement, so init reopens a lifecycle removed() had closed.
		closed = false;
		// Cleared on re-init so replaced widgets cannot answer for their successors.
		widgetTooltips.clear();
		dropdowns.clear();
	}

	@Override
	public void removed() {
		closed = true;
		super.removed();
	}

	private void renderTooltips(VersionedMatrices matrices, int mouseX, int mouseY) {
		// An open menu is modal: the content under it keeps the pointer, so its tooltip must not poke through.
		if (menuOpen()) {
			frameTooltip = null;
			return;
		}
		Component tooltip = frameTooltip;
		frameTooltip = null;
		if (tooltip == null) {
			for (Map.Entry<AbstractWidget, Component> entry : widgetTooltips.entrySet()) {
				if (entry.getKey().isMouseOver(mouseX, mouseY)) {
					tooltip = entry.getValue();
					break;
				}
			}
		}
		if (tooltip != null) VersionedTooltips.draw(this.font, matrices, tooltip, mouseX, mouseY, this.width, this.height);
	}

	/*? if <1.19.3 {*/
	/*public static Button buttonWidget(int x, int y, int width, int height, Component message, Button.OnPress onPress) {
		return new ScrollingButton(x, y, width, height, message, onPress);
	}
	*//*?} else {*/
	public static Button buttonWidget(int x, int y, int width, int height, Component message, Button.OnPress onPress) {
		return Button.builder(message, onPress).pos(x, y).size(width, height).build();
	}
	/*?}*/

	/** One input row shared by every screen: the field on the rail, an optional square help button at its right. */
	protected static final int HELP_BUTTON_SIZE = 20;

	/** The published security docs every in-game link points at; the path stays in step with docs/security.mdx. */
	public static final String SECURITY_DOCS_URL = "https://moddedmc.wiki/en/project/automodpack/latest/docs/security";

	protected final EditBox fieldWidget(int x, int y, int railWidth, Component label, Component helpHint, int maxLength) {
		int helpSize = helpHint == null ? 0 : HELP_BUTTON_SIZE + ActionAreaLayout.SEAM;
		int fieldWidth = Math.max(1, railWidth - helpSize);
		EditBox field = new EditBox(this.font, x, y, fieldWidth, ActionAreaLayout.BUTTON_HEIGHT, label);
		field.setMaxLength(maxLength);
		this.addRenderableWidget(field);
		if (helpHint != null) {
			Button help = buttonWidget(x + fieldWidth + ActionAreaLayout.SEAM, y, HELP_BUTTON_SIZE, HELP_BUTTON_SIZE, VersionedText.literal("?"),
					button -> UriOpener.openUri(SECURITY_DOCS_URL));
			setTooltip(help, helpHint);
			this.addRenderableWidget(help);
		}
		return field;
	}

	/** A page body: left-aligned lines across the page width, scrolling only when they overflow the window. */
	protected final TextScrollWidget addPageBody(int topY, int bottomY, List<? extends Component> lines) {
		return addScrollBodyAt(pageWidth(), topY, bottomY, lines, false);
	}

	/** Left-aligned lines in a column of their own, with room for a scrollbar inside its right edge. */
	protected final TextScrollWidget addColumnBody(int left, int width, int topY, int bottomY, List<? extends Component> lines) {
		int window = Math.max(0, bottomY - topY) / LINE_HEIGHT * LINE_HEIGHT;
		int text = columnTextWidth(width);
		TextScrollWidget body = new TextScrollWidget(this.minecraft, left - COLUMN_SCROLLBAR, text + 2 * COLUMN_SCROLLBAR, this.height, text, topY, topY + window, lines);
		body.textColumn(left, text);
		this.addRenderableWidget(body);
		return body;
	}

	/** How wide text in {@link #addColumnBody} can be. */
	protected static int columnTextWidth(int width) {
		return Math.max(1, width - COLUMN_SCROLLBAR);
	}

	protected static final int COLUMN_SCROLLBAR = 14;

	/** Centered page lines, for a page whose body is a short status rather than text to read. */
	protected final TextScrollWidget addCenteredBody(int topY, int bottomY, List<? extends Component> lines) {
		return addScrollBodyAt(pageWidth(), topY, bottomY, lines, true);
	}

	private TextScrollWidget addScrollBodyAt(int width, int topY, int bottomY, List<? extends Component> lines, boolean center) {
		return addScrollBodyAt(this.width, width, topY, bottomY, lines, center);
	}

	private TextScrollWidget addScrollBodyAt(int windowWidth, int width, int topY, int bottomY, List<? extends Component> lines, boolean center) {
		// The window shrinks to a whole number of rows: a bottom between the line-grid points would cut the last
		// visible row mid-glyph, which reads as overlapping lines once the body overflows and starts scrolling.
		int window = Math.max(0, bottomY - topY);
		bottomY = topY + window / LINE_HEIGHT * LINE_HEIGHT;
		TextScrollWidget body = new TextScrollWidget(this.minecraft, windowWidth, this.height, width, topY, bottomY, lines, center);
		this.addRenderableWidget(body);
		return body;
	}

	protected static MutableComponent blankLine() {
		return VersionedText.literal("");
	}

	/** The vanilla font line height; every dialog line advance goes through this constant, never a raw 9. */
	public static final int LINE_HEIGHT = 9;

	/** Draws centered lines advancing by LINE_HEIGHT and returns the y below the last line. */
	protected final int drawCenteredLines(VersionedMatrices matrices, List<? extends Component> lines, int y) {
		for (Component line : lines) {
			drawCenteredTextWithShadow(matrices, this.font, line, this.width / 2, y, TextColors.WHITE);
			y += LINE_HEIGHT;
		}
		return y;
	}

	/** A gated button's label while its countdown runs, in the longest form that fits; two digits are measured so the form never changes midway. */
	protected static Component countdownLabel(Font font, Component label, int seconds, int buttonWidth) {
		int room = buttonWidth - 4;
		if (font.width(label.copy().append(" (00s)")) <= room) return label.copy().append(" (" + seconds + "s)");
		if (font.width(label.copy().append(" 00s")) <= room) return label.copy().append(" " + seconds + "s");
		return VersionedText.literal(seconds + "s");
	}

	public static List<MutableComponent> wrapParagraph(Font font, String text, int maxWidth, ChatFormatting... styles) {
		return UiText.wrapParagraph(font, text, maxWidth, styles);
	}

	public static String truncateToWidth(Font font, String text, int maxWidth) {
		return UiText.truncateToWidth(font, text, maxWidth);
	}

	public static String truncateStartToWidth(Font font, String text, int maxWidth) {
		return UiText.truncateStartToWidth(font, text, maxWidth);
	}

	/** Styled segments joined by a gray separator; cut to gray plain text when they do not fit {@code maxWidth}. */
	public static MutableComponent joinToWidth(Font font, List<MutableComponent> segments, String separator, int maxWidth) {
		return UiText.joinToWidth(font, segments, separator, maxWidth);
	}

	protected static List<String> wrapToWidth(Font font, String text, int maxWidth) {
		return UiText.wrapToWidth(font, text, maxWidth);
	}

	protected static List<String> wrapToWidth(Font font, String text, int maxWidth, int maxLines) {
		return UiText.wrapToWidth(font, text, maxWidth, maxLines);
	}

	protected final boolean isEnterKey(int keyCode) {
		return keyCode == InputConstants.KEY_RETURN || keyCode == InputConstants.KEY_NUMPADENTER;
	}

	/** One icon button for every version: our texture through the TextureManager, never the pack-resolvable gui atlas. */
	public static VersionedIconButton iconButtonWidget(int x, int y, int buttonWidth, int spriteWidth, Button.OnPress onPress, String spritePath, Component message) {
		return new VersionedIconButton(x, y, buttonWidth, spriteWidth, onPress, spritePath, message);
	}

	protected static final class ActionDefinition {
		private final Component message;
		private final Button.OnPress onPress;
		private final ActionAreaLayout.Role role;
		private final boolean enabled;
		private AbstractWidget widget;

		private ActionDefinition(Component message, Button.OnPress onPress, ActionAreaLayout.Role role, boolean enabled) {
			this.message = message;
			this.onPress = onPress;
			this.role = role;
			this.enabled = enabled;
		}

		/** The widget this action was built into by the last {@code addActionArea} call, so screens never replay row conditionals as indices. */
		public AbstractWidget widget() {
			return widget;
		}
	}

	protected record ActionRow(ActionAreaLayout.RowKind kind, List<ActionDefinition> actions) {}

	private record ActionArea(ActionAreaLayout.Layout layout, Map<String, ActionDefinition> definitions) {}

	/*? if <=1.20 {*/
	/*public static void drawTexture(Identifier textureID, VersionedMatrices matrices, int x, int y, int u, int v, int width, int height, int textureWidth, int textureHeight) {
		ClientTextures.ensureRegistered();
		RenderSystem.setShaderTexture(0, textureID);
		GuiComponent.blit(matrices.getContext(), x, y, u, v, width, height, textureWidth, textureHeight);
	}
	*//*?} else {*/
	public static void drawTexture(Identifier textureID, VersionedMatrices matrices, int x, int y, int u, int v, int width, int height, int textureWidth, int textureHeight) {
		ClientTextures.ensureRegistered();
		/*? if >=1.21.6 {*/
		matrices.getContext().blit(GuiPipeline.TEXTURED, textureID, x, y, u, v, width, height, textureWidth, textureHeight);
		/*?} elif >=1.21.2 {*/
		/*Function<Identifier, RenderType> RenderTypes = RenderType::guiTextured;
		matrices.getContext().blit(RenderTypes, textureID, x, y, u, v, width, height, textureWidth, textureHeight);
		*//*?} else {*/
		/*matrices.getContext().blit(textureID, x, y, u, v, width, height, textureWidth, textureHeight);
		*//*?}*/
	}
	/*?}*/

	// One consistent, non-flashing, non-layout-shifting busy indicator shared by every async screen button.
	protected final void beginBusy() {
		busyPending = true;
		busyShown = false;
		busyStartedAt = System.currentTimeMillis();
	}

	protected final void endBusy() {
		busyPending = false;
		busyShown = false;
	}

	protected final boolean isBusy() {
		return busyPending;
	}

	protected final boolean isBusyVisible() {
		return busyShown;
	}

	/** Advances the deferred busy timer; calls {@code onVisible} once when the indicator crosses 500ms. */
	protected final void tickBusy(Runnable onVisible) {
		if (!busyPending || busyShown || System.currentTimeMillis() - busyStartedAt < BUSY_DEFER_MILLIS) return;
		busyShown = true;
		if (onVisible != null) onVisible.run();
	}

	/** Draws a calm, fixed-position animated busy indicator without shifting any widgets or scroll content. */
	protected final void drawBusyStatus(VersionedMatrices matrices, int y) {
		if (!busyShown) return;
		drawCenteredTextWithShadow(matrices, this.font, busyStatus(), this.width / 2, y, TextColors.WHITE);
	}

	/** The animated busy line, for screens that place it themselves; only meaningful while {@link #isBusyVisible()}. */
	protected final MutableComponent busyStatus() {
		int dots = (int) (((System.currentTimeMillis() - busyStartedAt) / 350L) % 3L) + 1;
		// Frame-rate path: strip the catalog's trailing dots without compiling a regex every frame.
		String base = VersionedText.str("automodpack.packDetails.working");
		int end = base.length();
		while (end > 0 && base.charAt(end - 1) == '.') end--;
		if (end != base.length()) base = base.substring(0, end);
		return VersionedText.literal(base + ".".repeat(dots)).withStyle(ChatFormatting.YELLOW);
	}

	/*? if >= 1.21.9 {*/
	@Override
	public boolean keyPressed(KeyEvent event) {
		return onKeyPress(event.key(), event.keycode(), event.modifiers());
	}

	// Subclasses override this instead of keyPressed, whose signature differs across versions
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		return super.keyPressed(VersionedControl.keyEvent(keyCode, scanCode, modifiers));
	}
	/*?} else {*/
	/*@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		return onKeyPress(keyCode, scanCode, modifiers);
	}

	// Subclasses override this instead of keyPressed, whose signature differs across versions
	public boolean onKeyPress(int keyCode, int scanCode, int modifiers) {
		return super.keyPressed(keyCode, scanCode, modifiers);
	}
	*//*?}*/
}
