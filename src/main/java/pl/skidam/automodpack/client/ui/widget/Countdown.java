package pl.skidam.automodpack.client.ui.widget;

/** One tick-driven read countdown shared by every gated screen: call {@link #tick} once per frame, render {@link #secondsRemaining}. */
public final class Countdown {
	private static volatile boolean fastTimers;
	private int ticksRemaining;

	/** Only called by AutoTestBridge in -Pautomodpack.autotest builds when fastTimers is enabled. */
	public static void enableFastTimers() {
		fastTimers = true;
	}

	public Countdown(int seconds) {
		this.ticksRemaining = fastTimers ? 0 : seconds * 20;
	}

	/** Advances one tick; call from the screen's tick. */
	public void tick() {
		if (ticksRemaining > 0) ticksRemaining--;
	}

	/** True while the gate is locked. */
	public boolean running() {
		return ticksRemaining > 0;
	}

	/** The whole seconds left, rounded up so a fresh countdown reads its full length. */
	public int secondsRemaining() {
		return (ticksRemaining + 19) / 20;
	}
}
