package pl.skidam.automodpack.client.ui.widget;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.UiText;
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
	private List<Section> sections = List.of();
	private int bottomLimit;
	private int menuWidth;
	private RowListWidget menu;
	private int panelTop;
	private int panelBottom;

	public DropdownWidget(Minecraft minecraft, Font font, int x, int y, int width, int height, Component message) {
		super(x, y, width, height, message);
		this.minecraft = minecraft;
		this.font = font;
		setPressAction(button -> toggleMenu());
	}

	/** One question the menu asks: its heading or null, the answers, which one is highlighted, and what a pick does. */
	public record Section(Component heading, List<Component> options, int selected, IntConsumer onPick) {
		public Section {
			options = List.copyOf(options);
		}
	}

	/** The options the menu lists when opened, which one is highlighted, and what a pick does; re-set whenever they change. */
	public void setOptions(List<Component> options, int selected, int bottomLimit, IntConsumer onPick) {
		setSections(List.of(new Section(null, options, selected, onPick)), getWidth(), bottomLimit);
	}

	/** The same for several questions in one menu, {@code menuWidth} wide and ending at the button's right edge. */
	public void setSections(List<Section> sections, int menuWidth, int bottomLimit) {
		this.sections = List.copyOf(sections);
		this.menuWidth = menuWidth;
		this.bottomLimit = bottomLimit;
	}

	private int menuLeft() {
		return VersionedScreen.widgetX(this) + getWidth() - menuWidth;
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
		List<RowListWidget.Row> rows = new ArrayList<>();
		List<Runnable> picks = new ArrayList<>();
		for (Section section : sections) {
			boolean headed = section.heading() != null;
			if (headed) {
				rows.add(menuRow(section.heading().getString(), ChatFormatting.GRAY));
				picks.add(null);
			}
			for (int index = 0; index < section.options().size(); index++) {
				int option = index;
				rows.add(
						menuRow(
								(headed ? "  " : "") + section.options().get(index).getString(),
								index == section.selected() ? ChatFormatting.YELLOW : ChatFormatting.WHITE));
				picks.add(() -> section.onPick().accept(option));
			}
		}
		if (rows.isEmpty()) return;
		int top = VersionedScreen.widgetY(this) + getHeight() + MENU_GAP;
		// The caller's limit is the taste - which rail to stop above; the screen edge is the hard bound the widget
		// enforces itself, keeping the panel sprite's soft margin on-screen. One row is the floor either way.
		int bottom = Math.min(bottomLimit, minecraft.getWindow().getGuiScaledHeight() - SPRITE_MARGIN);
		int visibleRows = Math.max(1, Math.min(rows.size(), (bottom - top) / MENU_ROW_HEIGHT));
		menu = new RowListWidget(
				minecraft, menuWidth, minecraft.getWindow().getGuiScaledHeight(), menuWidth, menuLeft(), top,
				top + visibleRows * MENU_ROW_HEIGHT, MENU_ROW_HEIGHT, rows, index -> {
					Runnable pick = picks.get(index);
					if (pick == null) return;
					closeMenu();
					pick.run();
				}) {
			@Override
			protected boolean pickable(int index) {
				return picks.get(index) != null;
			}

			@Override
			protected boolean menuRows() {
				return true;
			}
		};
		panelTop = top;
		panelBottom = top + visibleRows * MENU_ROW_HEIGHT;
	}

	private RowListWidget.Row menuRow(String text, ChatFormatting color) {
		String shown = UiText.truncateToWidth(font, text, Math.max(1, menuWidth - 12));
		return new RowListWidget.Row(List.of(VersionedText.literal(shown).withStyle(color)));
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
				matrices, menuLeft() - SPRITE_MARGIN, panelTop - SPRITE_MARGIN, menuWidth + 2 * SPRITE_MARGIN,
				(panelBottom - panelTop) + 2 * SPRITE_MARGIN);
	}

	@Override
	protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		int left = controlX();
		int top = controlY();
		int width = getWidth();
		int height = getHeight();
		boolean hovered = isControlHovered(mouseX, mouseY);
		ListChrome.drawControl(
				matrices, left, top, width, height,
				ListChrome.Look.of(this.active, hovered || isFocused(), menu != null));
		int arrowLeft = left + width - 6 - ListChrome.ARROW_SIZE;
		int textRight = arrowLeft - 4;
		int maxLabelWidth = Math.max(1, textRight - (left + 6));
		String label = UiText.truncateToWidth(font, getMessage().getString(), maxLabelWidth);
		int textY = top + (height - font.lineHeight + 1) / 2;
		int labelColor = this.active ? TextColors.WHITE : ListChrome.TEXT_MUTED;
		matrices.text(VersionedText.literal(label), left + 6, textY, labelColor);
		ListChrome.drawArrow(
				matrices, menu != null ? ListChrome.Arrow.UP : ListChrome.Arrow.DOWN, arrowLeft, textY + 1,
				this.active ? TextColors.LIGHT_GRAY : ListChrome.TEXT_MUTED);
	}
}
