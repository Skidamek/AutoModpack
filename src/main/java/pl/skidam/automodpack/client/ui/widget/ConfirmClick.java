package pl.skidam.automodpack.client.ui.widget;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.screen.SecondClick;

/** The label and timing of a button that asks for a second click. It outlives the button, so a resize keeps the first click. */
public final class ConfirmClick {
	private final SecondClick clicks = new SecondClick();
	private final String idleKey;
	private final String confirmKey;
	private final Runnable relabel;

	/** {@code relabel} puts {@link #label} on the button that is on screen now. */
	public ConfirmClick(String idleKey, String confirmKey, Runnable relabel) {
		this.idleKey = idleKey;
		this.confirmKey = confirmKey;
		this.relabel = relabel;
	}

	/** Returns whether this click confirms; if not, the button asks for another and goes back by itself. */
	public boolean click() {
		if (clicks.click()) return true;
		relabel.run();
		CompletableFuture.delayedExecutor(SecondClick.WINDOW.toMillis(), TimeUnit.MILLISECONDS, Minecraft.getInstance())
				.execute(relabel);
		return false;
	}

	public void cancel() {
		clicks.cancel();
	}

	public MutableComponent label() {
		if (!clicks.waiting()) return VersionedText.text(idleKey);
		return VersionedText.text(confirmKey).withStyle(ChatFormatting.YELLOW);
	}
}
