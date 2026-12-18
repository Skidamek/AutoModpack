package pl.skidam.automodpack_core.protocol;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What one host's answers show about compression. Every coded request offers TE, and the AutoModpack server answers
 * it with a transfer coding, so an answer coded in content instead shows a hop that dropped TE, as nginx, Caddy and
 * HAProxy do, in front of an origin that compresses. Through such a front a range arrives plain, so a large object
 * arrives faster in one coded whole take than in tiles.
 */
final class CodingLedger {
	private final AtomicBoolean droppedTe = new AtomicBoolean();

	void answer(boolean transferCoded, boolean contentCoded) {
		if (contentCoded && !transferCoded) droppedTe.set(true);
	}

	boolean wholeTakesPay() {
		return droppedTe.get();
	}
}
