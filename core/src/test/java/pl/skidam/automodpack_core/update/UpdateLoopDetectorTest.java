package pl.skidam.automodpack_core.update;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UpdateLoopDetectorTest {

	@TempDir
	Path tempDir;

	@Test
	void suppressesThirdRapidRestartAcrossInstances() throws IOException {
		AtomicLong now = new AtomicLong(1_000);

		assertEquals(UpdateLoopDetector.Decision.RESTART, detector(now).evaluateAndRecord("same-state").decision());
		now.addAndGet(30_000);
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector(now).evaluateAndRecord("same-state").decision());
		now.addAndGet(30_000);
		assertEquals(UpdateLoopDetector.Decision.SUPPRESS, detector(now).evaluateAndRecord("same-state").decision());
	}

	@Test
	void countsRestartsUpToTheCap() throws IOException {
		AtomicLong now = new AtomicLong(1_000);
		UpdateLoopDetector detector = detector(now);

		UpdateLoopDetector.Outcome first = detector.evaluateAndRecord("same-state");
		assertEquals(UpdateLoopDetector.Decision.RESTART, first.decision());
		assertEquals(1, first.restarts());
		assertEquals(2, first.maxRestarts());
		UpdateLoopDetector.Outcome second = detector.evaluateAndRecord("same-state");
		assertEquals(UpdateLoopDetector.Decision.RESTART, second.decision());
		assertEquals(2, second.restarts());
		UpdateLoopDetector.Outcome third = detector.evaluateAndRecord("same-state");
		assertEquals(UpdateLoopDetector.Decision.SUPPRESS, third.decision());
		assertEquals(2, third.restarts());
	}

	@Test
	void changedOrExpiredStateStartsNewSequence() throws IOException {
		AtomicLong now = new AtomicLong(1_000);
		UpdateLoopDetector detector = detector(now);

		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("first-state").decision());
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("changed-state").decision());
		now.addAndGet(60_001);
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("changed-state").decision());
	}

	@Test
	void invalidGuardFieldReadsAsAbsentAndClearSweepsTheSlot() throws IOException {
		Files.writeString(
				runtimeFile(),
				"{\"schemaVersion\":1,\"restartLoop\":{\"schemaVersion\":1,\"fingerprint\":\"\",\"allowedRestarts\":0,\"lastAllowedRestartMillis\":-1}}");

		UpdateLoopDetector detector = detector(new AtomicLong(1_000));
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("same-state").decision());
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("same-state").decision());
		detector.clear();
		assertNull(stateFiles().readRuntimeLenient().restartLoop);
		assertEquals(
				UpdateLoopDetector.Decision.RESTART,
				detector(new AtomicLong(1_000)).evaluateAndRecord("same-state").decision());
	}

	@Test
	void customPolicyWithoutWindowDoesNotExpire() throws IOException {
		AtomicLong now = new AtomicLong(1_000);

		UpdateLoopDetector detector = new UpdateLoopDetector(
				stateFiles(), UpdateLoopDetector.Slot.STUCK_TRANSACTION, now::get, 3, null);
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("stuck-transaction").decision());
		now.addAndGet(Duration.ofDays(30).toMillis());
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("stuck-transaction").decision());
		now.addAndGet(Duration.ofDays(30).toMillis());
		assertEquals(UpdateLoopDetector.Decision.RESTART, detector.evaluateAndRecord("stuck-transaction").decision());
		now.addAndGet(Duration.ofDays(30).toMillis());
		assertEquals(UpdateLoopDetector.Decision.SUPPRESS, detector.evaluateAndRecord("stuck-transaction").decision());
		assertEquals(
				UpdateLoopDetector.Decision.SUPPRESS,
				new UpdateLoopDetector(stateFiles(), UpdateLoopDetector.Slot.STUCK_TRANSACTION, now::get, 3, null)
						.evaluateAndRecord("stuck-transaction")
						.decision());
	}

	@Test
	void suppressedEventsKeepCountingWithoutExtendingTheWindow() throws IOException {
		AtomicLong now = new AtomicLong(1_000);
		detector(now).evaluateAndRecord("same-state");
		detector(now).evaluateAndRecord("same-state");
		now.addAndGet(Duration.ofMinutes(2).toMillis());
		assertEquals(1, detector(now).evaluateAndRecord("same-state").suppressed());
		assertEquals(2, detector(now).evaluateAndRecord("same-state").suppressed());
		now.addAndGet(Duration.ofMinutes(2).toMillis());
		UpdateLoopDetector.Outcome afterWindow = detector(now).evaluateAndRecord("same-state");
		assertEquals(UpdateLoopDetector.Decision.RESTART, afterWindow.decision());
		assertEquals(0, afterWindow.suppressed());
	}

	@Test
	void propagatesFailureWhenTheGuardStateCannotBeWritten() throws IOException {
		Path unwritableRuntime = tempDir.resolve("runtime-directory");
		Files.createDirectory(unwritableRuntime);
		ClientStateFiles stateFiles = new ClientStateFiles(
				tempDir.resolve("state.json"), unwritableRuntime, tempDir.resolve("mutation.lock"));
		UpdateLoopDetector detector = new UpdateLoopDetector(
				stateFiles, UpdateLoopDetector.Slot.RESTART, () -> 1_000L, 2, Duration.ofMinutes(3));

		assertThrows(IOException.class, () -> detector.evaluateAndRecord("same-state"));
	}

	private UpdateLoopDetector detector(AtomicLong now) {
		return new UpdateLoopDetector(
				stateFiles(), UpdateLoopDetector.Slot.RESTART, now::get, 2, Duration.ofMinutes(3));
	}

	private Path runtimeFile() {
		return tempDir.resolve("runtime.json");
	}

	private ClientStateFiles stateFiles() {
		return new ClientStateFiles(tempDir.resolve("state.json"), runtimeFile(), tempDir.resolve("mutation.lock"));
	}
}
