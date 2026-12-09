package pl.skidam.automodpack.client.ui.versioned;

/*? if <1.19.3 {*/
/*import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/^* Before 1.20 vanilla draws a label wider than its button past the button edges; this scrolls it inside, as 1.20+ does. ^/
final class ScrollingButton extends Button {
	ScrollingButton(int x, int y, int width, int height, Component message, OnPress onPress) {
		super(x, y, width, height, message, onPress);
	}

	@Override
	public void renderButton(PoseStack matrices, int mouseX, int mouseY, float delta) {
		Minecraft minecraft = Minecraft.getInstance();
		Font font = minecraft.font;
		Component label = getMessage();
		int left = this.x + 2;
		int right = this.x + this.width - 2;
		int overflow = font.width(label) - (right - left);
		if (overflow <= 0) {
			super.renderButton(matrices, mouseX, mouseY, delta);
			return;
		}
		setMessage(VersionedText.literal(""));
		super.renderButton(matrices, mouseX, mouseY, delta);
		setMessage(label);
		// The sweep of 1.20's AbstractWidget.renderScrollingString: a slow sine that rests at both ends.
		double seconds = Util.getMillis() / 1000.0;
		double period = Math.max(overflow * 0.5, 3.0);
		double phase = Math.sin(Math.PI / 2 * Math.cos(Math.PI * 2 * seconds / period)) / 2 + 0.5;
		int offset = (int) Mth.lerp(phase, 0.0, overflow);
		int color = (this.active ? 0xFFFFFF : 0xA0A0A0) | Mth.ceil(this.alpha * 255.0F) << 24;
		VersionedScissor.enable(minecraft, left, this.y, right, this.y + this.height);
		drawString(matrices, font, label, left - offset, this.y + (this.height - 8) / 2, color);
		VersionedScissor.disable();
	}
}
*//*?}*/
