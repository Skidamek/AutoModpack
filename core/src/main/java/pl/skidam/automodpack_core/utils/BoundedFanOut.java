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

/** Runs one task per input on a few short-lived daemon threads and hands the results back in input order. */
public final class BoundedFanOut {
	private BoundedFanOut() {}

	@FunctionalInterface
	public interface Task<I, O, E extends Exception> {
		O apply(I input) throws E;
	}

	/**
	 * Applies {@code task} to every input on at most {@code workers} threads, inline when fewer than two threads would run.
	 * A started task always runs to its end, so no worker is interrupted mid-write. After the first failure the tasks not
	 * yet started are skipped, and the first failure in input order is rethrown as thrown. An interrupted caller starts
	 * no further tasks, waits for the already started tasks to finish, and gets {@link InterruptedIOException} with its
	 * interrupt flag restored.
	 */
	public static <I, O, E extends Exception> List<O> map(String threadName, int workers, List<I> inputs, Task<I, O, E> task) throws E, InterruptedIOException {
		int threads = Math.min(workers, inputs.size());
		List<O> results = new ArrayList<>(inputs.size());
		if (threads < 2) {
			for (I input : inputs) results.add(task.apply(input));
			return results;
		}
		AtomicBoolean failed = new AtomicBoolean();
		ExecutorService pool = Executors.newFixedThreadPool(threads, new CustomThreadFactoryBuilder().setNameFormat(threadName + "-%d").setDaemon(true).build());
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
			awaitTermination(pool);
			Thread.currentThread().interrupt();
			InterruptedIOException interrupted = new InterruptedIOException("Interrupted while waiting for " + threadName);
			interrupted.initCause(e);
			throw interrupted;
		} finally {
			pool.shutdown();
		}
	}

	private static void awaitTermination(ExecutorService pool) {
		while (true) {
			try {
				if (pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)) return;
			} catch (InterruptedException ignored) {
			}
		}
	}
}
