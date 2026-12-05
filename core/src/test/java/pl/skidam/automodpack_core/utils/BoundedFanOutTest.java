package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class BoundedFanOutTest {
	@Test
	void resultsComeBackInInputOrderOnAtMostTheGivenThreads() throws Exception {
		List<Integer> inputs = IntStream.range(0, 64).boxed().toList();
		Set<String> threads = ConcurrentHashMap.newKeySet();

		List<Integer> doubled = BoundedFanOut.map("FanOutTest", 3, inputs, value -> {
			threads.add(Thread.currentThread().getName());
			return value * 2;
		});

		assertEquals(inputs.stream().map(value -> value * 2).toList(), doubled);
		assertTrue(threads.size() <= 3, threads.toString());
		assertTrue(threads.stream().allMatch(name -> name.startsWith("FanOutTest-")), threads.toString());
	}

	@Test
	void oneWorkerRunsInlineOnTheCallingThread() throws Exception {
		String caller = Thread.currentThread().getName();

		List<String> names = BoundedFanOut.map("FanOutTest", 1, List.of(1, 2, 3), value -> Thread.currentThread().getName());

		assertEquals(List.of(caller, caller, caller), names);
	}

	@Test
	void theFirstFailureInInputOrderIsRethrownAsThrownAfterStartedTasksFinish() throws Exception {
		IOException early = new IOException("early");
		IOException late = new IOException("late");
		CountDownLatch earlyStarted = new CountDownLatch(1);
		CountDownLatch lateThrown = new CountDownLatch(1);
		AtomicInteger finished = new AtomicInteger();

		IOException thrown = assertThrows(IOException.class, () -> BoundedFanOut.map("FanOutTest", 2, List.of(0, 1), value -> {
			if (value == 1) {
				// A task not yet started is skipped after a failure, so input 1 fails only once input 0 is running.
				assertTrue(earlyStarted.await(10, TimeUnit.SECONDS));
				lateThrown.countDown();
				throw late;
			}
			earlyStarted.countDown();
			// Input 0 fails only after input 1 already has, so input order, not completion order, decides.
			assertTrue(lateThrown.await(10, TimeUnit.SECONDS));
			finished.incrementAndGet();
			throw early;
		}));

		assertSame(early, thrown);
		assertEquals(1, finished.get(), "the started task ran to its end before the failure surfaced");
	}

	@Test
	void tasksNotYetStartedAreSkippedAfterAFailure() {
		AtomicInteger started = new AtomicInteger();

		assertThrows(IllegalStateException.class, () -> BoundedFanOut.map("FanOutTest", 2, IntStream.range(0, 1_000).boxed().toList(), value -> {
			started.incrementAndGet();
			throw new IllegalStateException("broken");
		}));

		assertTrue(started.get() < 1_000, "started " + started.get());
	}

	@Test
	void interruptDrainsStartedTasks() throws Exception {
		CountDownLatch started = new CountDownLatch(2);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch callerDone = new CountDownLatch(1);
		AtomicInteger queuedRan = new AtomicInteger();
		AtomicReference<Throwable> thrown = new AtomicReference<>();
		AtomicBoolean callerInterrupted = new AtomicBoolean();
		AtomicBoolean startedTaskInterrupted = new AtomicBoolean();

		Thread caller = new Thread(() -> {
			try {
				BoundedFanOut.map("FanOutTest", 2, IntStream.range(0, 64).boxed().toList(), value -> {
					if (value < 2) {
						started.countDown();
						assertTrue(release.await(10, TimeUnit.SECONDS));
						if (Thread.currentThread().isInterrupted()) startedTaskInterrupted.set(true);
						return value;
					}
					queuedRan.incrementAndGet();
					return value;
				});
			} catch (Throwable failure) {
				thrown.set(failure);
				callerInterrupted.set(Thread.currentThread().isInterrupted());
			} finally {
				callerDone.countDown();
			}
		}, "FanOutCaller");
		caller.start();

		assertTrue(started.await(10, TimeUnit.SECONDS), "both workers entered their tasks");
		caller.interrupt();
		assertFalse(callerDone.await(1, TimeUnit.SECONDS), "the caller returned while its started tasks were still running");
		release.countDown();
		assertTrue(callerDone.await(10, TimeUnit.SECONDS), "the caller returned only after the started tasks finished");
		caller.join(TimeUnit.SECONDS.toMillis(10));

		assertInstanceOf(InterruptedIOException.class, thrown.get());
		assertTrue(callerInterrupted.get(), "the caller's interrupt flag is restored");
		assertFalse(startedTaskInterrupted.get(), "a started task was interrupted");
		assertEquals(0, queuedRan.get(), "a task that never started ran");
	}
}
