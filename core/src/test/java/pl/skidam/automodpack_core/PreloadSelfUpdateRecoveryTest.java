package pl.skidam.automodpack_core;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.SelfUpdateSwap;

class PreloadSelfUpdateRecoveryTest {
	@TempDir
	Path gameDirectory;

	@Test
	void aLockedRetireKeepsTheRecordAndRequestsTheHelper() throws Exception {
		Path record = gameDirectory.resolve(StoragePaths.SELF_UPDATE_FILE);
		Files.createDirectories(record.getParent());
		Files.writeString(record, "pending");
		AtomicInteger handoffs = new AtomicInteger();

		assertDoesNotThrow(
				() -> Preload.recoverPendingSelfUpdate(
						gameDirectory, null, (directory, dataLocation) -> SelfUpdateSwap.Recovery.RETIRE_LOCKED,
						handoffs::incrementAndGet));

		assertEquals(1, handoffs.get());
		assertTrue(Files.exists(record));
	}

	@Test
	void anyOtherRecoveryFailureStillFailsTheBoot() throws Exception {
		IOException failure = new IOException("boom");

		IllegalStateException thrown = assertThrows(
				IllegalStateException.class,
				() -> Preload.recoverPendingSelfUpdate(gameDirectory, null, (directory, dataLocation) -> {
					throw failure;
				}, () -> fail("no helper handoff for a real failure")));

		assertSame(failure, thrown.getCause());
	}
}
