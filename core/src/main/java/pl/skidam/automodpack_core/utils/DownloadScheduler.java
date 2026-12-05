package pl.skidam.automodpack_core.utils;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import pl.skidam.automodpack_core.protocol.NetUtils;

/**
 * Pure download scheduling logic, no IO and no threads: owns the source-domain choice for a queued file and one speed
 * estimate per source, updated from real transfer samples via {@link #report}. The first real measurement of a source IS
 * its estimate - a ratio between two sources must not be decided by an optimistic seed - and later measurements converge
 * on it. A domain without a fresh sample counts as unmeasured everywhere. The caller owns the dispatch order; this class
 * only weighs the candidate sources of whatever file it is handed.
 */
public class DownloadScheduler {

	// How strongly a fresh sample replaces the previous estimate: speed = factor * sample + (1 - factor) * previous.
	private static final double EWMA_FACTOR = 0.5;

	// Optimistic seed for never-measured sources, generous so unknown sources attract work and get measured.
	private static final double DEFAULT_SPEED_BYTES_PER_SECOND = 5.0 * 1024.0 * 1024.0;

	// A domain unsampled for this long counts as unmeasured everywhere, the same cadence as HTTP_IDLE_REAP_SECONDS.
	static final long SAMPLE_STALE_NANOS = TimeUnit.SECONDS.toNanos(NetUtils.HTTP_IDLE_REAP_SECONDS);

	// The floor on a domain's accumulated evidence: a handful of bytes over microseconds claims a rate no link has, and
	// one such estimate can send the whole run down the wrong path, so windows accumulate until they can be trusted.
	public static final long MIN_SAMPLE_BYTES = 40 * 1024;

	private final Map<String, DomainState> states = new HashMap<>();
	private final LongSupplier nanoClock;
	private double bestSpeedObserved = 0;

	private static final class DomainState {
		// NaN until the first real measurement lands in it: a state that never carried a sample must not read as one.
		double speed = Double.NaN;
		long lastSampleNanos;
		long pendingBytes;
		long pendingNanos;
	}

	public record QueuedFile(long sizeBytes, List<String> sourceDomains) {}

	public DownloadScheduler() {
		this(System::nanoTime);
	}

	DownloadScheduler(LongSupplier nanoClock) {
		this.nanoClock = nanoClock;
	}

	/**
	 * Chooses the source domain minimizing {@code (inFlightBytesRemaining + sizeBytes) / speed}: a fast source attracts
	 * work until its backlog catches up, and equal speeds degenerate to round robin over the caller's preference order.
	 */
	public synchronized String chooseDomain(QueuedFile file, Map<String, Long> inFlightBytesRemaining) {
		String bestDomain = null;
		double bestSeconds = Double.MAX_VALUE;
		for (String domain : file.sourceDomains()) {
			double seconds = (inFlightBytesRemaining.getOrDefault(domain, 0L) + file.sizeBytes()) / speedOf(domain);
			if (seconds < bestSeconds) {
				bestSeconds = seconds;
				bestDomain = domain;
			}
		}
		return bestDomain;
	}

	/**
	 * Feeds one finished transfer window so the source's speed estimate converges on reality. Small windows accumulate
	 * until they cross {@link #MIN_SAMPLE_BYTES}; true means a new blended estimate landed. Freshness is judged against
	 * the previous sample's stamp, so a stale estimate is replaced outright instead of being blended in as if live.
	 */
	public synchronized boolean report(String source, long bytesReceived, long durationNanos) {
		if (source == null || bytesReceived <= 0 || durationNanos <= 0) return false;
		DomainState state = states.computeIfAbsent(source, ignored -> new DomainState());
		state.pendingBytes += bytesReceived;
		state.pendingNanos += durationNanos;
		if (state.pendingBytes < MIN_SAMPLE_BYTES) return false;
		double sample = state.pendingBytes / (state.pendingNanos / 1_000_000_000.0);
		state.pendingBytes = 0;
		state.pendingNanos = 0;
		long now = nanoClock.getAsLong();
		Double previous = freshMeasurement(state, now);
		state.lastSampleNanos = now;
		state.speed = previous == null ? sample : EWMA_FACTOR * sample + (1.0 - EWMA_FACTOR) * previous;
		bestSpeedObserved = Math.max(bestSpeedObserved, state.speed);
		return true;
	}

	public synchronized Double measuredSpeed(String source) {
		DomainState state = states.get(source);
		return freshMeasurement(state, nanoClock.getAsLong());
	}

	private double speedOf(String source) {
		DomainState state = states.get(source);
		Double measured = freshMeasurement(state, nanoClock.getAsLong());
		return measured != null ? measured : Math.max(bestSpeedObserved, DEFAULT_SPEED_BYTES_PER_SECOND);
	}

	/** The domain's own last measurement while it is fresh, null otherwise: the optimistic seed is a dispatch guess and never an estimate. */
	private static Double freshMeasurement(DomainState state, long now) {
		if (state == null || Double.isNaN(state.speed) || now - state.lastSampleNanos > SAMPLE_STALE_NANOS) return null;
		return state.speed;
	}
}
