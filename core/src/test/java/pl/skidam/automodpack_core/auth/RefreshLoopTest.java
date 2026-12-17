package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class RefreshLoopTest {
	@Test
	void aThrowingRefreshTaskLogsAndKeepsRunning() throws Exception {
		AtomicInteger runs = new AtomicInteger();
		CountDownLatch secondRun = new CountDownLatch(2);
		ScheduledExecutorService executor = RefreshLoop.start("AutoModpack Test Refresher #%d", () -> {
			int run = runs.incrementAndGet();
			secondRun.countDown();
			if (run == 1) throw new IllegalStateException("simulated refresh failure");
		});
		try {
			assertTrue(secondRun.await(5, TimeUnit.SECONDS), "the refresh loop stopped after its task threw");
			assertTrue(runs.get() >= 2, "the refresh task was not scheduled again");
		} finally {
			executor.shutdownNow();
		}
	}
}
