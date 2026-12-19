package pl.skidam.automodpack_core.protocol;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import pl.skidam.automodpack_core.utils.Throwables;

/**
 * Arms monotonic deadlines on the one daemon client clock. A timeout completion wins over the late operation result
 * and runs the caller's abort hook before the timeout becomes visible, so blocked socket reads wake and no work leaks
 * past the verdict.
 */
final class NetworkDeadlines {
	private NetworkDeadlines() {}

	private static final class Gate {
		boolean timedOut;
		boolean finished;
	}

	static <T> CompletableFuture<T> within(
			CompletableFuture<T> work,
			Deadline deadline,
			NetworkTimeoutException.Phase phase,
			String peer,
			Runnable abort) {
		CompletableFuture<T> result = new CompletableFuture<>();
		AtomicBoolean aborted = new AtomicBoolean();
		Consumer<Throwable> runAbort = timeout -> {
			if (abort == null || !aborted.compareAndSet(false, true)) return;
			try {
				abort.run();
			} catch (RuntimeException failure) {
				if (timeout != null) timeout.addSuppressed(failure);
			}
		};
		if (deadline.expired()) {
			NetworkTimeoutException timeout = NetworkTimeoutException.expired(phase, peer, deadline);
			runAbort.accept(timeout);
			result.completeExceptionally(timeout);
			return result;
		}
		Gate gate = new Gate();
		ScheduledFuture<?> timer = DownloadClient.RETRY_SCHEDULER.schedule(() -> {
			synchronized (gate) {
				if (gate.timedOut || gate.finished) return;
				gate.timedOut = true;
			}
			NetworkTimeoutException timeout = NetworkTimeoutException.expired(phase, peer, deadline);
			runAbort.accept(timeout);
			result.completeExceptionally(timeout);
		}, deadline.remainingNanos(), TimeUnit.NANOSECONDS);
		work.whenComplete((value, error) -> {
			timer.cancel(false);
			synchronized (gate) {
				if (gate.timedOut || gate.finished) return;
				gate.finished = true;
			}
			if (error != null) result.completeExceptionally(Throwables.unwrap(error));
			else result.complete(value);
		});
		result.whenComplete((value, error) -> {
			if (result.isCancelled()) {
				timer.cancel(false);
				runAbort.accept(null);
			}
		});
		return result;
	}
}
