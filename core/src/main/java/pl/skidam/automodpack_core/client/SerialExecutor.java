package pl.skidam.automodpack_core.client;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * One FIFO write lane on the shared background runner: tasks run in submission order, and a failed task is reported
 * to the optional failure sink without stopping the ones behind it. The caller supplies the runner, so ordered writes
 * never own a thread.
 */
public final class SerialExecutor implements Executor {
	private static final Logger LOGGER = LogManager.getLogger(SerialExecutor.class);

	private final Consumer<Runnable> background;
	private final Consumer<Throwable> onFailure;
	private final Deque<Runnable> pending = new ArrayDeque<>();
	private boolean draining;

	public SerialExecutor(Consumer<Runnable> background) {
		this(background, failure -> {});
	}

	public SerialExecutor(Consumer<Runnable> background, Consumer<Throwable> onFailure) {
		this.background = Objects.requireNonNull(background, "background runner");
		this.onFailure = Objects.requireNonNull(onFailure, "failure sink");
	}

	@Override
	public void execute(Runnable task) {
		Objects.requireNonNull(task, "task");
		synchronized (pending) {
			pending.addLast(task);
			if (draining) return;
			draining = true;
		}
		try {
			background.accept(this::drain);
		} catch (RuntimeException rejected) {
			// Leave the work queued: the next submission tries the runner again instead of losing it here.
			synchronized (pending) {
				draining = false;
			}
			LOGGER.warn("The serial write lane could not start; its queued writes wait for the next one", rejected);
		}
	}

	private void drain() {
		while (true) {
			Runnable next;
			synchronized (pending) {
				next = pending.pollFirst();
				if (next == null) {
					draining = false;
					return;
				}
			}
			try {
				next.run();
			} catch (Throwable failure) {
				LOGGER.error("A queued write failed", failure);
				reportFailure(failure);
			}
		}
	}

	private void reportFailure(Throwable failure) {
		try {
			onFailure.accept(failure);
		} catch (RuntimeException sinkFailure) {
			LOGGER.error("The serial write failure sink itself failed", sinkFailure);
		}
	}
}
