package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Durable replacement when the platform cannot rename atomically. */

class DurableFilesTest {

	@TempDir
	Path temporaryDirectory;

	@Test
	void nonAtomicRenameFallbackPublishesTheTemporaryWhole() throws IOException {
		Path target = Files.writeString(temporaryDirectory.resolve("target.json"), "old", StandardCharsets.UTF_8);
		Path temporary = Files
				.writeString(temporaryDirectory.resolve(".target.json.tmp"), "new", StandardCharsets.UTF_8);
		DurableFiles.replaceWithoutAtomicRename(
				temporary, target, new AtomicMoveNotSupportedException("source", "target", "simulated reason"));
		assertEquals("new", Files.readString(target, StandardCharsets.UTF_8));
		assertFalse(Files.exists(temporary));
	}
}
