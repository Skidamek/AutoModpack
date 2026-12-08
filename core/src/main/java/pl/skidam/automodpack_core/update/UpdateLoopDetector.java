package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Counts repeated same-fingerprint events; after {@code maxAllowedRestarts} matches, further events are suppressed. */
public final class UpdateLoopDetector {
	private static final Logger LOGGER = LogManager.getLogger(UpdateLoopDetector.class);
	private static final int STATE_VERSION = 1;
	private static final int MAX_ALLOWED_RESTARTS = 2;
	private static final Duration RESTART_WINDOW = Duration.ofMinutes(3);

	public enum Slot {
		RESTART, STUCK_TRANSACTION
	}

	public enum Decision {
		RESTART, SUPPRESS
	}

	public record Outcome(Decision decision, int restarts, int maxRestarts, int suppressed) {}
	private final ClientStateFiles stateFiles;
	private final Slot slot;
	private final LongSupplier currentTimeMillis;
	private final int maxAllowedRestarts;
	private final Duration window;
	public static UpdateLoopDetector forRestart(ClientStorage storage) {
		return new UpdateLoopDetector(
				storage.stateFiles(), Slot.RESTART, System::currentTimeMillis, MAX_ALLOWED_RESTARTS, RESTART_WINDOW);
	}

	public static UpdateLoopDetector forStuckTransaction(ClientStorage storage, int maxAllowedRestarts) {
		return new UpdateLoopDetector(
				storage.stateFiles(), Slot.STUCK_TRANSACTION, System::currentTimeMillis, maxAllowedRestarts, null);
	}

	UpdateLoopDetector(ClientStateFiles stateFiles, Slot slot, LongSupplier currentTimeMillis, int maxAllowedRestarts,
			Duration window) {
		if (maxAllowedRestarts < 1) {
			throw new IllegalArgumentException("maxAllowedRestarts must allow at least one restart");
		}
		this.stateFiles = Objects.requireNonNull(stateFiles, "state files");
		this.slot = Objects.requireNonNull(slot, "slot");
		this.currentTimeMillis = Objects.requireNonNull(currentTimeMillis, "clock");
		this.maxAllowedRestarts = maxAllowedRestarts;
		this.window = window;
	}

	/**
	 * One same-fingerprint event: restarts is the 1-based count or the reached cap when suppressing, suppressed counts
	 * this event too, and a null or blank fingerprint counts as the first restart. A guard state that cannot be
	 * recorded throws instead of allowing a restart the next boot could not remember.
	 */
	public Outcome evaluateAndRecord(String fingerprint) throws IOException {
		if (fingerprint == null || fingerprint.isBlank()) {
			return new Outcome(Decision.RESTART, 1, maxAllowedRestarts, 0);
		}
		long now = currentTimeMillis.getAsLong();
		ClientStorageJsons.LoopGuardFields state = load();
		boolean matches = state != null && state.fingerprint.equals(fingerprint)
				&& isWithinWindow(state.lastAllowedRestartMillis, now);
		if (matches && state.allowedRestarts >= maxAllowedRestarts) {
			write(guard(fingerprint, state.allowedRestarts + 1, state.lastAllowedRestartMillis));
			return new Outcome(
					Decision.SUPPRESS, maxAllowedRestarts, maxAllowedRestarts,
					state.allowedRestarts + 1 - maxAllowedRestarts);
		}
		int allowedRestarts = matches ? state.allowedRestarts + 1 : 1;
		write(guard(fingerprint, allowedRestarts, now));
		return new Outcome(Decision.RESTART, allowedRestarts, maxAllowedRestarts, 0);
	}

	public void clear() {
		try {
			ClientStorageJsons.ClientRuntimeFields current = stateFiles.readRuntimeLenient();
			ClientStorageJsons.LoopGuardFields present = slot == Slot.RESTART ? current.restartLoop
					: current.stuckTransactionLoop;
			if (present == null) return;
			stateFiles.updateRuntime(runtime -> {
				if (slot == Slot.RESTART) runtime.restartLoop = null;
				else runtime.stuckTransactionLoop = null;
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

	private ClientStorageJsons.LoopGuardFields load() {
		ClientStorageJsons.ClientRuntimeFields runtime = stateFiles.readRuntimeLenient();
		ClientStorageJsons.LoopGuardFields fields = slot == Slot.RESTART ? runtime.restartLoop
				: runtime.stuckTransactionLoop;
		if (fields == null || fields.schemaVersion != STATE_VERSION || fields.fingerprint == null
				|| fields.fingerprint.isBlank() || fields.allowedRestarts <= 0 || fields.lastAllowedRestartMillis < 0) {
			return null;
		}
		return fields;
	}

	private void write(ClientStorageJsons.LoopGuardFields state) throws IOException {
		stateFiles.updateRuntime(runtime -> {
			if (slot == Slot.RESTART) runtime.restartLoop = state;
			else runtime.stuckTransactionLoop = state;
		});
	}

	private static ClientStorageJsons.LoopGuardFields guard(
			String fingerprint,
			int allowedRestarts,
			long lastAllowedRestartMillis) {
		ClientStorageJsons.LoopGuardFields state = new ClientStorageJsons.LoopGuardFields();
		state.schemaVersion = STATE_VERSION;
		state.fingerprint = fingerprint;
		state.allowedRestarts = allowedRestarts;
		state.lastAllowedRestartMillis = lastAllowedRestartMillis;
		return state;
	}
}
