package pl.skidam.automodpack.client.ui.widget;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.ObjectSelectionList;

import pl.skidam.automodpack.client.ui.versioned.VersionedMatrices;
import pl.skidam.automodpack.client.ui.versioned.VersionedScissor;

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
 */
public abstract class UniformList<T extends ObjectSelectionList.Entry<T>> extends ObjectSelectionList<T> {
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

	/** Pins a row's hit-test rectangle to its live position; only lists the tooling clicks into need this. */
	protected void pinEntry(T entry, int index) {}

	public final int rowCount() {
		return this.children().size();
	}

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

	public int getRowWidth() {
		return this.contentWidth;
	}

	/** Read-only lists (prose, jar lists) override this to false so hovering never lights up static lines. */
	protected boolean interactiveRows() {
		return true;
	}

	/** Card-styled lists draw a bordered box around every row; dense tree/file lists override this to false. */
	protected boolean cardRows() {
		return rowHeight >= 20;
	}

	/** Prose lists override this to true so text breathes directly on the blurred screen background without a box or bevel bars. */
	protected boolean transparentBackdrop() {
		return false;
	}

	/** Bounded card lists override this to true to draw a clean framed panel around their rows instead of a full-width dark band and bevel bars. */
	protected boolean framedCard() {
		return false;
	}

	/** Optional 2px left accent color for {@link #framedCard()} panels (0 for none). */
	protected int panelAccentColor() {
		return 0;
	}

	private void drawListSurface(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		if (transparentBackdrop()) return;
		if (framedCard()) {
			int pad = 8;
			int px0 = Math.max(x0, this.getRowLeft() - pad);
			int px1 = Math.min(x1, this.getRowLeft() + this.getRowWidth() + pad);
			ListChrome.drawPanel(matrices, px0, y0 - 4, px1, y1 + 4, panelAccentColor());
		} else {
			ListChrome.drawBackdrop(matrices, x0, y0, x1, y1);
		}
	}

	private void drawListBorders(VersionedMatrices matrices, int x0, int y0, int x1, int y1) {
		if (!transparentBackdrop() && !framedCard()) ListChrome.drawSeparators(matrices, x0, y0, x1, y1);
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

	@Override
	protected boolean entriesCanBeSelected() {
		return false;
	}
	/*?} elif >=1.21.10 {*/
	/*@Override
	protected void renderListBackground(GuiGraphics guiGraphics) {
		drawListSurface(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected void renderListSeparators(GuiGraphics guiGraphics) {
		drawListBorders(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected boolean entriesCanBeSelected() {
		return false;
	}
	*//*?} elif >=1.21.1 {*/
	/*@Override
	protected void renderListBackground(GuiGraphics guiGraphics) {
		drawListSurface(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected void renderListSeparators(GuiGraphics guiGraphics) {
		drawListBorders(new VersionedMatrices(guiGraphics), this.getX(), this.getY(), this.getRight(), this.getBottom());
	}

	@Override
	protected void renderSelection(GuiGraphics guiGraphics, int y, int entryWidth, int entryHeight, int outlineColor, int innerColor) {}
	*//*?} elif >=1.20.4 {*/
	/*@Override
	protected void renderSelection(GuiGraphics guiGraphics, int y, int entryWidth, int entryHeight, int outlineColor, int innerColor) {}
	*//*?}*/

	/**
	 * One row of any UniformList and the only per-version entry fork: the extract, renderContent and render
	 * callbacks all funnel into {@link #versionedRender} with the row's raw rectangle. Vanilla's content
	 * accessors add 2px padding for taller rows; these rows are their content, and that padding would draw
	 * every row low and let the list scissor cut the last row's descenders.
	 */
	public abstract static class Row<E extends Row<E>> extends ObjectSelectionList.Entry<E> {
		/** Bound by addEntry; javac cannot resolve the row/list type cycle through an enclosing instance. */
		UniformList<?> owner;
		/*? if >=26.1 {*/
		@Override
		public void extractContent(GuiGraphicsExtractor guiGraphics, int mouseX, int mouseY, boolean hovered, float tickDelta) {
			VersionedMatrices matrices = new VersionedMatrices(guiGraphics);
			this.drawEntryChrome(matrices, this.getX(), this.getY(), this.getWidth(), hovered);
			this.versionedRender(matrices, this.getX(), this.getY(), this.getWidth(), mouseX, mouseY, hovered, tickDelta);
		}
		/*?} elif >= 1.21.9 {*/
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

		/** Whether the list holds this row as its selection; the one spelling of the predicate the chrome and the rows share. */
		public final boolean isSelected() {
			return owner.getSelected() == this;
		}

		/** Draws the shared row chrome under the row's own content; read-only lists stay completely quiet on hover. */
		private void drawEntryChrome(VersionedMatrices matrices, int x, int y, int width, boolean hovered) {
			if (!owner.interactiveRows()) return;
			int height = owner.rowHeight();
			if (owner.cardRows()) ListChrome.drawRow(matrices, x, y + 1, width, height - 2, isSelected(), hovered, true);
			else if (isSelected()) ListChrome.drawSelection(matrices, x, y, width, height, owner.isFocused());
			else if (hovered) ListChrome.drawHover(matrices, x, y, width, height);
		}

		/** Draws the row's content inside its raw rectangle [x, y, x + width, y + rowHeight]; absolute gui pixels. */
		protected abstract void versionedRender(VersionedMatrices matrices, int x, int y, int width, int mouseX, int mouseY, boolean hovered, float tickDelta);
	}
}
