package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.utils.ByteFormat;

/**
 * The one policy that picks where a queued file's bytes come from: the source-domain choice from measured speeds, the
 * rescue that lets the attached host wire take traffic away from the platform CDNs, and the one probe that gives the
 * host its first fact.
 *
 * <p>
 * The engage test is a ratio, never a byte rate, so the client's link, the CDN's and the attempts sharing them cancel
 * out. A platform domain at the adequacy bar needs no rescue; an unmeasured domain is never outrun. The probes take one
 * far tile from an object the platform is already sending, so neither side sends the same bytes and a host take is never
 * charged. A tile rather than a sample window, because a bounded take measures TCP slow start, whose low bias leaves the
 * rescue off - the safe direction.
 *
 * <p>
 * A sample expires 60 seconds after it was taken. The host is measured only while it has no live sample, when every
 * platform candidate is measured and at least one is under the bar, so a platform already at the bar is never disturbed.
 * A host that would not answer while its object was still there is not asked again for that run; a take its object
 * finished under is neither.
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
	// bar that a steady platform delivery of 10 MiB/s is broadband-class (a 1 GB file in ~102 s; real packs run 100 MB
	// to 4 GB). What it is not: a claim about any one player's link - a domain below the bar still has to lose the ratio
	// above to be rescued, and every verdict logs observed speeds so field reports can re-derive the bar like ENGAGE_RATIO.
	private static final long ADEQUATE_PLATFORM_SPEED = 10L * 1024 * 1024;

	// How strongly a fresh sample replaces the previous estimate: speed = factor * sample + (1 - factor) * previous.
	private static final double EWMA_FACTOR = 0.5;

	// Optimistic seed for never-measured sources, generous so unknown sources attract work and get measured.
	private static final double DEFAULT_SPEED_BYTES_PER_SECOND = 5.0 * 1024.0 * 1024.0;

	// A domain unsampled for this long counts as unmeasured everywhere, the same cadence as HTTP_IDLE_REAP_SECONDS.
	public static final long SAMPLE_STALE_NANOS = TimeUnit.SECONDS.toNanos(NetUtils.HTTP_IDLE_REAP_SECONDS);

	// The floor on a domain's accumulated evidence: a handful of bytes over microseconds claims a rate no link has, and
	// one such estimate can send the whole run down the wrong path, so windows accumulate until they can be trusted.
	public static final long MIN_SAMPLE_BYTES = 40 * 1024;

	private final Map<String, DomainState> states = new HashMap<>();
	private final LongSupplier nanoClock;
	private final Set<String> engagedDomains = ConcurrentHashMap.newKeySet();
	private double bestSpeedObserved = 0;

	private static final class DomainState {
		// NaN until the first real measurement lands in it: a state that never carried a sample must not read as one.
		double speed = Double.NaN;
		long lastSampleNanos;
		long pendingBytes;
		long pendingNanos;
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

	/** One read of the candidate set: every platform domain's live sample, the fastest, and whether any is under the adequacy bar. */
	private record Assessment(Double host, double fastest, boolean allMeasured, boolean anyInadequate) {}

	private Assessment assess(List<String> platformDomains) {
		Double host = measuredSpeed(HOST_DOMAIN);
		double fastest = 0;
		boolean anyInadequate = false;
		for (String domain : platformDomains) {
			if (HOST_DOMAIN.equals(domain)) continue;
			Double measured = measuredSpeed(domain);
			if (measured == null) return new Assessment(host, fastest, false, anyInadequate);
			fastest = Math.max(fastest, measured);
			if (!adequate(measured)) anyInadequate = true;
		}
		return new Assessment(host, fastest, true, anyInadequate);
	}

	/**
	 * The route order for one queued file: the host wire ahead of the candidates while this policy engages. An unmeasured
	 * host is never offered, and one adequate candidate keeps the platforms ahead at any ratio.
	 */
	public List<String> offer(List<String> platformDomains) {
		if (platformDomains.isEmpty()) return platformDomains;
		Assessment assessment = assess(platformDomains);
		if (!assessment.allMeasured() || assessment.host() == null) return platformDomains;
		if (adequate(assessment.fastest())) {
			LOGGER.debug("a platform domain measures at least {}; staying platform-first", ByteFormat.formatSpeed(ADEQUATE_PLATFORM_SPEED));
			return platformDomains;
		}
		if (assessment.host() < ENGAGE_RATIO * assessment.fastest()) {
			LOGGER.debug("the host measured {}, {}x the fastest platform domain at {}; staying platform-first", ByteFormat.formatSpeed(assessment.host().longValue()),
					ratio(assessment.host(), assessment.fastest()), ByteFormat.formatSpeed((long) assessment.fastest()));
			return platformDomains;
		}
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

	/** Whether a platform delivering at this rate already does the job, so no rescue is owed it however much faster the host reads. */
	public boolean adequate(double bytesPerSecond) {
		return bytesPerSecond >= ADEQUATE_PLATFORM_SPEED;
	}

	/** The engagement, logged once per engaged domain: the observed ratio travels with it, so the constants have a trail to tune against. */
	public boolean engaged(String domain) {
		Engagement engagement = engagement(domain);
		if (engagement == null) return false;
		if (engagedDomains.add(domain)) {
			LOGGER.info("the AutoModpack host measured {}, {}x the platform domain {} at {}; the host wire takes its traffic", ByteFormat.formatSpeed((long) engagement.host()),
					ratio(engagement.host(), engagement.platform()), domain, ByteFormat.formatSpeed((long) engagement.platform()));
		}
		return true;
	}

	private record Engagement(double host, double platform) {}

	/** The engagement this domain warrants right now, null while it does not: the host measured, the domain measured, under the bar and outrun by {@link #ENGAGE_RATIO}. */
	private Engagement engagement(String domain) {
		Double host = measuredSpeed(HOST_DOMAIN);
		Double measured = measuredSpeed(domain);
		if (host == null || measured == null || adequate(measured) || host < ENGAGE_RATIO * measured) return null;
		return new Engagement(host, measured);
	}

	private static String ratio(double host, double platform) {
		return String.format(Locale.ROOT, "%.1f", host / platform);
	}

	/** What one probe established. */
	public enum Outcome {
		MEASURED,
		TOO_LITTLE,
		OBJECT_FINISHED,
		UNREACHABLE
	}

	/** The last tile the platform has not reached and nobody has filled, or -1 when there is none. */
	public static long takeableTile(Path sliceDirectory, long fileSize) throws IOException {
		if (fileSize <= NetUtils.WIRE_CHUNK_BYTES) return -1;
		long frontier = PartialResume.nextByte(sliceDirectory, fileSize);
		for (long start = (fileSize - 1) / NetUtils.WIRE_CHUNK_BYTES * (long) NetUtils.WIRE_CHUNK_BYTES; start >= frontier; start -= NetUtils.WIRE_CHUNK_BYTES) {
			if (PartialResume.presentLength(PartialResume.sliceFile(sliceDirectory, start), PartialResume.sliceLength(start, fileSize)) > 0) continue;
			return start;
		}
		return -1;
	}

	/** Takes one far tile and reports its rate as the host's speed. Nothing here cancels, requeues or charges. */
	public void probe(HostTiles tiles, Path sliceDirectory, QueuedDownload task, long tileStart, Consumer<Outcome> settled) {
		AtomicLong bytes = new AtomicLong();
		AtomicLong firstByteNanos = new AtomicLong();
		tiles.downloadTile(task.sha1.getBytes(StandardCharsets.UTF_8), sliceDirectory, task.fileSize, tileStart, chunk -> {
			// Anchored at the first byte like every other sample: reaching the bytes is the transport's cost, not their rate.
			firstByteNanos.compareAndSet(0, System.nanoTime());
			bytes.addAndGet(chunk);
		}).whenComplete((result, error) -> {
			long received = bytes.get();
			long elapsed = System.nanoTime() - firstByteNanos.get();
			if (error != null || received <= 0 || elapsed <= 0) {
				settled.accept(Files.isDirectory(sliceDirectory) ? Outcome.UNREACHABLE : Outcome.OBJECT_FINISHED);
				return;
			}
			settled.accept(report(HOST_DOMAIN, received, elapsed) ? Outcome.MEASURED : Outcome.TOO_LITTLE);
		});
	}
}
