package pl.skidam.automodpack_core.screen;

/**
 * The wait-episode state machine behind a transient screen: a Preparing/Download screen owns the player's attention
 * from the moment one is asked for until another screen takes over. Each episode gets a token, and only the newest
 * token may show the wait screen, so a queued display that lands after the flow moved on is dropped. A successor
 * screen retires the episode harder: it also refuses the late restore back to the parent, because the player already
 * has a real screen. Pure and thread-safe; the caller owns the screens.
 */
public final class TransientAttention {
	// One monitor, not separate atomics: begin, supersede, and commit are composite transitions, and only a linear
	// order keeps a late wait screen from outliving its episode.
	private long generation;
	private boolean successorCommitted;

	/** Starts a wait episode and returns its token; the token stays current until any transition supersedes it. */
	public synchronized long beginEpisode() {
		successorCommitted = false;
		return ++generation;
	}

	/** Whether this episode token still owns the display; a stale token must not show its wait screen. */
	public synchronized boolean isCurrent(long token) {
		return generation == token;
	}

	/** Ends the episode without a successor, so a queued wait screen for it is refused. */
	public synchronized void supersede() {
		generation++;
	}

	/** Ends the episode with a successor screen taking over: queued wait screens and the restore are both refused. */
	public synchronized void commitSuccessor() {
		generation++;
		successorCommitted = true;
	}

	/** Whether a successor already took the display; a wait episode must not restore over it. */
	public synchronized boolean successorCommitted() {
		return successorCommitted;
	}
}
