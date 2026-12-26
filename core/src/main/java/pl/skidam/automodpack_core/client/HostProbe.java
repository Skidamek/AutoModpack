package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.RoutePolicy.HOST_DOMAIN;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.client.QueuedDownload.Route;
import pl.skidam.automodpack_core.protocol.HostTiles;

/** The host's first fact when {@link RoutePolicy} has none: one bounded tile of a file the platform is already sending, thrown away and never charged. */
final class HostProbe {
	private static final Logger LOGGER = LogManager.getLogger(HostProbe.class);

	private final RoutePolicy route;
	/** One probe at a time: the flag is what keeps a burst of settle-driven passes from borrowing a file each. */
	private boolean probing;
	/** Set when the host refused to answer a probe, so the run stops asking; the failure ladder still routes to it. */
	private boolean unreachable;

	HostProbe(RoutePolicy route) {
		this.route = route;
	}

	/** Measures the host if a platform transfer in flight makes that worth it; {@code settled} runs once the answer is in. */
	void run(HostTiles tiles, List<QueuedDownload> platformInFlight, Runnable settled) {
		QueuedDownload probed;
		synchronized (this) {
			if (unreachable || probing) return;
			probed = candidate(route, platformInFlight);
			if (probed == null) return;
			probing = true;
		}
		LOGGER.debug("[download] measuring the host wire with the first tile of {}", probed.name);
		measure(route, tiles, probed, outcome -> {
			synchronized (this) {
				probing = false;
				if (outcome == Outcome.UNREACHABLE) unreachable = true;
			}
			if (outcome == Outcome.MEASURED) {
				LOGGER.info("[download] The host wire measured {}", route.measuredSpeed(HOST_DOMAIN));
			}
			settled.run();
		});
	}

	/** What one probe established. */
	enum Outcome {
		MEASURED, TOO_LITTLE, UNREACHABLE
	}

	/**
	 * Takes one tile of an object the platform is already sending and reports its rate as the host's speed. Nothing here
	 * writes a file, or cancels, requeues or charges a platform attempt.
	 */
	static void measure(RoutePolicy route, HostTiles tiles, QueuedDownload task, Consumer<Outcome> settled) {
		AtomicLong bytes = new AtomicLong();
		AtomicLong firstByteNanos = new AtomicLong();
		tiles.measureTile(task.sha1.getBytes(StandardCharsets.UTF_8), task.fileSize, chunk -> {
			// Anchored at the first byte like every other sample: reaching the bytes is the transport's cost, not their rate.
			firstByteNanos.compareAndSet(0, System.nanoTime());
			bytes.addAndGet(chunk);
		}).whenComplete((nothing, error) -> {
			long received = bytes.get();
			long elapsed = System.nanoTime() - firstByteNanos.get();
			if (error != null || received <= 0 || elapsed <= 0) {
				settled.accept(Outcome.UNREACHABLE);
				return;
			}
			settled.accept(route.report(HOST_DOMAIN, received, elapsed, 1) ? Outcome.MEASURED : Outcome.TOO_LITTLE);
		});
	}

	/** The first platform transfer worth comparing with the host and large enough for one tile to be a real sample. */
	static QueuedDownload candidate(RoutePolicy route, List<QueuedDownload> platformInFlight) {
		for (QueuedDownload task : platformInFlight) {
			if (task.route == Route.PLATFORM && task.fileSize >= RoutePolicy.MIN_SAMPLE_BYTES
					&& route.worthProbing(task.domains)) {
				return task;
			}
		}
		return null;
	}
}
