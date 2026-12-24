package pl.skidam.automodpack.client.ui.widget;

import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScissor;

/*? if >=1.20 {*/
import net.minecraft.client.gui.ComponentPath;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
/*?}*/
/*? if >= 1.21.9 {*/
import net.minecraft.client.input.MouseButtonEvent;
/*?}*/
/*? if >=26.4 {*/
import net.minecraft.client.gui.narration.NarrationTrigger;
/*?}*/
/*? if >=26.1 {*/
import net.minecraft.client.gui.GuiGraphicsExtractor;
/*?} elif >=1.20 {*/
/*import net.minecraft.client.gui.GuiGraphics;
*//*?} else {*/
/*import com.mojang.blaze3d.vertex.PoseStack;
*//*?}*/

/**
 * The shared list foundation: {@link ListChrome} supplies the one look and window geometry, vanilla's own chrome
 * is stripped, and the scrollbar is anchored right of the rows in absolute coordinates so clicks inside a menu
 * panel cannot land on a phantom scrollbar. Rows occupy the exact [top, bottom] window given, so a list whose
 * content fits never scrolls and never shows one. Entries extend {@link Row}, the only per-version entry fork.
 *
 * <p>It is a container list so a row may own controls (card buttons, folder controls) and keep click, hover and
 * keyboard routing per version. Lists whose rows hold no controls keep plain row-by-row keyboard navigation.
 */
public abstract class UniformList<T extends ContainerObjectSelectionList.Entry<T>> extends ContainerObjectSelectionList<T> {
	private final int contentWidth;
	private final int rowHeight;

	protected UniformList(Minecraft client, int width, int screenHeight, int left, int top, int bottom, int contentWidth, int rowHeight) {
		/*? if <1.20.3 {*/
		/*super(client, width, screenHeight, ListChrome.windowTop(top), bottom, rowHeight);
		this.setLeftPos(left);
		*//*?} else {*/
		super(client, width, ListChrome.listHeight(rowHeight, top, bottom), ListChrome.windowTop(top), rowHeight);
		this.setX(left);
		/*?}*/
		this.contentWidth = Math.max(1, contentWidth);
		this.rowHeight = rowHeight;
		this.centerListVertically = false;
		/*? if <1.21.1 {*/
		/*this.setRenderBackground(false);
		this.setRenderTopAndBottom(false);
		*//*?}*/
		/*? if <1.20.4 {*/
		/*this.setRenderSelection(false);
		*//*?}*/
	}

	/*? if >=1.21.10 {*/
	@Override
	public int maxScrollAmount() {
		return ListChrome.scrollRange(this.contentHeight(), this.height);
	}

	/*?}*/

	/*? if >=1.20 {*/
	/**
	 * Vanilla container lists only route arrow keys into rows that hold child controls, which strands childless
	 * lists: arrows would do nothing. Rows with controls keep that child-first routing; every other list steps
	 * through rows exactly like a plain selection list.
	 */
	@Override
	public ComponentPath nextFocusPath(FocusNavigationEvent event) {
		if (this.rowsHoldControls() || !(event instanceof FocusNavigationEvent.ArrowNavigation arrow) || this.rowCount() == 0) return super.nextFocusPath(event);
		if (this.isFocused()) {
			T entry = this.nextEntry(arrow.direction(), this::takesFocus);
			return entry == null ? null : ComponentPath.path(this, ComponentPath.leaf(entry));
		}
		T entry = this.getSelected();
		if (entry == null) entry = this.nextEntry(event.getVerticalDirectionForInitialFocus(), this::takesFocus);
		return entry == null ? null : ComponentPath.path(this, ComponentPath.leaf(entry));
	}

	/** Container lists drop the selection when focus moves to another widget; a picker keeps its row picked beside the controls it feeds. */
	@Override
	public void setFocused(GuiEventListener focused) {
		T selected = this.getSelected();
		super.setFocused(focused);
		if (focused == null) this.setSelected(selected);
	}

	/*?} else {*/
	/*@Override
	protected void moveSelection(SelectionDirection direction) {
		this.moveSelection(direction, this::takesFocus);
	}

	*//*?}*/

	/** Whether the arrow keys stop at this row; a heading or the rest of a taller row is stepped over. */
	protected boolean takesFocus(T entry) {
		return true;
	}

	/** Whether arrow keys step into the controls inside a row before the list moves to the next row. */
	protected boolean rowsHoldControls() {
		return false;
	}

	/** Does what a click on the selected row does; false when no row is selected. */
	public final boolean pickSelected() {
		return this.getSelected() instanceof Row<?> row && row.onRowPicked();
	}

	/** Binds every row to this list, so the shared entry chrome can find the selection. */
	@Override
	protected int addEntry(T entry) {
		int index = super.addEntry(entry);
		if (entry instanceof Row<?> row) row.owner = this;
		return index;
	}

	/** Scrolls the row into view; lists with hit-test pinned entries sync their rectangles through {@link #pinEntry}. */
	public final void revealRow(int index) {
		T entry = this.children().get(index);
		/*? if >=1.21.9 {*/
		this.scrollToEntry(entry);
		/*?} else {*/
		/*this.ensureVisible(entry);
		*//*?}*/
		pinEntry(entry, index);
	}

	/** Pins every row and its controls to the list's live geometry, so tooling can click rows before they render. */
	public final void syncLayout() {
		List<T> entries = this.children();
		for (int i = 0; i < entries.size(); i++) this.pinEntry(entries.get(i), i);
	}

	/** Pins a row's hit-test rectangle to its live position; only lists the tooling clicks into need this. */
	protected void pinEntry(T entry, int index) {}

	public final int rowCount() {
		return this.children().size();
	}

	/** What tooling sees in one row: its text, whether it accepts clicks and, for checkbox rows, its checked state; null for a row that is part of the one above. */
	public abstract RowView rowView(int index);

	public record RowView(String text, boolean enabled, Boolean checked) {}

	public final int rowLeft() {
		return this.getRowLeft();
	}

	public final int rowTop(int index) {
		return this.getRowTop(index);
	}

	public final int rowWidth() {
		return this.contentWidth;
	}

	public final int rowHeight() {
		return this.rowHeight;
	}

	public final int viewportTop() {
		/*? if <1.20.3 {*/
		/*return this.y0;
		*//*?} else {*/
		return this.getY();
		/*?}*/
	}

	public final int viewportBottom() {
		/*? if <1.20.3 {*/
		/*return this.y1;
		*//*?} else {*/
		return this.getY() + this.getHeight();
		/*?}*/
	}

	/** The list's scroll, so an in-place rebuild can put it back; the vanilla accessor is renamed across versions. */
	public final double preservedScrollAmount() {
		/*? if >=1.21.4 {*/
		return this.scrollAmount();
		/*?} else {*/
		/*return this.getScrollAmount();
		*//*?}*/
	}

	public final void restoreScrollAmount(double amount) {
		this.setScrollAmount(amount);
		this.syncLayout();
	}

	/** Keeps the rows where the list this one replaces had them; a resized window shows its selection instead. */
	public final void keepScrollOf(UniformList<?> previous) {
		if (previous != null && previous.height == this.height) restoreScrollAmount(previous.preservedScrollAmount());
	}

	public int getRowWidth() {
		return this.contentWidth;
	}

	/** Read-only lists (prose, jar lists) override this to false so hovering never lights up static lines. */
	protected boolean interactiveRows() {
		return true;
	}

	/** Every interactive row draws as a card behind its content; lists whose controls paint their own card return false. */
	protected boolean rowChrome() {
		return true;
	}

	/** A menu's rows sit in the menu's own panel, so they only light up under the pointer instead of drawing a card each. */
	protected boolean menuRows() {
		return false;
	}

	/** Prose lists override this to true so text breathes directly on the blurred screen background without a box or bevel bars. */
	protected boolean transparentBackdrop() {
		return false;
	}

	/** Bounded card lists override this to true to draw one panel behind their rows instead of a full-width dark band and bevel bars. */
	protected boolean panelBackdrop() {
		return false;
	}

	private void drawListSurface(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		if (transparentBackdrop()) return;
		if (panelBackdrop()) {
			int pad = 8;
			int px0 = Math.max(x0, this.getRowLeft() - pad);
			int px1 = Math.min(x1, this.getRowLeft() + this.getRowWidth() + pad);
			ListChrome.drawPanel(matrices, px0, y0 - 4, px1, y1 + 4, 0);
		} else {
			ListChrome.drawBackdrop(matrices, x0, y0, x1, y1);
		}
	}

	private void drawListBorders(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		if (!transparentBackdrop() && !panelBackdrop()) ListChrome.drawSeparators(matrices, x0, y0, x1, y1);
	}

	/*? if <1.21.4 {*/
	/*@Override
	protected int getScrollbarPosition() {
		return ListChrome.scrollbarPosition(this.getRowLeft(), this.getRowWidth());
	}
	*//*?}*/

	/*? if <1.19.4 {*/
	/*@Override
	public void render(PoseStack matrices, int mouseX, int mouseY, float delta) {
		VersionedMatrices chrome = new VersionedMatrices();
		drawListSurface(chrome, x0, y0, x1, y1);
		// Separators precede super.render so the scrollbar paints over them, like vanilla's bands before its scrollbar.
		drawListBorders(chrome, x0, y0, x1, y1);
		VersionedScissor.enable(minecraft, x0, y0, x1, y1);
		super.render(matrices, mouseX, mouseY, delta);
		VersionedScissor.disable();
	}
	*//*?} elif <1.20.3 {*/
	/*@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		VersionedMatrices chrome = new VersionedMatrices(graphics);
		drawListSurface(chrome, x0, y0, x1, y1);
		// Separators precede super.render so the scrollbar paints over them, like vanilla's bands before its scrollbar.
		drawListBorders(chrome, x0, y0, x1, y1);
		VersionedScissor.enable(minecraft, x0, y0, x1, y1);
		super.render(graphics, mouseX, mouseY, delta);
		VersionedScissor.disable();
	}
	*//*?}*/

	/*? if >=26.1 {*/
	@Override
	protected void extractListBackground(GuiGraphicsExtractor guiGraphics) {
		drawListSurface(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected void extractListSeparators(GuiGraphicsExtractor guiGraphics) {
		drawListBorders(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}
	/*?} elif >=1.21.1 {*/
	/*@Override
	protected void renderListBackground(GuiGraphics guiGraphics) {
		drawListSurface(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected void renderListSeparators(GuiGraphics guiGraphics) {
		drawListBorders(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}
	*//*?}*/

	/**
	 * One row of any UniformList and the only per-version entry fork: the extract, renderContent and render
	 * callbacks all funnel into {@link #versionedRender} with the row's raw rectangle. Vanilla's content
	 * accessors add 2px padding for taller rows; these rows are their content, and that padding would draw
	 * every row low and let the list scissor cut the last row's descenders.
	 *
	 * <p>Rows are container entries so a row may own controls: clicks and focus route into {@link #children()},
	 * and a plain row answers through {@link #onRowClicked}.
	 */
	public abstract static class Row<E extends Row<E>> extends ContainerObjectSelectionList.Entry<E> {
		/** Bound by addEntry; javac cannot resolve the row/list type cycle through an enclosing instance. */
		UniformList<?> owner;
		/*? if >=26.4 {*/
		@Override
		public void extractContent(GuiGraphicsExtractor guiGraphics, boolean hovered) {
			VersionedMatrices matrices = new VersionedMatrices(guiGraphics);
			this.drawEntryChrome(matrices, this.getX(), this.getY(), this.getWidth(), hovered);
			this.versionedRender(matrices, this.getX(), this.getY(), this.getWidth(), guiGraphics.mouseX(), guiGraphics.mouseY(), hovered, guiGraphics.partialTicks());
		}
		/*?} elif >=26.1 {*/
		/*@Override
		public void extractContent(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			VersionedMatrices matrices = new VersionedMatrices(guiGraphics);
			this.drawEntryChrome(matrices, this.getX(), this.getY(), this.getWidth(), hovered);
			this.versionedRender(matrices, this.getX(), this.getY(), this.getWidth(), mouseX, mouseY, hovered, tickDelta);
		}
		*//*?} elif >= 1.21.9 {*/
		/*@Override
		public void renderContent(GuiGraphics guiGraphics, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			VersionedMatrices matrices = new VersionedMatrices(guiGraphics);
			this.drawEntryChrome(matrices, this.getX(), this.getY(), this.getWidth(), hovered);
			this.versionedRender(matrices, this.getX(), this.getY(), this.getWidth(), mouseX, mouseY, hovered, tickDelta);
		}
		*//*?} else {*/
		/*@Override
		/^? if <1.20 {^/
		/^public void render(PoseStack matrices, int index, int y, int x, int entryWidth, int entryHeight, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			VersionedMatrices versionedMatrices = new VersionedMatrices();
		^//^?} else {^/
		public void render(GuiGraphics guiGraphics, int index, int y, int x, int entryWidth, int entryHeight, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			VersionedMatrices versionedMatrices = new VersionedMatrices(guiGraphics);
		/^?}^/
			this.drawEntryChrome(versionedMatrices, x, y, entryWidth, hovered);
			this.versionedRender(versionedMatrices, x, y, entryWidth, mouseX, mouseY, hovered, tickDelta);
		}
		*//*?}*/

		/**
		 * Handles a click that no child control consumed; {@code primaryButton} is the left mouse button only, so a
		 * row can keep activating on any button or reserve itself for the primary one.
		 */
		protected boolean onRowClicked(boolean primaryButton) {
			return false;
		}

		/** Enter on the selected row; a list whose second click means more than its first answers differently. */
		protected boolean onRowPicked() {
			return onRowClicked(true);
		}

		/** Pins this row's hit-test rectangle; before 1.21.9 vanilla positions entries from the list's scroll instead. */
		protected final void setBounds(int x, int y, int width, int height) {
			/*? if >=1.21.9 {*/
			this.setX(x);
			this.setY(y);
			this.setWidth(width);
			this.setHeight(height);
			/*?}*/
		}

		/*? if >=1.21.9 {*/
		@Override
		public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
			if (super.mouseClicked(event, doubleClick)) return true;
			/*? if >=26.3 {*/
			return onRowClicked(event.button() == 1);
			/*?} else {*/
			/*return onRowClicked(event.button() == 0);
			*//*?}*/
		}
		/*?} else {*/
		/*@Override
		public boolean mouseClicked(double mouseX, double mouseY, int button) {
			if (super.mouseClicked(mouseX, mouseY, button)) return true;
			return onRowClicked(button == 0);
		}
		*//*?}*/

		@Override
		public List<? extends GuiEventListener> children() {
			return List.of();
		}

		private final NarratableEntry rowNarratable = new NarratableEntry() {
			/*? if >=26.4 {*/
			@Override
			public NarratableEntry.NarrationPriority narrationPriority(NarrationTrigger narrationTrigger) {
				return NarratableEntry.NarrationPriority.NONE;
			}
			/*?} else {*/
			/*@Override
			public NarratableEntry.NarrationPriority narrationPriority() {
				return NarratableEntry.NarrationPriority.NONE;
			}
			*//*?}*/

			@Override
			public void updateNarration(NarrationElementOutput output) {
				output.add(NarratedElementType.TITLE, getNarration());
			}
		};

		@Override
		public List<? extends NarratableEntry> narratables() {
			return List.of(rowNarratable);
		}

		public abstract Component getNarration();

		/** Whether the list holds this row as its selection; the one spelling of the predicate the chrome and the rows share. */
		public final boolean isSelected() {
			return owner.getSelected() == this;
		}

		/** Whether a press ticks this row instead of picking it; a ticked list has no picked row to frame. */
		protected boolean ticks() {
			return false;
		}

		/** Whether a menu row shows that a click does something. */
		protected boolean lightsUp() {
			return true;
		}

		/** Draws the shared row card under the row's own content; read-only lists stay completely quiet on hover. */
		private void drawEntryChrome(VersionedMatrices matrices, int x, int y, int width, boolean hovered) {
			if (!owner.rowChrome() || !owner.interactiveRows()) return;
			if (owner.menuRows()) {
				if (hovered && lightsUp()) ListChrome.drawMenuHighlight(matrices, x, y, width, owner.rowHeight());
				return;
			}
			int top = y + ListChrome.CARD_MARGIN;
			int height = ListChrome.cardHeight(owner.rowHeight());
			ListChrome.drawRow(matrices, x, top, width, height, ListChrome.Look.of(true, hovered, isSelected()));
			if (isSelected() && !ticks()) ListChrome.drawSelectionFrame(matrices, x, top, width, height);
		}

		/** Draws the row's content inside its raw rectangle [x, y, x + width, y + rowHeight]; absolute gui pixels. */
		protected abstract void versionedRender(VersionedMatrices matrices, int x, int y, int width, int mouseX, int mouseY, boolean hovered, float tickDelta);
	}
}
