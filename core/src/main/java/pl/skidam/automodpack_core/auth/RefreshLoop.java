package pl.skidam.automodpack_core.auth;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.Threads;

final class RefreshLoop {
	private static final Logger LOGGER = LogManager.getLogger(RefreshLoop.class);
	// Receipt: one stat per second over a tiny secrets file; rotation and creation land well inside a login while the IO is negligible.
	private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

	private RefreshLoop() {}

	static ScheduledExecutorService start(String threadNameFormat, Runnable task) {
		ScheduledExecutorService executor = Executors
				.newSingleThreadScheduledExecutor(Threads.daemon(threadNameFormat));
		executor.scheduleWithFixedDelay(
				guarded(task), REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
		return executor;
	}

	private static Runnable guarded(Runnable task) {
		return () -> {
			try {
				task.run();
			} catch (Throwable thrown) {
				LOGGER.error("Refresh task threw; the loop keeps running", thrown);
			}
		};
	}
}
