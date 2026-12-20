package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.storage.StoragePaths.HELPER_LOG_FILE;

import java.io.IOException;
import java.nio.file.Path;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.storage.GameDirectory;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.PublicationSweep;
import pl.skidam.automodpack_core.update.UpdateCommit;
import pl.skidam.automodpack_core.update.UpdateDeferredException;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateLoopDetector;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/**
 * The blocked-transaction recovery policy, shared by the game process, the helper process, and boot: how long the
 * helper retries, how long boot waits out a running helper, when deferred restarts stop and the game boots as it
 * stands, and what the player is told. The process mechanics (lease files, helper launch, restarts)
 * stay with {@link DetachedUpdateHelper}, {@link UpdateHelperMain}, and {@link ReLauncher}; this module owns only
 * the decisions and the numbers behind them.
 */
public final class UpdateRecovery {
	private static final Logger LOGGER = LogManager.getLogger(UpdateRecovery.class);

	// Receipts: in-repo, 11s of retries lost an on-access lock race. Microsoft Defender cloud block holds a file 10s by default,
	// extendable to 60s (Configure extended cloud check). Geometric 500ms→5s over 20 attempts sleeps ~82.5s, past that 60s cap
	// with slack for a local archive scan of one jar (Defender's "expensive file" log threshold is 3s; there is no documented RTP cap).
	static final int MAX_ATTEMPTS = 20;
	static final long INITIAL_BACKOFF_MILLIS = 500;
	static final long MAX_BACKOFF_MILLIS = 5_000;
	// Two deferred restarts for the same transaction id; past them each launch retries once and boots as it stands. The id is the episode; the count does not expire.
	static final int MAX_DEFERRED_RESTARTS = 2;
	// From the third launch that boots as installed, the player is told too, not only the log.
	static final int BOOTS_AS_INSTALLED_BEFORE_NOTICE = 3;

	private UpdateRecovery() {}

	static UpdateLoopDetector deferredGuard(ClientStorage storage) {
		return UpdateLoopDetector.forStuckTransaction(storage, MAX_DEFERRED_RESTARTS);
	}

	public static void clearDeferredGuard(ClientStorage storage) {
		deferredGuard(storage).clear();
	}

	/** One failed recovery attempt of a pending transaction and the policy's verdict on it; {@code bootAsIs}: stop restarting and boot what is installed without contacting the server. */
	public record RecoveryAttempt(UpdateCommit.Outcome outcome, UpdateTransaction deferred, boolean bootAsIs) {}

	/** One bounded recovery attempt against the pending transaction; IOException propagates to the caller's quarantine handling. */
	@FunctionalInterface
	public interface RecoveryRetry {
		UpdateCommit.Outcome recover() throws IOException;
	}

	/**
	 * The verdict on a failed recovery of a pending transaction: wait out a running helper and retry recovery once;
	 * otherwise evaluate the deferred-restart guard and either boot as it stands ({@code bootAsIs}) or launch a fresh
	 * helper and leave the deferral to the caller, which restarts with its own deferred text. Nothing is rolled
	 * back: a started journal keeps what it still owes and every later launch retries it, while restoring its baselines
	 * would mix generations the way only a finished apply can untangle. The returned outcome and transaction are the
	 * ones the caller finishes with.
	 */
	public static RecoveryAttempt blockedRecovery(
			ClientStorage storage,
			UpdateTransaction deferred,
			UpdateCommit.Outcome outcome,
			RecoveryRetry recover) throws IOException {
		return blockedRecovery(storage, deferred, outcome, recover, UpdateRecovery::handoffToHelper);
	}

	static RecoveryAttempt blockedRecovery(
			ClientStorage storage,
			UpdateTransaction deferred,
			UpdateCommit.Outcome outcome,
			RecoveryRetry recover,
			SelfUpdater.HelperHandoff handoff) throws IOException {
		if (DetachedUpdateHelper.awaitRunningHelper()) {
			LOGGER.info(
					"The detached update helper finished; retrying recovery of transaction {}", deferred.transactionId);
			outcome = recover.recover();
			deferred = outcome instanceof UpdateCommit.Blocked blocked ? blocked.transaction() : deferred;
			if (outcome.settled()) return new RecoveryAttempt(outcome, deferred, false);
		}
		if (outcome.status() == UpdateTransaction.Status.REPLAN_REQUIRED
				&& outcome instanceof UpdateCommit.Blocked blocked) {
			// Only a journal that never wrote anything replans, and no restart can re-approve it - only the next sync's
			// fresh review can - so it retires at once instead of being deferred-restart counted.
			UpdateJournal journal = new UpdateJournal(storage);
			UpdateJournal.Cursor pending = journal.observe();
			if (pending != null && pending.started()) {
				throw new IllegalStateException(
						"Transaction " + deferred.transactionId + " replanned after it already wrote ("
								+ pending.phase() + " in " + journal.file()
								+ "); a started journal is only ever rolled forward, so retiring it would lose the half-applied update");
			}
			Path stuckJournal = PublicationSweep.retireJournal(storage);
			clearDeferredGuard(storage);
			PreloadErrors.error(
					LOGGER,
					"The pending update {} needs a fresh review a restart cannot give ({}); retired the transaction to {}",
					deferred.transactionId, blocked.message(),
					stuckJournal == null ? "its already-retired journal" : stuckJournal.toAbsolutePath().normalize());
			return new RecoveryAttempt(outcome, deferred, true);
		}
		String blockedOn = outcome instanceof UpdateCommit.Blocked blocked
				? blocked.blockedPath() + ": " + blocked.message()
				: String.valueOf(outcome.status());
		UpdateLoopDetector.Outcome loop = deferredGuard(storage).evaluateAndRecord(deferred.transactionId);
		if (loop.decision() == UpdateLoopDetector.Decision.SUPPRESS) {
			PreloadErrors.error(
					LOGGER,
					"The modpack update {} stayed blocked after {} deferred restarts and {} launches as installed; booting as installed and retrying it on every launch; blocked on {}",
					deferred.transactionId, loop.restarts(), loop.suppressed(), blockedOn);
			if (loop.suppressed() >= BOOTS_AS_INSTALLED_BEFORE_NOTICE) {
				SessionNotices.post(
						"AutoModpack update not finished",
						"The modpack update has not finished for " + loop.suppressed()
								+ " launches, so the game runs the installed files. Close any program holding modpack files, or send AutoModpack's logs to the modpack author.");
			}
			LOGGER.error(
					"If the update keeps failing, send {} together with {} and the latest log",
					storage.transactionFile().toAbsolutePath().normalize(),
					GameDirectory.current().resolve(HELPER_LOG_FILE).toAbsolutePath().normalize());
			return new RecoveryAttempt(outcome, deferred, true);
		}
		IOException launchFailure = handoff.launch();
		if (launchFailure != null) {
			PreloadErrors.error(
					LOGGER,
					"The modpack update {} could not launch the detached update helper; booting as installed and retrying it on the next launch; blocked on {}",
					deferred.transactionId, blockedOn);
			return new RecoveryAttempt(outcome, deferred, true);
		}
		PreloadErrors.error(
				LOGGER,
				"The modpack update {} is waiting for the detached update helper to finish (deferred restart {} of {}); blocked on {}",
				deferred.transactionId, loop.restarts(), loop.maxRestarts(), blockedOn);
		return new RecoveryAttempt(outcome, deferred, false);
	}

	/**
	 * Starts the helper now, while this process is still alive. The helper waits for this PID to exit and then
	 * recovers; a shutdown hook is too late (Windows can skip it, and the JVM is already tearing down). A launch
	 * failure leaves the journal pending so the next boot retries, and is returned so a caller promising a deferred
	 * restart can fail instead; null means the helper started or one is already running.
	 */
	public static IOException handoffToHelper() {
		try {
			DetachedUpdateHelper.launch();
			return null;
		} catch (IOException launchFailure) {
			PreloadErrors.error(LOGGER, "Could not launch the detached update helper", launchFailure);
			return launchFailure;
		}
	}

	/** The single deferral report: what the helper will finish after this process exits, and the first blocked path. */
	public static void handoffToHelper(UpdateDeferredException deferred) {
		PreloadErrors.error(
				LOGGER, "The modpack update {} is waiting for the detached update helper to finish; blocked on {}: {}",
				deferred.getTransactionId(), deferred.getBlockedPath(), deferred.getMessage());
		handoffToHelper();
	}
}
