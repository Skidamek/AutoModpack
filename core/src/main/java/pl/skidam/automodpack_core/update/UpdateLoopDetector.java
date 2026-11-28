package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.storage.GameDirectory;

/** Counts repeated same-fingerprint events; after {@code maxAllowedRestarts} matches, further events are suppressed. */
public final class UpdateLoopDetector {
	private static final Logger LOGGER = LogManager.getLogger(UpdateLoopDetector.class);

	private static final int STATE_VERSION = 1;
	private static final int MAX_ALLOWED_RESTARTS = 2;
	private static final Duration RESTART_WINDOW = Duration.ofMinutes(3);
	private final Path stateFile;
	private final LongSupplier currentTimeMillis;
	private final int maxAllowedRestarts;
	private final Duration window;

	public UpdateLoopDetector() {
		this(ClientStorage.open(GameDirectory.current()).restartLoopStateFile(), System::currentTimeMillis);
	}

	public UpdateLoopDetector(Path stateFile) {
		this(stateFile, System::currentTimeMillis);
	}

	UpdateLoopDetector(Path stateFile, LongSupplier currentTimeMillis) {
		this(stateFile, currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	/**
	 * One loop policy: after {@code maxAllowedRestarts} same-fingerprint events, everything further is suppressed.
	 * {@code window} of null means the fingerprint is the whole episode and the count does not expire.
	 */
	public UpdateLoopDetector(Path stateFile, LongSupplier currentTimeMillis, int maxAllowedRestarts, Duration window) {
		if (maxAllowedRestarts < 1) throw new IllegalArgumentException("maxAllowedRestarts must allow at least one restart");
		this.stateFile = stateFile;
		this.currentTimeMillis = currentTimeMillis;
		this.maxAllowedRestarts = maxAllowedRestarts;
		this.window = window;
	}

	/**
	 * One same-fingerprint event. {@code restarts} is the 1-based count the event recorded, or the reached cap
	 * when the decision is SUPPRESS, and {@code suppressed} counts the suppressed events so far, this one included.
	 * A null or blank fingerprint counts as the first restart.
	 */
	public Outcome evaluateAndRecord(String fingerprint) throws IOException {
		if (fingerprint == null || fingerprint.isBlank()) return new Outcome(Decision.RESTART, 1, maxAllowedRestarts, 0);

		long now = currentTimeMillis.getAsLong();
		State state = load();
		boolean matches = state != null && state.fingerprint.equals(fingerprint) && isWithinWindow(state.lastAllowedRestartMillis, now);

		if (matches && state.allowedRestarts >= maxAllowedRestarts) {
			// The persisted count keeps counting suppressed events; the window still runs from the last allowed restart.
			write(new State(fingerprint, state.allowedRestarts + 1, state.lastAllowedRestartMillis));
			return new Outcome(Decision.SUPPRESS, maxAllowedRestarts, maxAllowedRestarts, state.allowedRestarts + 1 - maxAllowedRestarts);
		}

		int allowedRestarts = matches ? state.allowedRestarts + 1 : 1;
		write(new State(fingerprint, allowedRestarts, now));
		return new Outcome(Decision.RESTART, allowedRestarts, maxAllowedRestarts, 0);
	}

	public void clear() {
		try {
			Files.deleteIfExists(stateFile);
		} catch (Exception e) {
			LOGGER.warn("Failed to clear restart-loop state", e);
		}
	}

	private boolean isWithinWindow(long previousTimestamp, long now) {
		if (window == null) return true;
		long elapsed = now - previousTimestamp;
		return elapsed >= 0 && elapsed <= window.toMillis();
	}

	/** The persisted suppression state, or null when none is persisted; unusable content is set aside as evidence and reads as absent. */
	private State load() throws IOException {
		return ConfigTools.readState(stateFile, State.class, "Restart-loop state", state -> {
			if (!isValid(state)) throw new IllegalArgumentException("Restart-loop state is invalid");
			return state;
		}).orElse(null);
	}

	private void write(State state) {
		try {
			ConfigTools.writeAtomic(stateFile, state);
		} catch (Exception e) {
			LOGGER.warn("Failed to save restart-loop state; allowing restart", e);
		}
	}

	private static boolean isValid(State state) {
		return state != null && state.schemaVersion == STATE_VERSION && state.fingerprint != null && !state.fingerprint.isBlank() && state.allowedRestarts > 0 && state.lastAllowedRestartMillis >= 0;
	}

	public enum Decision {
		RESTART, SUPPRESS
	}

	public record Outcome(Decision decision, int restarts, int maxRestarts, int suppressed) {}

	private static final class State {
		private final int schemaVersion = STATE_VERSION;
		private final String fingerprint;
		private final int allowedRestarts;
		private final long lastAllowedRestartMillis;

		private State(String fingerprint, int allowedRestarts, long lastAllowedRestartMillis) {
			this.fingerprint = fingerprint;
			this.allowedRestarts = allowedRestarts;
			this.lastAllowedRestartMillis = lastAllowedRestartMillis;
		}
	}
}
