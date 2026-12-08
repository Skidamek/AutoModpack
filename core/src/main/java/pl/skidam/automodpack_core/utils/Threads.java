package pl.skidam.automodpack_core.utils;

import java.util.Locale;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

public final class Threads {
	private Threads() {}

	public static ThreadFactory daemon(String nameFormat) {
		return factory(nameFormat, true);
	}

	public static ThreadFactory factory(String nameFormat, boolean daemon) {
		AtomicInteger threadNumber = new AtomicInteger(1);
		return runnable -> {
			Thread thread = new Thread(runnable);
			if (nameFormat != null) {
				thread.setName(String.format(Locale.ROOT, nameFormat, threadNumber.getAndIncrement()));
			}
			thread.setDaemon(daemon);
			// A fresh thread inherits the creating thread's priority; pin every worker back to the default.
			thread.setPriority(Thread.NORM_PRIORITY);
			return thread;
		};
	}
}
