package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.StoragePaths;

/** The next boot copies a failed or killed detached helper run into latest.log, exactly once. */
class HelperRunMirrorTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aFailedRunMirrorsAtErrorOnce() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path helperLog = helperLog(game);
		write(
				helperLog,
				"[2026-01-01 00:00:00] [AutoModpack update helper] Update helper 5.0.0 starting; parent game process 42",
				"[2026-01-01 00:00:01] [AutoModpack update helper] Update recovery attempt 1 failed: status BLOCKED",
				"[2026-01-01 00:00:02] [AutoModpack update helper] Update helper gave up; the transaction stays pending",
				"[2026-01-01 00:00:02] [AutoModpack update helper] Update helper run ended after 1.0s",
				"RESULT: FAILED the pending update is still not recovered");

		try (Capture capture = Capture.attach()) {
			DetachedUpdateHelper.mirrorRecentRuns(game);

			assertEquals(1, capture.errors().size());
			assertTrue(capture.errors().get(0).contains("still not recovered"));
			assertTrue(capture.errors().get(0).contains("Update recovery attempt 1 failed"));

			capture.clear();
			DetachedUpdateHelper.mirrorRecentRuns(game);
			assertTrue(capture.errors().isEmpty());
		}
		assertEquals(1, markerCount(helperLog));
	}

	@Test
	void aRunKilledBeforeItsFooterMirrorsAtErrorOnce() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path helperLog = helperLog(game);
		write(
				helperLog,
				"[2026-01-01 00:00:00] [AutoModpack update helper] Update helper 5.0.0 starting; parent game process 42",
				"[2026-01-01 00:00:01] [AutoModpack update helper] Update recovery attempt 1 failed: status BLOCKED");

		try (Capture capture = Capture.attach()) {
			DetachedUpdateHelper.mirrorRecentRuns(game);

			assertEquals(1, capture.errors().size());
			assertTrue(capture.errors().get(0).contains("stopped before it wrote a result footer"));

			capture.clear();
			DetachedUpdateHelper.mirrorRecentRuns(game);
			assertTrue(capture.errors().isEmpty());
		}
		assertEquals(1, markerCount(helperLog));
	}

	@Test
	void aSuccessfulRunLogsNoErrorAndIsMarkedMirrored() throws Exception {
		Path game = temporaryDirectory.resolve("game");
		Path helperLog = helperLog(game);
		write(
				helperLog,
				"[2026-01-01 00:00:00] [AutoModpack update helper] Update helper 5.0.0 starting; parent game process 42",
				"[2026-01-01 00:00:01] [AutoModpack update helper] Update helper run ended after 1.0s", "RESULT: OK");

		try (Capture capture = Capture.attach()) {
			DetachedUpdateHelper.mirrorRecentRuns(game);
			assertTrue(capture.errors().isEmpty());

			DetachedUpdateHelper.mirrorRecentRuns(game);
			assertTrue(capture.errors().isEmpty());
		}
		assertEquals(1, markerCount(helperLog));
	}

	private Path helperLog(Path game) throws Exception {
		Path helperLog = game.resolve(StoragePaths.HELPER_LOG_FILE);
		Files.createDirectories(helperLog.getParent());
		return helperLog;
	}

	private static void write(Path file, String... lines) throws Exception {
		Files.writeString(
				file, String.join(System.lineSeparator(), lines) + System.lineSeparator(), StandardCharsets.UTF_8);
	}

	private static int markerCount(Path helperLog) throws Exception {
		int count = 0;
		for (String line : Files.readAllLines(helperLog, StandardCharsets.UTF_8)) {
			if (line.strip().equals(DetachedUpdateHelper.MIRROR_MARKER)) count++;
		}
		return count;
	}

	private static final class Capture extends AbstractAppender implements AutoCloseable {
		private final List<String> errors = new CopyOnWriteArrayList<>();
		private final Logger logger;

		private Capture(Logger logger) {
			super("helper-mirror-capture", null, null, true, null);
			this.logger = logger;
		}

		static Capture attach() {
			LoggerContext context = (LoggerContext) LogManager.getContext(false);
			Logger logger = context.getLogger(DetachedUpdateHelper.class.getName());
			Capture capture = new Capture(logger);
			capture.start();
			logger.addAppender(capture);
			return capture;
		}

		@Override
		public void append(LogEvent event) {
			if (event.getLevel() == Level.ERROR) errors.add(event.getMessage().getFormattedMessage());
		}

		List<String> errors() {
			return List.copyOf(errors);
		}

		void clear() {
			errors.clear();
		}

		@Override
		public void close() {
			logger.removeAppender(this);
			stop();
		}
	}
}
