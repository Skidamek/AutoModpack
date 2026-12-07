package pl.skidam.automodpack_core.client;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicLong;

/** The run's displayed transfer rate and the time left at it, both read straight off one sliding window of byte counts. */
public class Speedometer {
	private final AtomicLong totalBytesReceived = new AtomicLong(0);
	private final AtomicLong silentBytes = new AtomicLong(0);
	private final AtomicLong totalBytesExpected = new AtomicLong(0);
	private final Deque<Snapshot> history = new ArrayDeque<>();

	// Long enough that one stalled read cannot make the bar jump, short enough that a finished download settles to zero.
	private static final long WINDOW_MS = 15000;
	// Below this rate the remaining time is a number nobody can act on: at 1 KiB/s a 1 GiB remainder is twelve days.
	private static final long MIN_PREDICTABLE_BYTES_PER_SECOND = 1024;
	// A rate only reads as a stall past this: a link that paused once inside the window is still delivering.
	private static final long STALE_MS = 1000;

	private record Snapshot(long time, long bytes) {}

	public void addBytes(long bytes) {
		totalBytesReceived.addAndGet(bytes);
		update();
	}

	public void setExpectedBytes(long bytes) {
		totalBytesExpected.set(bytes);
	}

	/** Bytes credited to the run without passing through the rate window: a store hit or an adopted held object. */
	public void addSilentBytes(long bytes) {
		totalBytesReceived.addAndGet(bytes);
		silentBytes.addAndGet(bytes);
	}

	public double getPrecisePercentage() {
		long total = totalBytesExpected.get();
		if (total == 0) return 0.0;
		return Math.max(0.0, Math.min(100.0, (double) totalBytesReceived.get() * 100.0 / total));
	}

	/** The bytes that actually crossed the wire: progress counts store hits, but the rate must not. */
	private long rateBytes() {
		return totalBytesReceived.get() - silentBytes.get();
	}

	private synchronized void update() {
		long now = System.currentTimeMillis();
		history.addLast(new Snapshot(now, rateBytes()));
		while (!history.isEmpty() && now - history.getFirst().time > WINDOW_MS) history.removeFirst();
	}

	private double windowSpeed(long now) {
		if (history.isEmpty()) return 0.0;
		Snapshot oldest = history.getFirst();
		long timeDelta = now - oldest.time;
		if (timeDelta <= 0) return 0.0;
		return ((double) (rateBytes() - oldest.bytes) / timeDelta) * 1000.0;
	}

	public synchronized long getSpeed() {
		if (history.isEmpty() || System.currentTimeMillis() - history.getLast().time > STALE_MS) return 0;
		return (long) windowSpeed(System.currentTimeMillis());
	}

	public synchronized long getETA() {
		long received = totalBytesReceived.get();
		if (received <= 0) return -1;
		long remaining = Math.max(0, totalBytesExpected.get() - received);
		if (remaining == 0) return 0;
		double speed = windowSpeed(System.currentTimeMillis());
		if (speed < MIN_PREDICTABLE_BYTES_PER_SECOND) return -1;
		return (long) (remaining / speed) + 1;
	}
}
