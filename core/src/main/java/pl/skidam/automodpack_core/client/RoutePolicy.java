package pl.skidam.automodpack_core.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.utils.ByteFormat;

/**
 * The one policy that picks where a queued file's bytes come from: the source-domain choice from measured speeds, the
 * rescue that lets the attached host wire take traffic away from the platform CDNs, and the decision that the host is
 * worth measuring at all. Pure and deterministic: it records numbers handed to it and answers from them, never touching
 * a file, a socket or a transport, so every verdict is reproducible from the samples alone.
 *
 * <p>
 * The engage test is a ratio, never a byte rate, so the client's link, the CDN's and the attempts sharing them cancel
 * out. A platform domain whose attempts together reach the adequacy bar needs no rescue; an unmeasured domain is never outrun. The probe takes one
 * tile of an object the platform is already sending and throws it away, so a measurement never races a download over a
 * file and is never charged. A tile rather than a sample window, because a bounded take measures TCP slow start, whose low bias leaves the
 * rescue off - the safe direction.
 *
 * <p>
 * A sample expires 60 seconds after it was taken. The host is measured only while it has no live sample, when every
 * platform candidate is measured and at least one is under the bar, so a platform already at the bar is never disturbed.
 * A host that would not answer is not asked again for that run.
 */
public final class RoutePolicy {

	private static final Logger LOGGER = LogManager.getLogger();

	// Domain label for transfers served by the attached AutoModpack host client instead of a remote platform source.
	public static final String HOST_DOMAIN = "internal_client";

	// The engage ratio: the host takes a platform domain's traffic only once it measures this many times faster. What it
	// is: the owner's "a magnitude slower", one order of magnitude. What it is not: a measured band - the two cases
	// behind it measured 2.5x and ~170x, so nothing pins the edge between them. Every verdict logs the observed ratio,
	// so the constant can be re-derived from field reports instead of argued from one bench.
	private static final int ENGAGE_RATIO = 10;

	// The adequacy bar: a platform domain this fast needs no rescue, however much faster the host measures - there is no
	// problem to fix, only a faster path to take, and taking it costs the host's uplink and disk. What it is: the owner's
	// bar that a steady platform delivery of 10 MiB/s, summed over the attempts that share the domain, is broadband-class (a 1 GB file in ~102 s; real packs run 100 MB
	// to 4 GB). What it is not: a claim about any one player's link - a domain below the bar still has to lose the ratio
	// above to be rescued, and every verdict logs observed speeds so field reports can re-derive the bar like ENGAGE_RATIO.
	private static final long ADEQUATE_PLATFORM_SPEED = 10L * 1024 * 1024;

	// How strongly a fresh sample replaces the previous estimate: speed = factor * sample + (1 - factor) * previous.
	private static final double EWMA_FACTOR = 0.5;

	// Optimistic seed for never-measured sources, generous so unknown sources attract work and get measured.
	private static final double DEFAULT_SPEED_BYTES_PER_SECOND = 5.0 * 1024.0 * 1024.0;

	// A domain unsampled for this long counts as unmeasured everywhere, the same cadence as HTTP_IDLE_REAP_SECONDS.
	public static final long SAMPLE_STALE_NANOS = TimeUnit.SECONDS.toNanos(NetworkTimings.HTTP_IDLE_REAP_SECONDS);

	// The floor on a domain's accumulated evidence: a handful of bytes over microseconds claims a rate no link has, and
	// one such estimate can send the whole run down the wrong path, so windows accumulate until they reach either this
	// byte floor or a full SpeedSampler window (a trickling link delivering < 40 KiB in 10 s is already measured slow).
	public static final long MIN_SAMPLE_BYTES = 40 * 1024;
	public static final long MIN_SAMPLE_WINDOW_NANOS = SpeedSampler.SPEED_SAMPLE_WINDOW_NANOS;

	// Consecutive remote transport failures on one platform domain before it counts as failed (speed 0) for the
	// freshness window. MAX_DOWNLOAD_ATTEMPTS is 2 per file, so 3 consecutive failures with zero bytes succeeding in
	// between requires at least two distinct files to fail on that domain.
	static final int DOMAIN_FAILURE_TRIPWIRE = 3;

	private final Map<String, DomainState> states = new HashMap<>();
	private final LongSupplier nanoClock;
	private final Set<String> engagedDomains = ConcurrentHashMap.newKeySet();
	private double bestSpeedObserved = 0;

	private static final class DomainState {
		// NaN until the first real measurement lands in it: a state that never carried a sample must not read as one.
		double speed = Double.NaN;
		// The same windows times the attempts that shared the domain: what it delivers in all, which the bar judges. An
		// attempt still waiting for its headers counts too, so this reads high and leaves the rescue off.
		double delivery;
		long lastSampleNanos;
		long pendingBytes;
		long pendingDelivery;
		long pendingNanos;
		int consecutiveFailures;
		long lastFailureNanos;
	}

	public record QueuedFile(long sizeBytes, List<String> sourceDomains) {}

	public RoutePolicy() {
		this(System::nanoTime);
	}

	public RoutePolicy(LongSupplier nanoClock) {
		this.nanoClock = nanoClock;
	}

	/**
	 * Chooses the source domain minimizing {@code (inFlightBytesRemaining + sizeBytes) / speed}: a fast source attracts
	 * work until its backlog catches up, and equal speeds degenerate to round robin over the caller's preference order.
	 */
	public synchronized String chooseDomain(QueuedFile file, Map<String, Long> inFlightBytesRemaining) {
		String bestDomain = null;
		double bestSeconds = Double.POSITIVE_INFINITY;
		for (String domain : file.sourceDomains()) {
			double speed = speedOf(domain);
			double seconds = speed <= 0 ? Double.POSITIVE_INFINITY
					: (inFlightBytesRemaining.getOrDefault(domain, 0L) + file.sizeBytes()) / speed;
			if (bestDomain == null || seconds < bestSeconds) {
				bestSeconds = seconds;
				bestDomain = domain;
			}
		}
		return bestDomain;
	}

	/**
	 * Feeds one finished transfer window so the source's speed estimate converges on reality. Small windows accumulate
	 * until they cross {@link #MIN_SAMPLE_BYTES} or {@link #MIN_SAMPLE_WINDOW_NANOS}; true means a new blended estimate
	 * landed. Freshness is judged against the previous sample's stamp, so a stale estimate is replaced outright instead
	 * of being blended in as if live. {@code attempts} is how many transfers shared the source while this one ran.
	 */
	public synchronized boolean report(String source, long bytesReceived, long durationNanos, int attempts) {
		if (source == null || bytesReceived <= 0 || durationNanos <= 0) return false;
		DomainState state = states.computeIfAbsent(source, ignored -> new DomainState());
		state.consecutiveFailures = 0;
		state.pendingBytes += bytesReceived;
		state.pendingDelivery += bytesReceived * attempts;
		state.pendingNanos += durationNanos;
		if (state.pendingBytes < MIN_SAMPLE_BYTES && state.pendingNanos < MIN_SAMPLE_WINDOW_NANOS) return false;
		double seconds = state.pendingNanos / 1_000_000_000.0;
		double sample = state.pendingBytes / seconds;
		double delivered = state.pendingDelivery / seconds;
		state.pendingBytes = 0;
		state.pendingDelivery = 0;
		state.pendingNanos = 0;
		long now = nanoClock.getAsLong();
		Double previous = freshMeasurement(state, now);
		state.lastSampleNanos = now;
		state.speed = previous == null ? sample : EWMA_FACTOR * sample + (1.0 - EWMA_FACTOR) * previous;
		state.delivery = previous == null ? delivered : EWMA_FACTOR * delivered + (1.0 - EWMA_FACTOR) * state.delivery;
		bestSpeedObserved = Math.max(bestSpeedObserved, state.speed);
		return true;
	}

	/**
	 * Records a domain-level remote transport failure on a platform source. Once {@link #DOMAIN_FAILURE_TRIPWIRE}
	 * consecutive failures land within {@link #SAMPLE_STALE_NANOS} without any bytes arriving, the domain is marked
	 * failed (speed 0) for the freshness window so remaining tasks route straight to a working source or the host.
	 */
	public synchronized boolean reportFailure(String source) {
		if (source == null || HOST_DOMAIN.equals(source)) return false;
		DomainState state = states.computeIfAbsent(source, ignored -> new DomainState());
		long now = nanoClock.getAsLong();
		if (state.consecutiveFailures > 0 && now - state.lastFailureNanos > SAMPLE_STALE_NANOS) {
			state.consecutiveFailures = 0;
		}
		state.lastFailureNanos = now;
		if (++state.consecutiveFailures < DOMAIN_FAILURE_TRIPWIRE) return false;
		state.pendingBytes = 0;
		state.pendingDelivery = 0;
		state.pendingNanos = 0;
		state.lastSampleNanos = now;
		state.speed = 0;
		state.delivery = 0;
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

	/** One read of the candidate set: every platform domain's live sample, the fastest, and which side of the adequacy bar they are on. */
	private record Assessment(
			Double host,
			double fastest,
			boolean allMeasured,
			boolean anyAdequate,
			boolean anyInadequate) {}

	private Assessment assess(List<String> platformDomains) {
		Double host = measuredSpeed(HOST_DOMAIN);
		double fastest = 0;
		boolean anyAdequate = false;
		boolean anyInadequate = false;
		for (String domain : platformDomains) {
			if (HOST_DOMAIN.equals(domain)) continue;
			Double measured = measuredSpeed(domain);
			if (measured == null) return new Assessment(host, fastest, false, anyAdequate, anyInadequate);
			fastest = Math.max(fastest, measured);
			if (adequate(domain)) anyAdequate = true;
			else anyInadequate = true;
		}
		return new Assessment(host, fastest, true, anyAdequate, anyInadequate);
	}

	/**
	 * The route order for one queued file: the host wire ahead of the candidates while this policy engages. An unmeasured
	 * host is offered only when every platform candidate has failed consecutively; one adequate candidate keeps the
	 * platforms ahead at any ratio.
	 */
	public List<String> offer(List<String> platformDomains) {
		if (platformDomains.isEmpty()) return platformDomains;
		Assessment assessment = assess(platformDomains);
		if (!assessment.allMeasured()) return platformDomains;
		if (assessment.anyAdequate()) {
			LOGGER.debug(
					"a platform domain delivers at least {}; staying platform-first",
					ByteFormat.formatSpeed(ADEQUATE_PLATFORM_SPEED));
			return platformDomains;
		}
		if (assessment.fastest() <= 0) return withHostFirst(platformDomains);
		if (assessment.host() == null) return platformDomains;
		if (assessment.host() < ENGAGE_RATIO * assessment.fastest()) {
			LOGGER.debug(
					"the host measured {}, {}x the fastest platform domain at {}; staying platform-first",
					ByteFormat.formatSpeed(assessment.host().longValue()),
					ratio(assessment.host(), assessment.fastest()),
					ByteFormat.formatSpeed((long) assessment.fastest()));
			return platformDomains;
		}
		return withHostFirst(platformDomains);
	}

	private static List<String> withHostFirst(List<String> platformDomains) {
		List<String> rerouted = new ArrayList<>(platformDomains.size() + 1);
		rerouted.add(HOST_DOMAIN);
		rerouted.addAll(platformDomains);
		return rerouted;
	}

	/** Whether the host should be measured for this file: every platform candidate measured, at least one under the bar, no host sample. */
	public boolean worthProbing(List<String> platformDomains) {
		if (platformDomains == null || platformDomains.isEmpty()) return false;
		Assessment assessment = assess(platformDomains);
		return assessment.host() == null && assessment.allMeasured() && assessment.anyInadequate();
	}

	/** True while this platform domain is measurably slower than the host and under the adequacy bar: the state a queued task is routed on and the in-flight one is rerouted on. */
	public boolean hostFarFaster(String domain) {
		return engagement(domain) != null;
	}

	/** Whether a measured domain's attempts together already do the job, so no rescue is owed it however much faster the host reads. */
	private synchronized boolean adequate(String domain) {
		return states.get(domain).delivery >= ADEQUATE_PLATFORM_SPEED;
	}

	/** The engagement, logged once per engaged domain: the observed ratio travels with it, so the constants have a trail to tune against. */
	public boolean engaged(String domain) {
		Engagement engagement = engagement(domain);
		if (engagement == null) return false;
		if (engagedDomains.add(domain)) {
			if (engagement.platform() <= 0) {
				LOGGER.info(
						"the platform domain {} failed repeatedly; the host wire ({}) takes its traffic", domain,
						ByteFormat.formatSpeed((long) engagement.host()));
			} else {
				LOGGER.info(
						"the AutoModpack host measured {}, {}x the platform domain {} at {}; the host wire takes its traffic",
						ByteFormat.formatSpeed((long) engagement.host()),
						ratio(engagement.host(), engagement.platform()), domain,
						ByteFormat.formatSpeed((long) engagement.platform()));
			}
		}
		return true;
	}

	private record Engagement(double host, double platform) {}

	/** The engagement this domain warrants right now, null while it does not: the host measured, the domain measured, under the bar and outrun by {@link #ENGAGE_RATIO}. */
	private Engagement engagement(String domain) {
		Double host = measuredSpeed(HOST_DOMAIN);
		Double measured = measuredSpeed(domain);
		if (host == null || host <= 0 || measured == null || adequate(domain)) return null;
		if (measured > 0 && host < ENGAGE_RATIO * measured) return null;
		return new Engagement(host, measured);
	}

	private static String ratio(double host, double platform) {
		return String.format(Locale.ROOT, "%.1f", host / platform);
	}
}
