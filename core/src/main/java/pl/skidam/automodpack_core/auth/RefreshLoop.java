package pl.skidam.automodpack_core.auth;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import pl.skidam.automodpack_core.utils.Threads;

final class RefreshLoop {
	// Receipt: one stat per second over a tiny secrets file; rotation and creation land well inside a login while the IO is negligible.
	private static final long REFRESH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(1);

	private RefreshLoop() {}

	static ScheduledExecutorService start(String threadNameFormat, Runnable task) {
		ScheduledExecutorService executor = Executors
				.newSingleThreadScheduledExecutor(Threads.daemon(threadNameFormat));
		executor.scheduleWithFixedDelay(task, REFRESH_INTERVAL_MILLIS, REFRESH_INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
		return executor;
	}
}
