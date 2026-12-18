package pl.skidam.automodpack_core.net;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * One trickle detector, shared by every transport that pulls a body and can only answer a slow path by closing it: the
 * caller feeds the bytes the body delivered with {@link #onBytes}, a watchdog calls {@link #tick} so a window also
 * closes on a body that went quiet, and the fuse trips once {@code corroboratingWindows} windows in a row stayed under
 * the floor its transport configured. Every window anchors at the first byte, because queueing behind a sibling
 * transfer is flow control working and only a draining transfer can prove a trickle; a window that carried nothing breaks
 * the streak instead of counting as one. A floor of 0 keeps the fuse off. One fuse per body: it trips once and never
 * re-arms.
 */
public final class RateFuse {

	private final LongSupplier floorBytesPerSecond;
	private final long windowNanos;
	private final int corroboratingWindows;
	private final LongSupplier nanoClock;
	private final Runnable trip;
	private final AtomicLong windowStartNanos = new AtomicLong();
	private final AtomicLong windowBytes = new AtomicLong();
	private final AtomicInteger subFloorWindows = new AtomicInteger();
	private final AtomicBoolean tripped = new AtomicBoolean();

	public RateFuse(long floorBytesPerSecond, long windowNanos, int corroboratingWindows, LongSupplier nanoClock,
			Runnable trip) {
		this(() -> floorBytesPerSecond, windowNanos, corroboratingWindows, nanoClock, trip);
	}

	/** A floor read at every window close, for a transport whose bodies share one link and so one rate. */
	public RateFuse(LongSupplier floorBytesPerSecond, long windowNanos, int corroboratingWindows,
			LongSupplier nanoClock, Runnable trip) {
		this.floorBytesPerSecond = floorBytesPerSecond;
		this.windowNanos = windowNanos;
		this.corroboratingWindows = corroboratingWindows;
		this.nanoClock = nanoClock;
		this.trip = trip;
	}

	public void onBytes(long bytes) {
		long now = nanoClock.getAsLong();
		windowStartNanos.compareAndSet(0, now);
		windowBytes.addAndGet(bytes);
		roll(now);
	}

	/** The watchdog's call, so a window whose bytes all arrived early still closes on time. */
	public void tick() {
		roll(nanoClock.getAsLong());
	}

	/** The one window roll: the CAS decides the single roller, so a concurrent onBytes and tick can never both drain and record a spurious empty window. */
	private void roll(long now) {
		long floor = floorBytesPerSecond.getAsLong();
		if (floor <= 0) return;
		long start = windowStartNanos.get();
		if (start == 0 || now - start < windowNanos) return;
		if (!windowStartNanos.compareAndSet(start, now)) return;
		long bytes = windowBytes.getAndSet(0);
		long rate = (long) (bytes / ((now - start) / 1_000_000_000.0));
		if (bytes <= 0 || rate >= floor) {
			subFloorWindows.set(0);
			return;
		}
		if (subFloorWindows.incrementAndGet() < corroboratingWindows) return;
		if (!tripped.compareAndSet(false, true)) return;
		trip.run();
	}
}
