package pl.skidam.automodpack_core.client;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.ToIntFunction;

/**
 * Everything one attempt's written bytes mean: global progress, the bytes still owed for the backlog, and the interval
 * sample the scheduler estimates the domain's speed from plus the trickle floor this attempt's body fuse runs with.
 * The state is atomics because the host hook runs concurrently on up to five lane reader threads.
 */
final class SpeedSampler {
	// One sample window per attempt, anchored at the first byte so TLS and head latency never pollute it.
	static final long SPEED_SAMPLE_WINDOW_NANOS = Duration.ofSeconds(10).toNanos();

	private final RoutePolicy route;
	private final QueuedDownload task;
	private final IntConsumer progress;
	final long rateFuseFloor;
	private final ToIntFunction<String> attemptsOn;
	private final Runnable sampleReported;
	private final long sampleWindowNanos;
	private final AtomicLong windowStartNanos = new AtomicLong();
	private final AtomicLong windowBytes = new AtomicLong();

	SpeedSampler(RoutePolicy route, QueuedDownload task, IntConsumer progress, long rateFuseFloor,
			ToIntFunction<String> attemptsOn, Runnable sampleReported, long sampleWindowNanos) {
		this.route = route;
		this.task = task;
		this.progress = progress;
		this.rateFuseFloor = rateFuseFloor;
		this.attemptsOn = attemptsOn;
		this.sampleReported = sampleReported;
		this.sampleWindowNanos = sampleWindowNanos;
	}

	IntConsumer progressHook() {
		return bytes -> {
			progress.accept(bytes);
			task.remainingBytes.addAndGet(-bytes);
			onBytes(bytes);
		};
	}

	private void onBytes(int bytes) {
		long now = System.nanoTime();
		windowStartNanos.compareAndSet(0, now);
		windowBytes.addAndGet(bytes);
		// A ripe window is reported and restarted; the winner of the start swap reports, concurrent lanes move on.
		long start = windowStartNanos.get();
		if (start == 0 || now - start < sampleWindowNanos) return;
		if (!windowStartNanos.compareAndSet(start, now)) return;
		report(windowBytes.getAndSet(0), now - start);
	}

	void flush() {
		long start = windowStartNanos.get();
		if (start == 0) return;
		long now = System.nanoTime();
		// The difference is the only comparison that stays right at every nanoTime origin, including one past Long.MAX.
		if (now - start <= 0) return;
		report(windowBytes.getAndSet(0), now - start);
	}

	private void report(long bytes, long durationNanos) {
		if (bytes <= 0 || durationNanos <= 0) return;
		// A fresh estimate is the only thing the rescue policy reads, so the run is pumped whenever one lands.
		String domain = task.bookedDomain();
		if (route.report(domain, bytes, durationNanos, attemptsOn.applyAsInt(domain))) sampleReported.run();
	}
}
