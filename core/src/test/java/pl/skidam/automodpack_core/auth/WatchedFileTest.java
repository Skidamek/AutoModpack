package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WatchedFileTest {
	@Test
	void aThrowingRefreshLogsAndKeepsRunning(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("secret"), "one");
		AtomicInteger reads = new AtomicInteger();
		CountDownLatch secondRead = new CountDownLatch(2);
		WatchedFile<String> watched = new WatchedFile<>(file, "the test secret", "AutoModpack Test Refresher #%d", "") {
			@Override
			protected String read() {
				secondRead.countDown();
				if (reads.incrementAndGet() == 1) throw new AssertionError("simulated refresh failure");
				return "read";
			}
		};
		watched.startRefresher();
		try {
			assertTrue(secondRead.await(5, TimeUnit.SECONDS), "the refresh loop stopped after its task threw");
			synchronized (watched) {
				assertEquals("read", watched.value());
			}
		} finally {
			watched.stopRefresher();
		}
	}

	@Test
	void aWriteThatRacesTheReadIsPickedUpByTheNextPass(@TempDir Path directory) throws Exception {
		Path file = Files.writeString(directory.resolve("secret"), "old");
		WatchedFile<String> watched = new WatchedFile<>(file, "the test secret", "AutoModpack Test Refresher #%d", "") {
			@Override
			protected String read() throws IOException {
				String content = Files.readString(file);
				if (content.equals("old")) Files.writeString(file, "revoked");
				return content;
			}
		};
		watched.refresh();
		assertEquals("old", watched.value());
		watched.refresh();
		assertEquals("revoked", watched.value());
	}
}
