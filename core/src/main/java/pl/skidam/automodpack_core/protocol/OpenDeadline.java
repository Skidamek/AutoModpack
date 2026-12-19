package pl.skidam.automodpack_core.protocol;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import pl.skidam.automodpack_core.utils.Throwables;

/**
 * One session-open deadline: closes a late-created client on expiry, lets an interactive prompt pause the timer, and
 * settles the caller's future exactly once even when the timed-out chain finishes later.
 */
final class OpenDeadline {
	private final Deadline deadline;
	private final NetworkTimeoutException.Phase phase;
	private final String peer;
	private final boolean promptPauses;
	private final CompletableFuture<DownloadClient> result = new CompletableFuture<>();
	private final AtomicReference<DownloadClient> created = new AtomicReference<>();
	private final Object lock = new Object();
	private ScheduledFuture<?> timer;
	private boolean released;
	private boolean timedOut;

	OpenDeadline(Deadline deadline, NetworkTimeoutException.Phase phase, String peer, boolean promptPauses) {
		this.deadline = deadline;
		this.phase = phase;
		this.peer = peer;
		this.promptPauses = promptPauses;
		this.result.whenComplete((client, error) -> {
			if (result.isCancelled()) {
				synchronized (lock) {
					released = true;
					cancelTimerLocked();
				}
				closeCreated();
			}
		});
	}

	Deadline deadline() {
		return deadline;
	}

	CompletableFuture<DownloadClient> future() {
		return result;
	}

	void start() {
		synchronized (lock) {
			if (released || timedOut) return;
			timer = DownloadClient.RETRY_SCHEDULER
					.schedule(this::expire, deadline.remainingNanos(), TimeUnit.NANOSECONDS);
		}
	}

	/** Registers the constructed client; returns the timeout when the open already expired. */
	NetworkTimeoutException register(DownloadClient client) {
		created.set(client);
		synchronized (lock) {
			if (!timedOut && !result.isDone()) return null;
		}
		return timeout();
	}

	/** Called by the lane before showing the player prompt. */
	NetworkTimeoutException enterPrompt() {
		synchronized (lock) {
			if (timedOut) return timeout();
			if (!promptPauses || released) return null;
			released = true;
			cancelTimerLocked();
			return null;
		}
	}

	void settle(DownloadClient client, Throwable error) {
		boolean expired;
		synchronized (lock) {
			released = true;
			expired = timedOut;
			cancelTimerLocked();
		}
		if (expired) {
			closeCreated();
			result.completeExceptionally(timeout());
		} else if (error != null) {
			closeCreated();
			result.completeExceptionally(Throwables.unwrap(error));
		} else if (!result.complete(client)) {
			closeCreated();
		}
	}

	private void expire() {
		synchronized (lock) {
			if (released || timedOut || result.isDone()) return;
			timedOut = true;
			timer = null;
		}
		NetworkTimeoutException timeout = timeout();
		closeCreated();
		result.completeExceptionally(timeout);
	}

	private NetworkTimeoutException timeout() {
		return NetworkTimeoutException.expired(phase, peer, deadline);
	}

	private void cancelTimerLocked() {
		if (timer != null) {
			timer.cancel(false);
			timer = null;
		}
	}

	private void closeCreated() {
		DownloadClient client = created.getAndSet(null);
		if (client != null) client.close();
	}
}
