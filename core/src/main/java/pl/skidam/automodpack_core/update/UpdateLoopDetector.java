package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.config.ConfigTools;
import pl.skidam.automodpack_core.storage.GameDirectory;

/** Counts repeated same-fingerprint events; after {@code maxAllowedRestarts} matches, further events are suppressed. */
public final class UpdateLoopDetector {
	private static final Logger LOGGER = LogManager.getLogger(UpdateLoopDetector.class);

	public enum Slot {
		STANDALONE,
		RESTART,
		STUCK_TRANSACTION
	}

	private static final int STATE_VERSION = 1;
	private static final int MAX_ALLOWED_RESTARTS = 2;
	private static final Duration RESTART_WINDOW = Duration.ofMinutes(3);
	private final Path stateFile;
	private final ClientStateFiles stateFiles;
	private final Slot slot;
	private final LongSupplier currentTimeMillis;
	private final int maxAllowedRestarts;
	private final Duration window;

	public UpdateLoopDetector() {
		this(ClientStorage.open(GameDirectory.current()).stateFiles(), Slot.RESTART, System::currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	public static UpdateLoopDetector forRestart(ClientStorage storage) {
		return new UpdateLoopDetector(storage.stateFiles(), Slot.RESTART, System::currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	public static UpdateLoopDetector forStuckTransaction(ClientStorage storage, int maxAllowedRestarts) {
		return new UpdateLoopDetector(storage.stateFiles(), Slot.STUCK_TRANSACTION, System::currentTimeMillis, maxAllowedRestarts, null);
	}

	public UpdateLoopDetector(Path stateFile) {
		this(stateFile, Slot.STANDALONE, System::currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	UpdateLoopDetector(Path stateFile, LongSupplier currentTimeMillis) {
		this(stateFile, Slot.STANDALONE, currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	/**
	 * One loop policy: after {@code maxAllowedRestarts} same-fingerprint events, everything further is suppressed.
	 * {@code window} of null means the fingerprint is the whole episode and the count does not expire.
	 */
	public UpdateLoopDetector(Path stateFile, LongSupplier currentTimeMillis, int maxAllowedRestarts, Duration window) {
		this(stateFile, Slot.STANDALONE, currentTimeMillis, maxAllowedRestarts, window);
	}

	private UpdateLoopDetector(Path stateFile, Slot slot, LongSupplier currentTimeMillis, int maxAllowedRestarts, Duration window) {
		if (maxAllowedRestarts < 1) throw new IllegalArgumentException("maxAllowedRestarts must allow at least one restart");
		if (slot != Slot.STANDALONE) throw new IllegalArgumentException("Runtime loop guards belong to the client runtime document");
		this.stateFile = stateFile;
		this.stateFiles = null;
		this.slot = slot;
		this.currentTimeMillis = currentTimeMillis;
		this.maxAllowedRestarts = maxAllowedRestarts;
		this.window = window;
	}

	private UpdateLoopDetector(ClientStateFiles stateFiles, Slot slot, LongSupplier currentTimeMillis, int maxAllowedRestarts, Duration window) {
		if (maxAllowedRestarts < 1) throw new IllegalArgumentException("maxAllowedRestarts must allow at least one restart");
		if (slot == Slot.STANDALONE) throw new IllegalArgumentException("Standalone loop state has its own document");
		this.stateFile = null;
		this.stateFiles = stateFiles;
		this.slot = slot;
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
			if (slot == Slot.STANDALONE) {
				Files.deleteIfExists(stateFile);
				return;
			}
			ClientStorageJsons.ClientRuntimeFields current = stateFiles.readRuntimeLenient();
			if (slot == Slot.RESTART ? current.restartLoop == null : current.stuckTransactionLoop == null) return;
			stateFiles.updateRuntime(runtime -> {
				if (slot == Slot.RESTART) runtime.restartLoop = null;
				else if (slot == Slot.STUCK_TRANSACTION) runtime.stuckTransactionLoop = null;
			});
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
		if (slot != Slot.STANDALONE) {
			ClientStorageJsons.ClientRuntimeFields runtime = stateFiles.readRuntimeLenient();
			ClientStorageJsons.LoopGuardFields fields = slot == Slot.RESTART ? runtime.restartLoop : runtime.stuckTransactionLoop;
			if (fields == null || fields.schemaVersion != STATE_VERSION || fields.fingerprint == null || fields.fingerprint.isBlank() || fields.allowedRestarts <= 0
					|| fields.lastAllowedRestartMillis < 0)
				return null;
			return new State(fields.fingerprint, fields.allowedRestarts, fields.lastAllowedRestartMillis);
		}
		return ConfigTools.readState(stateFile, State.class, "Restart-loop state", state -> {
			if (!isValid(state)) throw new IllegalArgumentException("Restart-loop state is invalid");
			return state;
		}).orElse(null);
	}

	private void write(State state) {
		try {
			if (slot != Slot.STANDALONE) {
				ClientStorageJsons.LoopGuardFields fields = new ClientStorageJsons.LoopGuardFields();
				fields.schemaVersion = STATE_VERSION;
				fields.fingerprint = state.fingerprint;
				fields.allowedRestarts = state.allowedRestarts;
				fields.lastAllowedRestartMillis = state.lastAllowedRestartMillis;
				stateFiles.updateRuntime(runtime -> {
					if (slot == Slot.RESTART) runtime.restartLoop = fields;
					else if (slot == Slot.STUCK_TRANSACTION) runtime.stuckTransactionLoop = fields;
				});
				return;
			}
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

	/** Durable Gson type: a no-arg constructor and plain fields, so a stored schema version is read, never a constant inlined over it. */
	private static final class State {
		private int schemaVersion = STATE_VERSION;
		private String fingerprint;
		private int allowedRestarts;
		private long lastAllowedRestartMillis;

		private State() {}

		private State(String fingerprint, int allowedRestarts, long lastAllowedRestartMillis) {
			this.fingerprint = fingerprint;
			this.allowedRestarts = allowedRestarts;
			this.lastAllowedRestartMillis = lastAllowedRestartMillis;
		}
	}
}
