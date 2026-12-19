package pl.skidam.automodpack_core.protocol;

import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * An immutable monotonic budget for one network operation. Remaining time is computed from a {@link System#nanoTime}
 * clock and never from wall time. Callers pass the same deadline down a phase chain and use {@link #phase(Duration)}
 * to cap an inner step by both its own ceiling and the remaining outer budget.
 */
public final class Deadline {
	private final LongSupplier nanoClock;
	private final long startedNanos;
	private final long budgetNanos;

	private Deadline(LongSupplier nanoClock, long startedNanos, long budgetNanos) {
		this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
		this.startedNanos = startedNanos;
		this.budgetNanos = budgetNanos;
	}

	/** A budget starting now on the production monotonic clock. */
	public static Deadline after(Duration budget) {
		return after(budget, System::nanoTime);
	}

	/** Test seam: the same immutable deadline over an injected monotonic clock. */
	static Deadline after(Duration budget, LongSupplier nanoClock) {
		Objects.requireNonNull(budget, "budget");
		return new Deadline(nanoClock, nanoClock.getAsLong(), clampNanos(budget));
	}

	/** Caps this remaining budget by {@code ceiling}, starting the phase clock now. */
	public Deadline phase(Duration ceiling) {
		Objects.requireNonNull(ceiling, "ceiling");
		long effective = Math.min(clampNanos(ceiling), remainingNanos());
		return new Deadline(nanoClock, nanoClock.getAsLong(), effective);
	}

	/** Elapsed time since this budget started; never negative. */
	public Duration elapsed() {
		return Duration.ofNanos(Math.max(0L, nanoClock.getAsLong() - startedNanos));
	}

	/** Budget as originally clamped when this deadline or phase was created. */
	public Duration budget() {
		return Duration.ofNanos(budgetNanos);
	}

	/** Remaining time; zero once expired. */
	public Duration remaining() {
		return Duration.ofNanos(remainingNanos());
	}

	public long remainingNanos() {
		long elapsed = nanoClock.getAsLong() - startedNanos;
		if (elapsed <= 0) return budgetNanos;
		if (elapsed >= budgetNanos) return 0L;
		return budgetNanos - elapsed;
	}

	public boolean expired() {
		return remainingNanos() <= 0L;
	}

	/**
	 * Remaining milliseconds rounded up and clamped to at least 1. Socket timeouts use 0 to mean infinite, so this
	 * method must never return 0; callers check {@link #expired()} before passing it.
	 */
	public int remainingMillisClamped() {
		long nanos = remainingNanos();
		long millis = nanos / 1_000_000L + (nanos % 1_000_000L == 0L ? 0L : 1L);
		if (millis < 1L) return 1;
		return (int) Math.min(Integer.MAX_VALUE, millis);
	}

	private static long clampNanos(Duration duration) {
		try {
			long nanos = duration.toNanos();
			return Math.max(0L, nanos);
		} catch (ArithmeticException overflow) {
			return duration.isNegative() ? 0L : Long.MAX_VALUE;
		}
	}
}
