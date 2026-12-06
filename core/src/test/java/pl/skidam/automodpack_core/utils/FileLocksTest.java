package pl.skidam.automodpack_core.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileLocksTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void concurrentCallersInOneJvmSerializeInsteadOfOverlapping() throws Exception {
		Path lockFile = temporaryDirectory.resolve("test.lock");
		int callers = 8;
		CyclicBarrier start = new CyclicBarrier(callers);
		int[] counter = {0};
		ExecutorService executor = Executors.newFixedThreadPool(callers);
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (int i = 0; i < callers; i++) {
				futures.add(executor.submit((Callable<Void>) () -> {
					start.await();
					return FileLocks.withLock(lockFile, () -> {
						int seen = counter[0];
						sleep(10);
						counter[0] = seen + 1;
						return null;
					});
				}));
			}
			for (Future<?> future : futures) {
				future.get();
			}
		} finally {
			executor.shutdownNow();
		}
		assertEquals(callers, counter[0]);
	}

	private static void sleep(long millis) throws IOException {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException(e);
		}
	}
}
