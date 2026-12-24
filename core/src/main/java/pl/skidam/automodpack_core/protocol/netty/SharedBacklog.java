package pl.skidam.automodpack_core.protocol.netty;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * The one send budget of all lanes that share a hidden queue with game traffic. It keeps about
 * {@link #TARGET_NANOS} of data queued at the speed the link really drains, so a player's packets wait behind little on
 * a slow link and a fast one stays full.
 */
public final class SharedBacklog {
	// A tenth of a second of lag is hard to notice, and it spans several samples, so the queue never runs dry.
	static final long TARGET_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
	// PolyPlus moves writes into its queue every 1 to 8 ms, so a sample after this long sees the bytes just written.
	static final long SAMPLE_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
	// Longer than a relay's round trip: a queue that holds bytes until the peer confirms them drains in bursts one
	// round trip apart, and a shorter measurement reads the gaps as a slow link.
	private static final long MEASURE_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
	private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(1);
	static final long MIN_WINDOW_BYTES = 32 * 1024;
	// PolyPlus calls its queue congested at 4 MiB, which would hold back the game connections too.
	static final long MAX_WINDOW_BYTES = 2 * 1024 * 1024;

	private final LongSupplier queue;
	private final LongSupplier clock;
	private int waitingLanes;
	private long window = MIN_WINDOW_BYTES;
	private long share;
	private long left;
	private long sample;
	private long sampledAt;
	private boolean sampled;
	private long measureStart;
	private long measureBacklog;
	private long queuedSum;
	private int samples;
	private long released;
	private boolean heldBack;
	/** Whether the window still doubles, which lasts while each step makes the link faster and not just the wait longer. */
	private boolean ramping = true;
	private double fastest;
	/** The shortest time bytes spent queued: the round trip when the queue holds bytes until the peer confirms them. */
	private long leastDelay = Long.MAX_VALUE;

	public SharedBacklog(LongSupplier queue) {
		this(queue, System::nanoTime);
	}

	SharedBacklog(LongSupplier queue, LongSupplier clock) {
		this.queue = queue;
		this.clock = clock;
	}

	synchronized void laneWaits() {
		waitingLanes++;
	}

	synchronized void laneDone() {
		waitingLanes--;
	}

	/** The number of the current sample; a lane takes one share of each. Throws when the queue cannot be read. */
	synchronized long sample() {
		long now = clock.getAsLong();
		if (sampled && now - sampledAt < SAMPLE_NANOS) return sample;
		long queued = queue.getAsLong();
		if (!sampled || now - sampledAt >= IDLE_NANOS) {
			// The next download may go to another guest, over another route.
			window = MIN_WINDOW_BYTES;
			leastDelay = Long.MAX_VALUE;
			ramping = true;
			fastest = 0;
			startMeasuring(now, queued);
		} else if (now - measureStart >= MEASURE_NANOS) {
			if (heldBack) resize(now, queued);
			startMeasuring(now, queued);
		}
		queuedSum += queued;
		samples++;
		sampled = true;
		sampledAt = now;
		left = Math.max(0, window - queued);
		int lanes = Math.max(1, waitingLanes);
		share = (left + lanes - 1) / lanes;
		return ++sample;
	}

	/** Grants up to {@code wanted} bytes to a lane that already took {@code taken} from this sample. */
	synchronized long take(long wanted, long taken) {
		long granted = Math.max(0, Math.min(wanted, Math.min(share - taken, left)));
		left -= granted;
		released += granted;
		heldBack |= granted < wanted;
		return granted;
	}

	private void startMeasuring(long now, long queued) {
		measureStart = now;
		measureBacklog = queued;
		queuedSum = 0;
		samples = 0;
		released = 0;
		heldBack = false;
	}

	private void resize(long now, long queued) {
		double bytesPerNano = Math.max(1.0, measureBacklog + released - queued) / (now - measureStart);
		long delay = (long) (queuedSum / samples / bytesPerNano);
		leastDelay = Math.min(leastDelay, delay);
		ramping &= bytesPerNano >= fastest * 1.25 && delay <= leastDelay + TARGET_NANOS / 2;
		fastest = Math.max(fastest, bytesPerNano);
		double fitting = ramping ? window * 2.0 : bytesPerNano * (leastDelay + TARGET_NANOS);
		window = (long) Math.max(MIN_WINDOW_BYTES, Math.min(MAX_WINDOW_BYTES, fitting));
	}
}
