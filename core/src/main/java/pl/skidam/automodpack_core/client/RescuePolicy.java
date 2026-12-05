package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.DownloadScheduler;

/**
 * The one policy that lets the attached host wire take traffic away from the platform CDNs, and the one probe that gives
 * the host its first fact.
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
public final class RescuePolicy {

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

	private final DownloadScheduler scheduler;
	private final Set<String> engagedDomains = ConcurrentHashMap.newKeySet();

	public RescuePolicy(DownloadScheduler scheduler) {
		this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
	}

	/**
	 * The route order for one queued file: the host wire ahead of the candidates while this policy engages. An unmeasured
	 * host is never offered, and one adequate candidate keeps the platforms ahead at any ratio.
	 */
	public List<String> offer(List<String> platformDomains) {
		if (platformDomains.isEmpty()) return platformDomains;
		Double host = scheduler.measuredSpeed(HOST_DOMAIN);
		if (host == null) return platformDomains;
		double fastest = 0;
		boolean anyCandidate = false;
		for (String domain : platformDomains) {
			if (HOST_DOMAIN.equals(domain)) continue;
			Double measured = scheduler.measuredSpeed(domain);
			if (measured == null) return platformDomains;
			fastest = Math.max(fastest, measured);
			anyCandidate = true;
		}
		if (!anyCandidate) return platformDomains;
		if (adequate(fastest)) {
			LOGGER.debug("a platform domain measures at least {}; staying platform-first", ByteFormat.formatSpeed(ADEQUATE_PLATFORM_SPEED));
			return platformDomains;
		}
		if (host < ENGAGE_RATIO * fastest) {
			LOGGER.debug("the host measured {}, {}x the fastest platform domain at {}; staying platform-first", ByteFormat.formatSpeed(host.longValue()), ratio(host, fastest),
					ByteFormat.formatSpeed((long) fastest));
			return platformDomains;
		}
		List<String> rerouted = new ArrayList<>(platformDomains.size() + 1);
		rerouted.add(HOST_DOMAIN);
		rerouted.addAll(platformDomains);
		return rerouted;
	}

	/** Whether the host should be measured for this file: every platform candidate measured, at least one under the bar, no host sample. */
	public boolean worthProbing(List<String> platformDomains) {
		if (scheduler.measuredSpeed(HOST_DOMAIN) != null) return false;
		if (platformDomains == null || platformDomains.isEmpty()) return false;
		boolean anyInadequate = false;
		for (String domain : platformDomains) {
			if (HOST_DOMAIN.equals(domain)) continue;
			Double measured = scheduler.measuredSpeed(domain);
			if (measured == null) return false;
			if (!adequate(measured)) anyInadequate = true;
		}
		return anyInadequate;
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
		Double host = scheduler.measuredSpeed(HOST_DOMAIN);
		Double measured = scheduler.measuredSpeed(domain);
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
			settled.accept(scheduler.report(HOST_DOMAIN, received, elapsed) ? Outcome.MEASURED : Outcome.TOO_LITTLE);
		});
	}
}
