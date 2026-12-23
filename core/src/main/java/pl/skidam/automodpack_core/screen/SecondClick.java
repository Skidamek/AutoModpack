package pl.skidam.automodpack_core.screen;

import java.time.Duration;
import java.util.function.LongSupplier;

/** A button that acts on a deliberate second click: too soon does not count, and too late starts over. */
public final class SecondClick {
	/** The usual desktop double-click time, so neither a double-click nor a held Enter key confirms. */
	static final Duration TOO_SOON = Duration.ofMillis(500);
	/** Enough to read the changed label and decide, short enough that a forgotten click does not wait around. */
	public static final Duration WINDOW = Duration.ofSeconds(4);

	private final LongSupplier nanos;
	private boolean clicked;
	private long lastClick;

	public SecondClick() {
		this(System::nanoTime);
	}

	SecondClick(LongSupplier nanos) {
		this.nanos = nanos;
	}

	/** Returns whether this click confirms. A click that comes too soon restarts the wait. */
	public boolean click() {
		boolean confirms = waiting() && nanos.getAsLong() - lastClick >= TOO_SOON.toNanos();
		clicked = !confirms;
		lastClick = nanos.getAsLong();
		return confirms;
	}

	/** Whether the first click still waits for the second. */
	public boolean waiting() {
		return clicked && nanos.getAsLong() - lastClick < WINDOW.toNanos();
	}

	public void cancel() {
		clicked = false;
	}
}
