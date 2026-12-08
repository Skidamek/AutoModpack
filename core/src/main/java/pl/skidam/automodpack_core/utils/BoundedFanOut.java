package pl.skidam.automodpack_core.utils;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** Runs one task per input on a few short-lived daemon threads and hands the results back in input order. */
public final class BoundedFanOut {
	private static final Logger LOGGER = LogManager.getLogger(BoundedFanOut.class);
	// Receipt, an interrupted ObjectBatch join force over six objects drained its longest worker in 235 ms across three
	// runs; 60 s is a tripwire for a worker that ignores interrupts, not an expected drain budget.
	private static final long DEFAULT_DRAIN_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(60);

	private BoundedFanOut() {}

	@FunctionalInterface
	public interface Task<I, O, E extends Exception> {
		O apply(I input) throws E;
	}

	/**
	 * Applies {@code task} to every input on at most {@code workers} threads, inline when fewer than two threads would run.
	 * A started task always runs to its end, so no worker is interrupted mid-write. After the first failure the tasks not
	 * yet started are skipped, and the first failure in input order is rethrown as thrown. An interrupted caller starts
	 * no further tasks, waits up to 60 seconds for the already started tasks to finish, and gets
	 * {@link InterruptedIOException} with its interrupt flag restored. A worker that keeps writing past that bound fails
	 * the wait instead of hanging the caller forever.
	 */
	public static <I, O, E extends Exception> List<O> map(
			String threadName,
			int workers,
			List<I> inputs,
			Task<I, O, E> task) throws E, InterruptedIOException {
		return map(threadName, workers, inputs, task, DEFAULT_DRAIN_TIMEOUT_NANOS);
	}

	/** Same contract with an explicit drain bound, so a test can exercise the timeout without mutating process-wide state. */
	static <I, O, E extends Exception> List<O> map(
			String threadName,
			int workers,
			List<I> inputs,
			Task<I, O, E> task,
			long drainTimeoutNanos) throws E, InterruptedIOException {
		int threads = Math.min(workers, inputs.size());
		List<O> results = new ArrayList<>(inputs.size());
		if (threads < 2) {
			for (I input : inputs) results.add(task.apply(input));
			return results;
		}
		AtomicBoolean failed = new AtomicBoolean();
		ExecutorService pool = Executors.newFixedThreadPool(threads, Threads.daemon(threadName + "-%d"));
		try {
			List<Future<O>> futures = new ArrayList<>(inputs.size());
			for (I input : inputs) {
				futures.add(pool.submit(() -> {
					if (failed.get()) return null;
					try {
						return task.apply(input);
					} catch (Throwable failure) {
						failed.set(true);
						throw failure;
					}
				}));
			}
			pool.shutdown();
			Throwable first = null;
			for (Future<O> future : futures) {
				try {
					results.add(future.get());
				} catch (ExecutionException e) {
					if (first == null) first = e.getCause();
				}
			}
			if (first == null) return results;
			if (first instanceof RuntimeException runtime) throw runtime;
			if (first instanceof Error error) throw error;
			// The task declares only E, so any other checked failure is E.
			@SuppressWarnings("unchecked")
			E checked = (E) first;
			throw checked;
		} catch (InterruptedException e) {
			failed.set(true);
			pool.shutdown();
			try {
				awaitTermination(pool, threadName, e, drainTimeoutNanos);
			} finally {
				Thread.currentThread().interrupt();
			}
			InterruptedIOException interrupted = new InterruptedIOException(
					"Interrupted while waiting for " + threadName);
			interrupted.initCause(e);
			throw interrupted;
		} finally {
			pool.shutdown();
		}
	}

	private static void awaitTermination(
			ExecutorService pool,
			String threadName,
			InterruptedException interrupt,
			long timeoutNanos) throws InterruptedIOException {
		long deadline = System.nanoTime() + timeoutNanos;
		while (true) {
			try {
				long remaining = Math.max(deadline - System.nanoTime(), 0);
				if (pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)) return;
			} catch (InterruptedException ignored) {
				// Durability outranks the interrupt: keep waiting for the writes already in flight.
			}
			if (System.nanoTime() >= deadline) {
				long timeoutMillis = TimeUnit.NANOSECONDS.toMillis(timeoutNanos);
				LOGGER.error(
						"The {} pool still has running workers {} ms after its caller was interrupted; a blocked write is not being hidden",
						threadName, timeoutMillis);
				InterruptedIOException timedOut = new InterruptedIOException(
						"Interrupted while waiting for " + threadName + " and its workers did not finish within "
								+ timeoutMillis + " ms");
				timedOut.initCause(interrupt);
				throw timedOut;
			}
		}
	}
}
