package pl.skidam.automodpack.client.ui.widget;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.stream.Stream;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.UiText;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Scrolling list of group cards and section headers. */
public final class GroupSelectionList extends UniformList<GroupSelectionList.Entry> {
	private static final int ROW_HEIGHT = 34;
	private static final int CARD_HEIGHT = 32;
	private static final int RADIO_SIZE = 13;
	private static final int HEADER_ICON_SIZE = 16;
	/** Text column shared by every card, past the checkbox, radio and padlock. */
	private static final int CARD_TEXT_INSET = 26;
	/** Where the text starts on a card that has no checkbox, radio or padlock. */
	private static final int PLAIN_TEXT_INSET = 8;
	private static final int CHECKBOX_INSET = 4;
	private static final int CHECKBOX_HIGHLIGHT = 0x26FFFFFF;
	private static final int PADLOCK_HEIGHT = 10;
	/** The folder button nests inside the card's right end, square at the card's inset height. */
	private static final int FILES_BUTTON_SIZE = ListChrome.insetSize(CARD_HEIGHT);
	/** The card's right end the folder button takes, so every card's text column ends at the same x. */
	private static final int FILES_RESERVE = ListChrome.INSET + FILES_BUTTON_SIZE;
	private static final int HEADER_DIVIDER = 0x30FFFFFF;
	private static final int RADIO_BORDER = 0xFF909090;
	private static final int RADIO_BORDER_ACTIVE = 0xFFFFFFFF;
	private static final int RADIO_BORDER_DISABLED = 0xFF606060;
	private static final int RADIO_INNER_BG = 0xFF141414;
	/** How far each row of the 13x13 circle starts from its box. */
	private static final int[] RADIO_INSETS = {4, 2, 1, 1, 0, 0, 0, 0, 0, 1, 1, 2, 4};

	/** Marks a row's primary control so AutoTestBridge does not emit it twice. */
	public interface RowPrimaryControl {}

	public static int cardTextWidth(int rowWidth) {
		return Math.max(1, Math.max(1, rowWidth) - CARD_TEXT_INSET - FILES_RESERVE - 6);
	}

	public GroupSelectionList(Minecraft client, int width, int height, int contentWidth, int top, int bottom,
			List<Item> items, Consumer<Item> onToggle, Consumer<Item> onInspect, Consumer<Item> onCategoryReset,
			Consumer<Item> onSeen) {
		super(client, width, height, 0, top, bottom, contentWidth, ROW_HEIGHT);
		for (Item item : items) this.addEntry(new Entry(item, onToggle, onInspect, onCategoryReset, onSeen));
		this.syncLayout();
	}

	/** Arrow keys step into the card and folder controls before the list moves to the next row. */
	@Override
	protected boolean rowsHoldControls() {
		return true;
	}

	/** The card buttons paint their own chrome, so the list must not draw a row box behind them. */
	@Override
	protected boolean rowChrome() {
		return false;
	}

	public record Item(
			Kind kind,
			String id,
			String categoryId,
			Component title,
			Component subtitle,
			Component badge,
			Component tooltip,
			boolean selected,
			boolean canToggle,
			int accentColor,
			/** How many of a category's groups are on, for the header's select-all checkbox; null without one. */
			CheckboxWidget.State bulk,
			boolean resettable,
			/** An update brought this group and the player has yet to look at it. */
			boolean isNew) {
		public Item {
			badge = badge == null ? VersionedText.literal("") : badge;
		}

		public static Item header(
				String categoryId,
				Component title,
				Component subtitle,
				CheckboxWidget.State bulk,
				boolean resettable) {
			return new Item(
					Kind.HEADER, categoryId, categoryId, title, subtitle, null, null, false, false, 0, bulk, resettable,
					false);
		}

		/** A card with nothing to tick: a group that is always in, one to look at, or a folder that is no group yet. */
		public static Item card(
				Kind kind,
				String id,
				String categoryId,
				Component title,
				Component subtitle,
				Component badge,
				Component tooltip) {
			boolean included = kind == Kind.INCLUDED_GROUP;
			return new Item(
					kind, id, categoryId, title, subtitle, badge, tooltip, included, !included, 0, null, false, false);
		}

		/** Whether the card has no checkbox, radio or padlock in front of its text. */
		private boolean plain() {
			return kind == Kind.VIEWED_GROUP || kind == Kind.NEW_FOLDER;
		}

		private boolean hasSubtitle() {
			return !subtitle.getString().isBlank();
		}
	}

	/** The None option of a category names no group, so it is the one RADIO_GROUP without an id and a files control. */
	public enum Kind {
		HEADER, CHECKBOX_GROUP, RADIO_GROUP, INCLUDED_GROUP, VIEWED_GROUP, NEW_FOLDER
	}

	public final class Entry extends Row<Entry> {
		private final Item item;
		private final AbstractWidget card;
		private final AbstractWidget bulkCheckbox;
		private final AbstractWidget resetButton;
		private final AbstractWidget filesButton;
		private final List<AbstractWidget> children;

		private Entry(Item item, Consumer<Item> onToggle, Consumer<Item> onInspect, Consumer<Item> onCategoryReset,
				Consumer<Item> onSeen) {
			this.item = item;
			boolean header = item.kind() == Kind.HEADER;
			boolean files = !header && item.kind() != Kind.NEW_FOLDER && !item.id().isEmpty();
			this.bulkCheckbox = item.bulk() == null ? null : new BulkCheckbox(item.bulk(), () -> onToggle.accept(item));
			this.resetButton = !item.resettable() ? null
					: ListControlButton.icon(
							HEADER_ICON_SIZE, "reset", VersionedText.text("automodpack.selection.resetCategory"),
							() -> onCategoryReset.accept(item));
			this.filesButton = !files ? null
					: ListControlButton.icon(
							FILES_BUTTON_SIZE, "folder", VersionedText.text("automodpack.selection.groupFiles"),
							() -> onInspect.accept(item));
			this.card = header ? null
					: new GroupCardButton(
							minecraft.font, GroupSelectionList.this.getRowWidth(), item, filesButton,
							() -> onToggle.accept(item), () -> onSeen.accept(item));
			this.children = Stream.of(bulkCheckbox, resetButton, card, filesButton).filter(Objects::nonNull).toList();
		}

		@Override
		public List<? extends GuiEventListener> children() {
			return children;
		}

		@Override
		public List<? extends NarratableEntry> narratables() {
			return children;
		}

		@Override
		protected RowView view() {
			StringBuilder text = new StringBuilder(item.title().getString());
			if (item.isNew()) text.append(' ').append(newLabel().getString());
			String badge = item.badge().getString();
			if (!badge.isBlank()) text.append(' ').append(badge);
			if (item.hasSubtitle()) text.append(" | ").append(item.subtitle().getString());
			if (item.kind() == Kind.HEADER) {
				Boolean checked = item.bulk() == null ? null : item.bulk() == CheckboxWidget.State.CHECKED;
				return new RowView(text.toString(), item.bulk() != null || item.resettable(), checked);
			}
			boolean ticks = item.kind() == Kind.CHECKBOX_GROUP || item.kind() == Kind.RADIO_GROUP;
			return new RowView(text.toString(), item.canToggle(), ticks ? item.selected() : null);
		}

		@Override
		protected void versionedRender(VersionedMatrices matrices, Slot at) {
			place(at.x(), at.y(), at.width());
			if (item.kind() == Kind.HEADER) renderHeader(matrices, at.x(), at.y(), at.width());
			for (AbstractWidget widget : children) {
				VersionedControl.renderChild(widget, matrices, at.mouseX(), at.mouseY(), at.delta());
			}
		}

		private void renderHeader(VersionedMatrices matrices, int x, int y, int width) {
			Font font = minecraft.font;
			int textX = x + (bulkCheckbox == null ? 2 : CARD_TEXT_INSET);
			int textRight = x + width - (resetButton == null ? 2 : HEADER_ICON_SIZE + ActionAreaLayout.GAP);
			int room = Math.max(1, textRight - textX);
			int titleY = item.hasSubtitle() ? y + 6 : y + ROW_HEIGHT - font.lineHeight - 7;
			matrices.text(UiText.cut(font, item.title(), room), textX, titleY);
			matrices.text(UiText.cut(font, item.subtitle(), room), textX, y + 18, TextColors.LIGHT_GRAY);
			matrices.fill(x, y + ROW_HEIGHT - 2, x + width, y + ROW_HEIGHT - 1, HEADER_DIVIDER);
		}

		@Override
		protected void place(int x, int y, int width) {
			super.place(x, y, width);
			if (card != null) VersionedScreen.positionWidget(card, x, y);
			if (filesButton != null) {
				VersionedScreen.positionWidget(
						filesButton, x + width - ListChrome.INSET - FILES_BUTTON_SIZE, y + ListChrome.INSET);
			}
			if (bulkCheckbox != null) placeCentered(bulkCheckbox, x + CHECKBOX_INSET, y);
			if (resetButton != null) placeCentered(resetButton, x + width - HEADER_ICON_SIZE, y);
		}

		private void placeCentered(AbstractWidget control, int x, int y) {
			VersionedScreen.positionWidget(control, x, y + (ROW_HEIGHT - control.getHeight()) / 2);
		}
	}

	private static MutableComponent newLabel() {
		return VersionedText.text("automodpack.selection.new").withStyle(ChatFormatting.YELLOW);
	}

	/** The category's select-all box, in the same column as its groups' boxes; pressing a part-ticked one ticks them all. */
	private static final class BulkCheckbox extends VersionedControl {
		private final CheckboxWidget.State state;

		private BulkCheckbox(CheckboxWidget.State state, Runnable onPress) {
			super(0, 0, CheckboxWidget.BOX_SIZE, CheckboxWidget.BOX_SIZE,
					VersionedText.text(
							state == CheckboxWidget.State.CHECKED ? "automodpack.selection.clearCategory"
									: "automodpack.selection.selectAll"));
			this.state = state;
			setPressAction(button -> onPress.run());
			VersionedScreen.setTooltip(this, getMessage());
		}

		@Override
		protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
			CheckboxWidget.drawBox(matrices, controlX(), controlY(), state);
			if (isControlHighlighted(mouseX, mouseY)) {
				matrices.fill(
						controlX(), controlY(), controlX() + getWidth(), controlY() + getHeight(), CHECKBOX_HIGHLIGHT);
			}
		}
	}

	private static final class GroupCardButton extends VersionedControl implements RowPrimaryControl {
		private final Font font;
		private final Item item;
		/** The folder button nested in this card, or null; its area belongs to it, not to the card. */
		private final AbstractWidget nested;
		private final Runnable onSeen;
		private boolean seen;

		private GroupCardButton(Font font, int width, Item item, AbstractWidget nested, Runnable onPress,
				Runnable onSeen) {
			super(0, 0, Math.max(1, width), CARD_HEIGHT, item.title());
			this.font = font;
			this.item = item;
			this.nested = nested;
			this.onSeen = onSeen;
			this.seen = !item.isNew();
			this.active = item.canToggle();
			if (item.tooltip() != null) VersionedScreen.setTooltip(this, item.tooltip());
			setPressAction(button -> {
				markSeen();
				onPress.run();
			});
		}

		private void markSeen() {
			if (seen) return;
			seen = true;
			onSeen.run();
		}

		@Override
		protected void narrate(NarrationElementOutput output) {
			output.add(NarratedElementType.TITLE, getMessage());
		}

		@Override
		protected boolean ownsPoint(double mouseX, double mouseY) {
			return nested == null || !nested.isMouseOver(mouseX, mouseY);
		}

		@Override
		protected void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
			int left = controlX();
			int top = controlY();
			int width = getWidth();
			boolean hovered = isControlHovered(mouseX, mouseY);
			// The mark stays while the player looks at the card and is gone once they move on.
			boolean looking = hovered || isFocused();
			boolean marked = item.isNew() && (!seen || looking);
			if (looking) markSeen();

			boolean locked = item.kind() == Kind.INCLUDED_GROUP;
			if (locked) {
				ListChrome.drawReadOnlyRow(matrices, left, top, width, CARD_HEIGHT);
				ListChrome.drawPadlock(
						matrices, left + 8, top + (CARD_HEIGHT - PADLOCK_HEIGHT) / 2, ListChrome.TEXT_MUTED,
						RADIO_INNER_BG);
			} else {
				ListChrome.drawRow(
						matrices, left, top, width, CARD_HEIGHT,
						ListChrome.Look.of(this.active, looking, item.selected()));
			}
			if (item.accentColor() != 0) matrices.fill(left, top, left + 2, top + CARD_HEIGHT, item.accentColor());
			if (item.kind() == Kind.RADIO_GROUP) {
				drawRadioCircle(matrices, left + 6, top + (CARD_HEIGHT - RADIO_SIZE) / 2, hovered);
			} else if (item.kind() == Kind.CHECKBOX_GROUP) {
				CheckboxWidget.drawBox(
						matrices, left + CHECKBOX_INSET, top + (CARD_HEIGHT - CheckboxWidget.BOX_SIZE) / 2,
						item.selected() ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED);
			}
			drawWords(matrices, left, top, marked, locked);
		}

		/** Title, badge and subtitle of one card, truncated into the column shared by every row kind. */
		private void drawWords(VersionedMatrices matrices, int left, int top, boolean marked, boolean locked) {
			int textLeft = left + (item.plain() ? PLAIN_TEXT_INSET : CARD_TEXT_INSET);
			int textRight = left + getWidth() - FILES_RESERVE - 6;
			MutableComponent badge = VersionedText.literal("");
			if (marked) badge.append(newLabel()).append("  ");
			badge.append(item.badge());
			int badgeWidth = font.width(badge);
			int titleRoom = Math.max(1, textRight - textLeft - (badgeWidth > 0 ? badgeWidth + 6 : 0));
			int titleY = item.hasSubtitle() ? top + 6 : top + (CARD_HEIGHT - font.lineHeight + 1) / 2;
			matrices.text(
					UiText.cut(font, item.title(), titleRoom), textLeft, titleY,
					locked ? ListChrome.TEXT_READONLY_TITLE : TextColors.WHITE);
			matrices.text(
					badge, textRight - badgeWidth, titleY, locked ? ListChrome.TEXT_MUTED : TextColors.LIGHT_GRAY);
			matrices.text(
					UiText.cut(font, item.subtitle(), Math.max(1, textRight - textLeft)), textLeft, top + 18,
					locked ? ListChrome.TEXT_READONLY_SUBTITLE : TextColors.LIGHT_GRAY);
		}

		private void drawRadioCircle(VersionedMatrices matrices, int x, int y, boolean hovered) {
			int border = item.selected() || hovered ? RADIO_BORDER_ACTIVE : RADIO_BORDER;
			if (!this.active) border = RADIO_BORDER_DISABLED;
			for (int row = 0; row < RADIO_SIZE; row++) {
				int inset = RADIO_INSETS[row];
				matrices.fill(x + inset, y + row, x + RADIO_SIZE - inset, y + row + 1, border);
				if (row == 0 || row == RADIO_SIZE - 1) continue;
				matrices.fill(x + inset + 1, y + row, x + RADIO_SIZE - inset - 1, y + row + 1, RADIO_INNER_BG);
			}
			if (item.selected()) {
				int dotColor = this.active ? RADIO_BORDER_ACTIVE : RADIO_BORDER;
				matrices.fill(x + 4, y + 3, x + 9, y + 10, dotColor);
				matrices.fill(x + 3, y + 4, x + 10, y + 9, dotColor);
			}
		}
	}
}
