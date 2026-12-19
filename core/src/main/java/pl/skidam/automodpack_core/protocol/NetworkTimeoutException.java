package pl.skidam.automodpack_core.protocol;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Locale;

/**
 * A network phase exceeded its explicit budget. It extends {@link SocketTimeoutException} so existing unreachable-server
 * classification and user-facing timeout handling keep their meaning while exposing the phase, budget and elapsed time.
 */
public final class NetworkTimeoutException extends SocketTimeoutException {
	public enum Phase {
		DNS, CONNECT, HANDSHAKE, HEAD_SIGNATURE, PROBE_BACKSTOP, PRETRUST_OPEN
	}

	private final Phase phase;
	private final Duration budget;
	private final Duration elapsed;
	private final String peer;

	NetworkTimeoutException(Phase phase, Duration budget, Duration elapsed, String peer, String message,
			Throwable cause) {
		super(message);
		this.phase = phase;
		this.budget = budget;
		this.elapsed = elapsed;
		this.peer = peer;
		if (cause != null) initCause(cause);
	}

	public static NetworkTimeoutException expired(Phase phase, String peer, Deadline deadline) {
		return expired(phase, peer, deadline, null);
	}

	public static NetworkTimeoutException expired(Phase phase, String peer, Deadline deadline, Throwable cause) {
		Duration elapsed = deadline.elapsed();
		Duration budget = deadline.budget();
		String message = phaseName(phase) + " timed out for " + (peer == null ? "peer" : peer) + " after "
				+ format(elapsed) + " (budget " + format(budget) + ")";
		return new NetworkTimeoutException(phase, budget, elapsed, peer, message, cause);
	}

	public Phase phase() {
		return phase;
	}

	public Duration budget() {
		return budget;
	}

	public Duration elapsed() {
		return elapsed;
	}

	public String peer() {
		return peer;
	}

	private static String phaseName(Phase phase) {
		return phase.name().toLowerCase(Locale.ROOT).replace('_', ' ');
	}

	private static String format(Duration duration) {
		long millis = Math.max(0L, duration.toMillis());
		if (millis >= 1000L && millis % 1000L == 0L) return millis / 1000L + " s";
		if (millis >= 1000L) return String.format(Locale.ROOT, "%.1f s", millis / 1000.0);
		return millis + " ms";
	}
}
