package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InterruptedIOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class BoundedFanOutTest {
	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	void anInterruptedCallerThrowsInsteadOfWaitingForeverForAWorkerThatIgnoresInterrupts() throws Exception {
		CountDownLatch entered = new CountDownLatch(2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch callerDone = new CountDownLatch(1);
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		AtomicBoolean callerInterrupted = new AtomicBoolean();
		BoundedFanOut.drainTimeout(200, TimeUnit.MILLISECONDS);

		Thread caller = new Thread(() -> {
			try {
				BoundedFanOut.map("FanOutStuck", 2, List.of(0, 1), value -> {
					entered.countDown();
					while (true) {
						try {
							release.await();
							return value;
						} catch (InterruptedException ignored) {
							// A blocking write ignores the interrupt too, so this worker keeps running.
						}
					}
				});
			} catch (Throwable failure) {
				thrown.set(failure);
				callerInterrupted.set(Thread.currentThread().isInterrupted());
			} finally {
				callerDone.countDown();
			}
		}, "FanOutCaller");
		caller.start();
		try {
			assertTrue(entered.await(10, TimeUnit.SECONDS), "both workers entered their tasks");
			caller.interrupt();
			assertTrue(callerDone.await(2, TimeUnit.SECONDS), "an interrupted caller must not wait forever for a worker that ignores interrupts");
		} finally {
			release.countDown();
			caller.join(TimeUnit.SECONDS.toMillis(10));
			BoundedFanOut.resetDrainTimeout();
		}

		assertInstanceOf(InterruptedIOException.class, thrown.get());
		assertTrue(callerInterrupted.get(), "the caller's interrupt flag is restored");
		assertTrue(thrown.get().getMessage().contains("FanOutStuck"), thrown.get().getMessage());
	}
}
