package pl.skidam.automodpack.client.ui.widget;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.TextColors;
import pl.skidam.automodpack.client.ui.versioned.VersionedControl;
import pl.skidam.automodpack.client.ui.versioned.VersionedIconButton;
import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.ActionAreaLayout;

/** Scrolling list of group cards and section headers. */
public final class GroupSelectionList extends UniformList<GroupSelectionList.Entry> {
	private static final int ROW_HEIGHT = 34;
	private static final int CARD_HEIGHT = 32;
	private static final int RADIO_SIZE = 13;
	private static final int ICON_SIZE = 16;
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

	/** Marks a row's primary control so AutoTestBridge does not emit it twice. */
	public interface RowPrimaryControl {}

	private static Component filesLabel() {
		return VersionedText.text("automodpack.selection.groupFiles");
	}

	public static int cardTextWidth(int rowWidth) {
		int cardWidth = Math.max(1, rowWidth);
		return Math.max(1, cardWidth - CARD_TEXT_INSET - FILES_RESERVE - 6);
	}

	public GroupSelectionList(Minecraft client, int width, int height, int contentWidth, int top, int bottom,
			List<Item> items, Consumer<Item> onToggle, Consumer<Item> onInspect, Consumer<Item> onCategoryReset,
			Consumer<Item> onSeen) {
		super(client, width, height, 0, top, bottom, contentWidth, ROW_HEIGHT);
		Consumer<Item> toggle = Objects.requireNonNull(onToggle, "onToggle");
		Consumer<Item> inspect = Objects.requireNonNull(onInspect, "onInspect");
		Consumer<Item> reset = Objects.requireNonNull(onCategoryReset, "onCategoryReset");
		Consumer<Item> seen = Objects.requireNonNull(onSeen, "onSeen");
		for (Item item : Objects.requireNonNull(items, "items")) {
			this.addEntry(new Entry(item, toggle, inspect, reset, seen));
		}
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

	@Override
	public RowView rowView(int index) {
		Item item = this.children().get(index).item();
		StringBuilder text = new StringBuilder(item.title().getString());
		if (item.isNew()) text.append(' ').append(newLabel().getString());
		String badge = item.badge().getString();
		if (!badge.isBlank()) text.append(' ').append(badge);
		String subtitle = item.subtitle().getString();
		if (!subtitle.isBlank()) text.append(" | ").append(subtitle);
		if (item.kind() == Kind.HEADER) {
			return new RowView(
					text.toString(), item.bulk() != null || item.resettable(),
					item.bulk() == null ? null : item.bulk() == CheckboxWidget.State.CHECKED);
		}
		if (item.kind() == Kind.INCLUDED_GROUP) return new RowView(text.toString(), false, null);
		if (item.plain()) return new RowView(text.toString(), true, null);
		return new RowView(text.toString(), item.canToggle(), item.selected());
	}

	@Override
	protected void pinEntry(Entry entry, int index) {
		entry.layoutRow(this.getRowLeft(), this.getRowTop(index), this.getRowWidth());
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
			Objects.requireNonNull(kind, "kind");
			id = id == null ? "" : id;
			categoryId = categoryId == null ? "" : categoryId;
			title = Objects.requireNonNull(title, "title");
			subtitle = subtitle == null ? VersionedText.literal("") : subtitle;
			badge = badge == null ? VersionedText.literal("") : badge;
		}

		public static Item header(String categoryId, Component title, Component subtitle) {
			return header(categoryId, title, subtitle, null, false);
		}

		public static Item header(
				String categoryId,
				Component title,
				Component subtitle,
				CheckboxWidget.State bulk,
				boolean resettable) {
			return new Item(
					Kind.HEADER, categoryId, categoryId, title, subtitle, VersionedText.literal(""), null, false, false,
					0, bulk, resettable, false);
		}

		public static Item checkable(
				String id,
				String categoryId,
				Component title,
				Component subtitle,
				Component badge,
				Component tooltip,
				boolean selected,
				boolean canToggle,
				int accentColor,
				boolean isNew) {
			return new Item(
					Kind.CHECKBOX_GROUP, id, categoryId, title, subtitle, badge, tooltip, selected, canToggle,
					accentColor, null, false, isNew);
		}

		/** The None option names no group, so it is the one radio row without a files control. */
		public static Item radio(
				String id,
				String categoryId,
				Component title,
				Component subtitle,
				Component badge,
				Component tooltip,
				boolean selected,
				boolean canToggle,
				int accentColor,
				boolean isNew) {
			String rowId = id == null ? "" : id;
			return new Item(
					Kind.RADIO_GROUP, rowId, categoryId, title, subtitle, badge, tooltip, selected, canToggle,
					accentColor, null, false, isNew);
		}

		public static Item included(
				String id,
				String categoryId,
				Component title,
				Component subtitle,
				Component badge,
				Component tooltip) {
			return new Item(
					Kind.INCLUDED_GROUP, id, categoryId, title, subtitle, badge, tooltip, true, false, 0, null, false,
					false);
		}

		/** A folder that is no group yet; pressing the card adds it. */
		public static Item folder(String name, Component subtitle) {
			return new Item(
					Kind.NEW_FOLDER, name, "", VersionedText.literal(name), subtitle, null, null, false, true, 0, null,
					false, false);
		}

		/** Whether the card has no checkbox, radio or padlock in front of its text. */
		private boolean plain() {
			return kind == Kind.VIEWED_GROUP || kind == Kind.NEW_FOLDER;
		}

		/** A group with nothing to choose; pressing the card shows its files. */
		public static Item viewed(
				String id,
				String categoryId,
				Component title,
				Component subtitle,
				Component badge,
				Component tooltip) {
			return new Item(
					Kind.VIEWED_GROUP, id, categoryId, title, subtitle, badge, tooltip, false, true, 0, null, false,
					false);
		}
	}

	public enum Kind {
		HEADER, CHECKBOX_GROUP, RADIO_GROUP, INCLUDED_GROUP, VIEWED_GROUP, NEW_FOLDER
	}

	public final class Entry extends Row<Entry> {
		private final Item item;
		private final AbstractWidget primaryControl;
		private final AbstractWidget bulkCheckbox;
		private final AbstractWidget resetButton;
		private final AbstractWidget filesButton;
		private final List<AbstractWidget> children;

		private Entry(Item item, Consumer<Item> onToggle, Consumer<Item> onInspect, Consumer<Item> onCategoryReset,
				Consumer<Item> onSeen) {
			this.item = item;
			int rowWidth = GroupSelectionList.this.getRowWidth();
			if (item.kind() == Kind.HEADER) {
				this.primaryControl = null;
				this.filesButton = null;
				this.bulkCheckbox = item.bulk() == null ? null
						: new BulkCheckbox(item.bulk(), () -> onToggle.accept(item));
				this.resetButton = item.resettable() ? new ResetButton(() -> onCategoryReset.accept(item)) : null;
				List<AbstractWidget> headerControls = new ArrayList<>(2);
				if (bulkCheckbox != null) headerControls.add(bulkCheckbox);
				if (resetButton != null) headerControls.add(resetButton);
				this.children = List.copyOf(headerControls);
				return;
			}

			int cardWidth = Math.max(1, rowWidth);
			GroupCardButton card = new GroupCardButton(
					minecraft.font, 0, 0, cardWidth, CARD_HEIGHT, item, () -> onToggle.accept(item),
					() -> onSeen.accept(item));
			card.active = item.canToggle();
			if (item.tooltip() != null) VersionedScreen.setTooltip(card, item.tooltip());
			this.primaryControl = card;
			this.bulkCheckbox = null;
			this.resetButton = null;
			if (item.kind() != Kind.NEW_FOLDER && !item.id().isEmpty()) {
				Button files = new GroupFilesButton(
						0, 0, FILES_BUTTON_SIZE, FILES_BUTTON_SIZE, filesLabel(), button -> onInspect.accept(item));
				VersionedScreen.setTooltip(files, filesLabel());
				card.nested = files;
				this.filesButton = files;
				this.children = List.of(card, files);
			} else {
				this.filesButton = null;
				this.children = List.of(card);
			}
		}

		public Item item() {
			return item;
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
		public Component getNarration() {
			return item.title();
		}

		@Override
		protected void versionedRender(
				VersionedMatrices matrices,
				int x,
				int y,
				int width,
				int mouseX,
				int mouseY,
				boolean hovered,
				float tickDelta) {
			layoutRow(x, y, width);
			if (item.kind() == Kind.HEADER) renderHeader(matrices, x, y, width);
			for (AbstractWidget widget : children) {
				VersionedControl.renderChild(widget, matrices, mouseX, mouseY, tickDelta);
			}
		}

		private void renderHeader(VersionedMatrices matrices, int x, int y, int width) {
			int textX = x + (bulkCheckbox == null ? 2 : CARD_TEXT_INSET);
			int textRight = x + width - (resetButton == null ? 2 : HEADER_ICON_SIZE + ActionAreaLayout.GAP);
			int maxTextWidth = Math.max(1, textRight - textX);
			boolean hasSubtitle = !item.subtitle().getString().isBlank();
			int titleY = hasSubtitle ? y + 6 : y + ROW_HEIGHT - minecraft.font.lineHeight - 7;
			drawStyled(matrices, minecraft.font, item.title(), textX, titleY, maxTextWidth, TextColors.WHITE);
			if (hasSubtitle) {
				drawStyled(
						matrices, minecraft.font, item.subtitle(), textX, y + 18, maxTextWidth, TextColors.LIGHT_GRAY);
			}
			matrices.fill(x, y + ROW_HEIGHT - 2, x + width, y + ROW_HEIGHT - 1, HEADER_DIVIDER);
		}

		/** Places the row and its controls at the given origin; also used at reveal time so a just-scrolled row is clickable before the next render. */
		private void layoutRow(int x, int y, int width) {
			setBounds(x, y, width, ROW_HEIGHT);
			if (bulkCheckbox != null) {
				VersionedScreen.positionWidget(
						bulkCheckbox, x + CHECKBOX_INSET, y + (ROW_HEIGHT - bulkCheckbox.getHeight()) / 2);
			}
			if (resetButton != null) {
				VersionedScreen.positionWidget(
						resetButton, x + width - resetButton.getWidth(),
						y + (ROW_HEIGHT - resetButton.getHeight()) / 2);
			}
			if (primaryControl != null) VersionedScreen.positionWidget(primaryControl, x, y);
			if (filesButton != null) {
				VersionedScreen.positionWidget(
						filesButton, x + width - ListChrome.INSET - FILES_BUTTON_SIZE, y + ListChrome.INSET);
			}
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

	/** Puts one category back to the pack's defaults. */
	private static final class ResetButton extends ListControlButton {
		private ResetButton(Runnable onPress) {
			super(0, 0, HEADER_ICON_SIZE, HEADER_ICON_SIZE, VersionedText.text("automodpack.selection.resetCategory"),
					button -> onPress.run());
			VersionedScreen.setTooltip(this, getMessage());
		}

		@Override
		protected void drawContent(
				VersionedMatrices matrices,
				int left,
				int top,
				int width,
				int height,
				boolean highlighted) {
			VersionedScreen.drawTexture(
					VersionedIconButton.spriteTexture("reset"), matrices, left + (width - ICON_SIZE) / 2,
					top + (height - ICON_SIZE) / 2, 0, 0, ICON_SIZE, ICON_SIZE, ICON_SIZE, ICON_SIZE);
		}
	}

	/** The card's folder control, nested in the card's right end like every in-row control. */
	private static final class GroupFilesButton extends ListControlButton {
		private GroupFilesButton(int x, int y, int width, int height, Component message, OnPress onPress) {
			super(x, y, width, height, message, onPress);
		}

		@Override
		protected void drawContent(
				VersionedMatrices matrices,
				int left,
				int top,
				int width,
				int height,
				boolean highlighted) {
			VersionedScreen.drawTexture(
					VersionedIconButton.spriteTexture("folder"), matrices, left + (width - ICON_SIZE) / 2,
					top + (height - ICON_SIZE) / 2, 0, 0, ICON_SIZE, ICON_SIZE, ICON_SIZE, ICON_SIZE);
		}
	}

	private static final class GroupCardButton extends VersionedControl implements RowPrimaryControl {
		private final Font font;
		private final Item item;
		/** The folder button nested in this card; its area belongs to it, not to the card. */
		private AbstractWidget nested;
		private final Runnable onSeen;
		private boolean seen;

		private GroupCardButton(Font font, int x, int y, int width, int height, Item item, Runnable onPressAction,
				Runnable onSeen) {
			super(x, y, Math.max(1, width), Math.max(1, height), item.title());
			this.font = font;
			this.item = item;
			this.onSeen = onSeen;
			this.seen = !item.isNew();
			setPressAction(button -> {
				markSeen();
				onPressAction.run();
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
			int height = getHeight();
			boolean hovered = isControlHovered(mouseX, mouseY);
			// The mark stays while the player looks at the card and is gone once they move on.
			boolean looking = hovered || isFocused();
			boolean marked = item.isNew() && (!seen || looking);
			if (looking) markSeen();

			if (item.kind() == Kind.INCLUDED_GROUP) {
				renderReadOnlyCard(matrices, left, top, width, height);
				return;
			}

			ListChrome.drawRow(
					matrices, left, top, width, height, ListChrome.Look.of(this.active, looking, item.selected()));
			if (item.plain()) {
				drawRowText(
						matrices, left, top, width, height, TextColors.WHITE, TextColors.LIGHT_GRAY,
						TextColors.LIGHT_GRAY, false);
				return;
			}
			if (item.accentColor() != 0) matrices.fill(left, top, left + 2, top + height, item.accentColor());

			if (item.kind() == Kind.RADIO_GROUP) {
				drawRadioCircle(
						matrices, left + 6, top + (height - RADIO_SIZE) / 2, item.selected(), this.active, hovered);
			} else {
				CheckboxWidget.drawBox(
						matrices, left + CHECKBOX_INSET, top + (height - CheckboxWidget.BOX_SIZE) / 2,
						item.selected() ? CheckboxWidget.State.CHECKED : CheckboxWidget.State.UNCHECKED);
			}

			drawRowText(
					matrices, left, top, width, height, TextColors.WHITE, TextColors.LIGHT_GRAY, TextColors.LIGHT_GRAY,
					marked);
		}

		/** A locked group: quiet row with a padlock and muted text. */
		private void renderReadOnlyCard(VersionedMatrices matrices, int left, int top, int width, int height) {
			ListChrome.drawReadOnlyRow(matrices, left, top, width, height);
			ListChrome.drawPadlock(
					matrices, left + 8, top + (height - PADLOCK_HEIGHT) / 2, ListChrome.TEXT_MUTED, RADIO_INNER_BG);
			drawRowText(
					matrices, left, top, width, height, ListChrome.TEXT_READONLY_TITLE, ListChrome.TEXT_MUTED,
					ListChrome.TEXT_READONLY_SUBTITLE, false);
		}

		/** Title, badge and subtitle of one card, truncated into the column shared by every row kind. */
		private void drawRowText(
				VersionedMatrices matrices,
				int left,
				int top,
				int width,
				int height,
				int titleColor,
				int badgeColor,
				int subtitleColor,
				boolean marked) {
			int textLeft = left + (item.plain() ? PLAIN_TEXT_INSET : CARD_TEXT_INSET);
			int textRight = left + width - FILES_RESERVE - 6;
			MutableComponent badge = VersionedText.literal("");
			if (marked) badge.append(newLabel()).append("  ");
			badge.append(item.badge());
			int badgeWidth = font.width(badge);
			int titleMaxWidth = Math.max(1, textRight - textLeft - (badgeWidth > 0 ? badgeWidth + 6 : 0));
			String subtitleText = item.subtitle().getString();
			boolean hasSubtitle = !subtitleText.isBlank();
			int titleY = hasSubtitle ? top + 6 : top + (height - font.lineHeight + 1) / 2;
			drawStyled(matrices, font, item.title(), textLeft, titleY, titleMaxWidth, titleColor);
			if (badgeWidth > 0) {
				VersionedScreen.drawTextWithShadow(matrices, font, badge, textRight - badgeWidth, titleY, badgeColor);
			}
			if (hasSubtitle) {
				drawStyled(
						matrices, font, item.subtitle(), textLeft, top + 18, Math.max(1, textRight - textLeft),
						subtitleColor);
			}
		}

		private static void drawRadioCircle(
				VersionedMatrices matrices,
				int x,
				int y,
				boolean selected,
				boolean active,
				boolean hovered) {
			int border;
			if (!active) {
				border = RADIO_BORDER_DISABLED;
			} else if (selected || hovered) {
				border = RADIO_BORDER_ACTIVE;
			} else {
				border = RADIO_BORDER;
			}
			// 13x13 crisp circular outline via row spans
			int[] insets = {4, 2, 1, 1, 0, 0, 0, 0, 0, 1, 1, 2, 4};
			for (int row = 0; row < RADIO_SIZE; row++) {
				int inset = insets[row];
				matrices.fill(x + inset, y + row, x + RADIO_SIZE - inset, y + row + 1, border);
				int innerInset = row == 0 || row == RADIO_SIZE - 1 ? RADIO_SIZE : insets[row] + 1;
				if (innerInset < RADIO_SIZE - innerInset) {
					matrices.fill(x + innerInset, y + row, x + RADIO_SIZE - innerInset, y + row + 1, RADIO_INNER_BG);
				}
			}
			if (selected) {
				int dotColor = active ? RADIO_BORDER_ACTIVE : RADIO_BORDER;
				matrices.fill(x + 4, y + 3, x + 9, y + 10, dotColor);
				matrices.fill(x + 3, y + 4, x + 10, y + 9, dotColor);
			}
		}
	}

	private static void drawStyled(
			VersionedMatrices matrices,
			Font font,
			Component original,
			int x,
			int y,
			int maxWidth,
			int color) {
		VersionedScreen.drawTextWithShadow(
				matrices, font,
				styledCopy(original, VersionedScreen.truncateToWidth(font, original.getString(), maxWidth)), x, y,
				color);
	}

	private static MutableComponent styledCopy(Component original, String truncatedText) {
		MutableComponent copy = VersionedText.literal(truncatedText);
		return original instanceof MutableComponent mutable ? copy.withStyle(mutable.getStyle()) : copy;
	}

}
