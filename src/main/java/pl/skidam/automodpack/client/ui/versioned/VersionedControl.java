package pl.skidam.automodpack.client.ui.versioned;

import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;

/*? if <1.19.4 {*/
/*import net.minecraft.client.gui.components.Widget;
*//*?} else {*/
import net.minecraft.client.gui.components.Renderable;
/*?}*/
/*? if >= 1.21.9 {*/
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
/*?}*/
/*? if >=26.1 {*/
import net.minecraft.client.gui.GuiGraphicsExtractor;
/*?} elif >=1.20 {*/
/*import net.minecraft.client.gui.GuiGraphics;
*//*?} else {*/
/*import com.mojang.blaze3d.vertex.PoseStack;
*//*?}*/

/**
 * The one control base from 1.18.2 to 26.4. It owns every vanilla widget hook whose name, signature or accessor
 * moved between versions, so a control only answers three questions: how it draws, what a press does, and what a
 * screen reader hears. No control outside this file spells a version branch for those hooks.
 */
public abstract class VersionedControl extends Button {
	private final PressRelay pressRelay;

	protected VersionedControl(int x, int y, int width, int height, Component message) {
		this(x, y, width, height, message, new PressRelay());
	}

	private VersionedControl(int x, int y, int width, int height, Component message, PressRelay relay) {
		/*? if <1.19.3 {*/
		/*super(x, y, width, height, message, relay);
		*//*?} else {*/
		super(x, y, width, height, message, relay, DEFAULT_NARRATION);
		/*?}*/
		this.pressRelay = relay;
	}

	/** Draws the control's own look; every vanilla render hook funnels here. */
	protected abstract void renderControl(VersionedMatrices matrices, int mouseX, int mouseY, float delta);

	/** Sets what a click, Enter or Space does; called after construction so a subclass can hand in its own action. */
	protected final void setPressAction(OnPress action) {
		this.pressRelay.delegate = action;
	}

	/** The control's left edge, spelled the same on the versions that moved the public field behind an accessor. */
	protected final int controlX() {
		return VersionedScreen.widgetX(this);
	}

	/** The control's top edge, spelled the same on the versions that moved the public field behind an accessor. */
	protected final int controlY() {
		return VersionedScreen.widgetY(this);
	}

	/** True while the pointer is inside the control's box, measured against the position the frame will draw at. */
	protected final boolean isControlHovered(int mouseX, int mouseY) {
		return mouseX >= controlX() && mouseX < controlX() + getWidth() && mouseY >= controlY() && mouseY < controlY() + getHeight() && ownsPoint(mouseX, mouseY);
	}

	/** The hover or focus highlight every neutral-glass control shares; an inactive control never lights up. */
	protected final boolean isControlHighlighted(int mouseX, int mouseY) {
		return this.active && (isControlHovered(mouseX, mouseY) || isFocused());
	}

	/** Whether a point inside the box belongs to this control; a card that hosts a nested control gives that area up, so hover, clicks and tooltips go to the nested one. */
	protected boolean ownsPoint(double mouseX, double mouseY) {
		return true;
	}

	@Override
	public boolean isMouseOver(double mouseX, double mouseY) {
		return super.isMouseOver(mouseX, mouseY) && ownsPoint(mouseX, mouseY);
	}

	/** Up to 1.21.1 a click hit-tests through {@code clicked}; later versions go through {@link #isMouseOver}. */
	/*? if <1.21.4 {*/
	/*@Override
	protected boolean clicked(double mouseX, double mouseY) {
		return super.clicked(mouseX, mouseY) && ownsPoint(mouseX, mouseY);
	}
	*//*?}*/

	/** The name a screen reader hears; the default is vanilla's button narration, usage hint included. */
	protected void narrate(NarrationElementOutput output) {
		/*? if <1.19.4 {*/
		/*super.updateNarration(output);
		*//*?} else {*/
		super.updateWidgetNarration(output);
		/*?}*/
	}

	/*? if <1.19.4 {*/
	/*@Override
	public void updateNarration(NarrationElementOutput output) {
		narrate(output);
	}
	*//*?} else {*/
	@Override
	public void updateWidgetNarration(NarrationElementOutput output) {
		narrate(output);
	}
	/*?}*/

	/*? if >=26.4 {*/
	@Override
	protected void extractContents(GuiGraphicsExtractor graphics) {
		renderControl(new VersionedMatrices(graphics), graphics.mouseX(), graphics.mouseY(), graphics.partialTicks());
	}
	/*?} elif >=26.1 {*/
	/*@Override
	protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
		renderControl(new VersionedMatrices(graphics), mouseX, mouseY, delta);
	}
	*//*?} elif >=1.21.11 {*/
	/*@Override
	public void renderContents(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		renderControl(new VersionedMatrices(graphics), mouseX, mouseY, delta);
	}
	*//*?} elif >=1.20 {*/
	/*@Override
	protected void renderWidget(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
		renderControl(new VersionedMatrices(graphics), mouseX, mouseY, delta);
	}
	*//*?} else {*/
	/*@Override
	public void renderButton(PoseStack matrices, int mouseX, int mouseY, float delta) {
		renderControl(new VersionedMatrices(), mouseX, mouseY, delta);
	}
	*//*?}*/

	/** Draws the vanilla button sprite; on the versions that keep the label in the same pass this draws the label too. */
	protected final void drawDefaultSprite(VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		/*? if >=26.1 {*/
		extractDefaultSprite(matrices.getContext());
		/*?} elif >=1.21.11 {*/
		/*renderDefaultSprite(matrices.getContext());
		*//*?} elif >=1.20 {*/
		/*super.renderWidget(matrices.getContext(), mouseX, mouseY, delta);
		*//*?} else {*/
		/*super.renderButton(matrices.getContext(), mouseX, mouseY, delta);
		*//*?}*/
	}

	/** Draws the vanilla button label on the versions that split it out of the sprite pass. */
	protected final void drawDefaultLabel(VersionedMatrices matrices) {
		/*? if >=26.1 {*/
		extractDefaultLabel(matrices.getContext().textRendererForWidget(this, GuiGraphicsExtractor.HoveredTextEffects.NONE));
		/*?} elif >=1.21.11 {*/
		/*renderDefaultLabel(matrices.getContext().textRendererForWidget(this, GuiGraphics.HoveredTextEffects.NONE));
		*//*?}*/
	}

	/** Runs one child widget's frame pass; the entry point and its arguments moved across versions. */
	/*? if <1.19.4 {*/
	/*public static void renderChild(Widget child, VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		child.render(matrices.getContext(), mouseX, mouseY, delta);
	}
	*//*?} elif <26.1 {*/
	/*public static void renderChild(Renderable child, VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		child.render(matrices.getContext(), mouseX, mouseY, delta);
	}
	*//*?} elif <26.4 {*/
	/*public static void renderChild(Renderable child, VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		child.extractRenderState(matrices.getContext(), mouseX, mouseY, delta);
	}
	*//*?} else {*/
	public static void renderChild(Renderable child, VersionedMatrices matrices, int mouseX, int mouseY, float delta) {
		child.extractRenderState(matrices.getContext());
	}
	/*?}*/

	/** Whether a widget is shown; 26.4 hid the field behind an accessor. */
	public static boolean isVisible(AbstractWidget widget) {
		/*? if >=26.4 {*/
		return widget.isVisible();
		/*?} else {*/
		/*return widget.visible;
		*//*?}*/
	}

	public static void setVisible(AbstractWidget widget, boolean visible) {
		/*? if >=26.4 {*/
		widget.setVisible(visible);
		/*?} else {*/
		/*widget.visible = visible;
		*//*?}*/
	}

	/*? if >= 1.21.9 {*/
	/** Builds a synthetic first-press key event; 26.4 added the repeat flag. */
	public static KeyEvent keyEvent(int keyCode, int scanCode, int modifiers) {
		/*? if >=26.4 {*/
		return new KeyEvent(keyCode, scanCode, modifiers, false);
		/*?} else {*/
		/*return new KeyEvent(keyCode, scanCode, modifiers);
		*//*?}*/
	}
	/*?}*/

	/** Delivers a click to one child widget; the event object is version-specific. */
	public static boolean clickChild(GuiEventListener child, double mouseX, double mouseY, int button) {
		/*? if >= 1.21.9 {*/
		return child.mouseClicked(new MouseButtonEvent(mouseX, mouseY, new MouseButtonInfo(button, 0)), true);
		/*?} else {*/
		/*return child.mouseClicked(mouseX, mouseY, button);
		*//*?}*/
	}

	/** Delivers a wheel step to one child widget; 1.20.2 added the horizontal delta. */
	public static void scrollChild(GuiEventListener child, double mouseX, double mouseY, double amount) {
		/*? if <1.20.2 {*/
		/*child.mouseScrolled(mouseX, mouseY, amount);
		*//*?} else {*/
		child.mouseScrolled(mouseX, mouseY, 0.0, amount);
		/*?}*/
	}

	/** Vanilla calls this on a click, Enter or Space; the relay lets a subclass hand in its action after construction. */
	private static final class PressRelay implements Button.OnPress {
		private Button.OnPress delegate = button -> {};

		@Override
		public void onPress(Button button) {
			delegate.onPress(button);
		}
	}
}
