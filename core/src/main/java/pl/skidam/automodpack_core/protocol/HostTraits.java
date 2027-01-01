package pl.skidam.automodpack_core.protocol;

import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * What one host's answers have shown about it, and the one rule for whether an object is asked for in tiles or whole.
 * The lanes record what they see and the transfers read it, so no request asks again for what the host cannot do.
 */
final class HostTraits {
	private static final Logger LOGGER = LogManager.getLogger(HostTraits.class);

	private final String host;
	private final AtomicBoolean codesOnlyWhole = new AtomicBoolean();
	private final AtomicBoolean rangesUnusable = new AtomicBoolean();
	private final AtomicBoolean answersOncePerLane = new AtomicBoolean();

	HostTraits(String host) {
		this.host = host;
	}

	/**
	 * Every request offers TE, and the AutoModpack server answers it with a transfer coding. An answer coded in content
	 * instead comes from a static host or a hop that dropped TE, as nginx, Caddy and HAProxy do: whole bodies are
	 * compressed there and ranges are not.
	 */
	void answered(boolean transferCoded, boolean contentCoded) {
		if (contentCoded && !transferCoded && codesOnlyWhole.compareAndSet(false, true)) {
			LOGGER.info("Host {} compresses whole answers but not ranges; large objects download whole", host);
		}
	}

	/** A ranged request was answered with something no slice can be written from. */
	void rangeWasUnusable() {
		if (rangesUnusable.compareAndSet(false, true)) {
			LOGGER.info("Host {} does not serve usable ranges; every object downloads whole", host);
		}
	}

	/** A lane ended after its first answer, so requests pipelined behind one are only sent to be sent again. */
	void laneAnsweredOnce() {
		if (answersOncePerLane.compareAndSet(false, true)) {
			LOGGER.info("Host {} ends a connection after one answer; asking for one thing per connection", host);
		}
	}

	/** A lane that answers twice disproves {@link #laneAnsweredOnce}, which one broken connection can suggest too. */
	void laneAnswered(int answers) {
		if (answers == 2) answersOncePerLane.set(false);
	}

	boolean answersOncePerLane() {
		return answersOncePerLane.get();
	}

	boolean rangesUnusable() {
		return rangesUnusable.get();
	}

	/**
	 * Whether an object comes in one plain GET instead of tiles: always when ranges are unusable, and for a large object
	 * with nothing {@code stored} yet when only whole answers are compressed, because a whole take restarts from zero.
	 * Receipt (netem, HAProxy in front, 170 MiB of real jars, 2026-12-18): whole took 11 to 17% less time than plain
	 * tiles at 20 to 250 ms and 2 to 1000 Mbit, and tied at 250 ms and 100 Mbit.
	 */
	boolean takesWhole(long fileSize, long stored) {
		return rangesUnusable.get() || codesOnlyWhole.get() && stored == 0 && fileSize > NetUtils.WIRE_CHUNK_BYTES;
	}
}
