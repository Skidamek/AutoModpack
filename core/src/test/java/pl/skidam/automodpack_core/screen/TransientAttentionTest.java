package pl.skidam.automodpack_core.screen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

/** Wait-episode tokens: only the newest episode owns the display, and a committed successor refuses late waits. */
class TransientAttentionTest {

	@Test
	void episodeIsCurrentUntilSuperseded() {
		TransientAttention attention = new TransientAttention();
		long token = attention.beginEpisode();
		assertTrue(attention.isCurrent(token));
		assertFalse(attention.successorCommitted());
	}

	@Test
	void staleEpisodeIsRejectedAfterSupersede() {
		TransientAttention attention = new TransientAttention();
		long first = attention.beginEpisode();
		attention.supersede();
		assertFalse(attention.isCurrent(first));
		assertFalse(attention.successorCommitted());
	}

	@Test
	void successorCommitSuppressesLateWaitScreenAndRestore() {
		TransientAttention attention = new TransientAttention();
		long token = attention.beginEpisode();
		attention.commitSuccessor();
		// The queued wait screen for the old episode must not show, and the restore must not overwrite the successor.
		assertFalse(attention.isCurrent(token));
		assertTrue(attention.successorCommitted());
	}

	@Test
	void aNewEpisodeAfterASuccessorIsLiveAgain() {
		TransientAttention attention = new TransientAttention();
		attention.beginEpisode();
		attention.commitSuccessor();
		long next = attention.beginEpisode();
		assertTrue(attention.isCurrent(next));
		assertFalse(attention.successorCommitted());
	}

	@Test
	void concurrentEpisodeStartsLeaveExactlyOneCurrentToken() throws InterruptedException {
		TransientAttention attention = new TransientAttention();
		int threads = 16;
		List<Long> tokens = new ArrayList<>();
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		for (int i = 0; i < threads; i++) {
			Thread thread = new Thread(() -> {
				try {
					start.await();
					long token = attention.beginEpisode();
					synchronized (tokens) {
						tokens.add(token);
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					done.countDown();
				}
			});
			thread.start();
		}
		start.countDown();
		done.await();
		assertEquals(threads, tokens.size());
		assertEquals(1, tokens.stream().filter(attention::isCurrent).count());
	}

	@Test
	void concurrentCommitsNeverResurrectAnOlderEpisode() throws InterruptedException {
		TransientAttention attention = new TransientAttention();
		long stale = attention.beginEpisode();
		int threads = 8;
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(threads);
		AtomicInteger failures = new AtomicInteger();
		for (int i = 0; i < threads; i++) {
			Thread thread = new Thread(() -> {
				try {
					start.await();
					attention.commitSuccessor();
					if (attention.isCurrent(stale)) failures.incrementAndGet();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} finally {
					done.countDown();
				}
			});
			thread.start();
		}
		start.countDown();
		done.await();
		assertEquals(0, failures.get());
		assertFalse(attention.isCurrent(stale));
		assertTrue(attention.successorCommitted());
	}
}
