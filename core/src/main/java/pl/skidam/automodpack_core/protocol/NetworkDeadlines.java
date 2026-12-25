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

	static <T> CompletableFuture<T> within(
			CompletableFuture<T> work,
			Deadline deadline,
			NetworkTimeoutException.Phase phase,
			String peer,
			Runnable abort) {
		CompletableFuture<T> result = new CompletableFuture<>();
		AtomicBoolean settled = new AtomicBoolean();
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
		ScheduledFuture<?> timer = DownloadClient.RETRY_SCHEDULER.schedule(() -> {
			if (!settled.compareAndSet(false, true)) return;
			NetworkTimeoutException timeout = NetworkTimeoutException.expired(phase, peer, deadline);
			runAbort.accept(timeout);
			result.completeExceptionally(timeout);
		}, deadline.remainingNanos(), TimeUnit.NANOSECONDS);
		work.whenComplete((value, error) -> {
			timer.cancel(false);
			if (!settled.compareAndSet(false, true)) return;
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
