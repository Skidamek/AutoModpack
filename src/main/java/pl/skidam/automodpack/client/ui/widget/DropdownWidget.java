package pl.skidam.automodpack.client.ui.widget;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedPanels;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;

/**
 * The one dropdown on every version: a vanilla button that opens a menu panel under it. The menu is not a screen
 * child; the screen forwards clicks, scrolling and the test bridge to it and renders it in the overlay pass.
 */
public final class DropdownWidget extends VersionedControl {
	/** Row height of the menu panel; the panel spans exactly the button's width, like a vanilla menu. */
	public static final int MENU_ROW_HEIGHT = 14;
	/** The menu opens this far below the button. */
	private static final int MENU_GAP = 2;
	/** The sprite rect is the row rect plus this on every side: nine pixels of soft sprite edge plus three of padding. */
	private static final int SPRITE_MARGIN = 12;

	private final Font font;
	private final Minecraft minecraft;
	private List<Component> options = List.of();
	private int selected;
	private int bottomLimit;
	private IntConsumer onPick = index -> {};
	private RowListWidget menu;
	private int panelTop;
	private int panelBottom;

	public DropdownWidget(Minecraft minecraft, Font font, int x, int y, int width, int height, Component message) {
		super(x, y, width, height, message);
		this.minecraft = minecraft;
		this.font = font;
		setPressAction(button -> toggleMenu());
	}

	/** The options the menu lists when opened, which one is highlighted, and what a pick does; re-set whenever they change. */
	public void setOptions(List<Component> options, int selected, int bottomLimit, IntConsumer onPick) {
		this.options = List.copyOf(options);
		this.selected = selected;
		this.bottomLimit = bottomLimit;
		this.onPick = onPick;
	}

	public boolean isMenuOpen() {
		return menu != null;
	}

	public void closeMenu() {
		menu = null;
	}

	/** The open menu panel, for the frame's overlay pass and the test bridge; null while closed. */
	public RowListWidget menu() {
		return menu;
	}

	private void toggleMenu() {
		if (menu != null) {
			closeMenu();
			return;
		}
		if (options.isEmpty()) return;
		List<RowListWidget.Row> rows = new ArrayList<>(options.size());
		for (int index = 0; index < options.size(); index++) {
			rows.add(
					new RowListWidget.Row(
							List.of(
									VersionedText
											.literal(
													VersionedScreen.truncateToWidth(
															font, options.get(index).getString(),
															Math.max(1, getWidth() - 12)))
											.withStyle(
													index == selected ? ChatFormatting.YELLOW
															: ChatFormatting.WHITE))));
		}
		int top = VersionedScreen.widgetY(this) + getHeight() + MENU_GAP;
		// The caller's limit is the taste - which rail to stop above; the screen edge is the hard bound the widget
		// enforces itself, keeping the panel sprite's soft margin on-screen. One row is the floor either way.
		int bottom = Math.min(bottomLimit, minecraft.getWindow().getGuiScaledHeight() - SPRITE_MARGIN);
		int visibleRows = Math.max(1, Math.min(options.size(), (bottom - top) / MENU_ROW_HEIGHT));
		menu = new RowListWidget(
				minecraft, getWidth(), minecraft.getWindow().getGuiScaledHeight(), getWidth(),
				VersionedScreen.widgetX(this), top, top + visibleRows * MENU_ROW_HEIGHT, MENU_ROW_HEIGHT, rows,
				index -> {
					closeMenu();
					onPick.accept(index);
				}) {
			@Override
			protected boolean menuRows() {
				return true;
			}
		};
		panelTop = top;
		panelBottom = top + visibleRows * MENU_ROW_HEIGHT;
	}

	/**
	 * The screen routes clicks here before the widgets: a click on the open menu picks through to the list, a click on
	 * the button itself falls through to its own toggle, and a click anywhere else closes the menu and lets the click go on.
	 */
	public boolean consumeMenuClick(double mouseX, double mouseY, int button) {
		if (menu == null) return false;
		if (menu.isMouseOver(mouseX, mouseY)) {
			clickChild(menu, mouseX, mouseY, button);
			return true;
		}
		if (isMouseOver(mouseX, mouseY)) return false;
		closeMenu();
		return false;
	}

	/** Routes the pointer wheel to the open menu while the pointer is over it. */
	public boolean consumeMenuScroll(double mouseX, double mouseY, double amount) {
		if (menu == null || !menu.isMouseOver(mouseX, mouseY)) return false;
		scrollChild(menu, mouseX, mouseY, amount);
		return true;
	}

	/** Renders the open menu panel; the screen calls this in its overlay pass, above content and widgets. */
	public void renderMenu(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		if (menu == null) return;
		VersionedPanels.beginOverlay(matrices);
		drawPanel(matrices);
		renderChild(menu, matrices, mouseX, mouseY, delta);
		VersionedPanels.endOverlay(matrices);
	}

	/** The same vanilla 26.1 tooltip panel the tooltips use, drawn around the menu rows. */
	private void drawPanel(VersionedMatrices matrices) {
		VersionedPanels.drawTooltipPanel(
				matrices, VersionedScreen.widgetX(this) - SPRITE_MARGIN, panelTop - SPRITE_MARGIN,
				getWidth() + 2 * SPRITE_MARGIN, (panelBottom - panelTop) + 2 * SPRITE_MARGIN);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = controlX();
		int top = controlY();
		int width = getWidth();
		int height = getHeight();
		boolean hovered = isControlHovered(mouseX, mouseY);
		ListChrome.drawRow(
				matrices, left, top, width, height,
				ListChrome.Look.of(this.active, hovered || isFocused(), menu != null));
		String chevron = menu != null ? "▴" : "▾";
		int chevronWidth = font.width(chevron);
		int textRight = left + width - 6 - chevronWidth - 4;
		int maxLabelWidth = Math.max(1, textRight - (left + 6));
		String label = VersionedScreen.truncateToWidth(font, getMessage().getString(), maxLabelWidth);
		int textY = top + (height - font.lineHeight + 1) / 2;
		int labelColor = this.active ? TextColors.WHITE : ListChrome.TEXT_MUTED;
		VersionedScreen.drawTextWithShadow(matrices, font, VersionedText.literal(label), left + 6, textY, labelColor);
		VersionedScreen.drawTextWithShadow(
				matrices, font, VersionedText.literal(chevron), left + width - 6 - chevronWidth, textY,
				this.active ? TextColors.LIGHT_GRAY : ListChrome.TEXT_MUTED);
	}
}
