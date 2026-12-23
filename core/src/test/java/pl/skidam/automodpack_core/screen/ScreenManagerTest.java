package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class ScreenManagerTest {
	@AfterEach
	void restore() {
		ScreenManager.install(new ScreenService() {
		});
	}

	@Test
	void aTaskTheGameDroppedIsQueuedAgainAndRunsOnce() throws Exception {
		AtomicInteger queued = new AtomicInteger();
		AtomicInteger ran = new AtomicInteger();
		ScreenManager.install(new ScreenService() {
			@Override
			public void clientThread(Runnable task) {
				if (queued.incrementAndGet() == 1) return;
				task.run();
				task.run();
			}
		});
		assertEquals(1, ScreenManager.callOnClientThread(ran::incrementAndGet));
		assertEquals(1, ran.get());
	}

	@Test
	void aFailingTaskFailsItsCaller() {
		IllegalStateException failure = new IllegalStateException("reload");
		ExecutionException thrown = assertThrows(
				ExecutionException.class, () -> ScreenManager.callOnClientThread(() -> {
					throw failure;
				}));
		assertSame(failure, thrown.getCause());
	}
}
