package pl.skidam.automodpack_core.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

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

	@Test
	void moveCreateOnlyFallsBackWhenAtomicMoveIsUnsupportedAndRefusesExistingTarget() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("src.tmp"), "new", StandardCharsets.UTF_8);
		Path target = temporaryDirectory.resolve("dest.bin");
		DurableFiles.MoveOperation previous = DurableFiles.moveOperation;
		DurableFiles.moveOperation = (src, dst, options) -> {
			if (Arrays.asList(options).contains(StandardCopyOption.ATOMIC_MOVE)) {
				throw new AtomicMoveNotSupportedException(src.toString(), dst.toString(), "simulated");
			}
			Files.move(src, dst, options);
		};
		try {
			DurableFiles.moveCreateOnly(source, target);
			assertEquals("new", Files.readString(target, StandardCharsets.UTF_8));
			assertFalse(Files.exists(source));

			Path second = Files.writeString(temporaryDirectory.resolve("src2.tmp"), "other", StandardCharsets.UTF_8);
			assertThrows(FileAlreadyExistsException.class, () -> DurableFiles.moveCreateOnly(second, target));
			assertEquals("new", Files.readString(target, StandardCharsets.UTF_8));
		} finally {
			DurableFiles.moveOperation = previous;
		}
	}

	@Test
	void tryHardLinkReportsLinkedAndExists() throws IOException {
		Path source = Files.writeString(temporaryDirectory.resolve("object.bin"), "data", StandardCharsets.UTF_8);
		Path link = temporaryDirectory.resolve("link.bin");
		DurableFiles.LinkOutcome first = DurableFiles.tryHardLink(link, source);
		if (first == DurableFiles.LinkOutcome.LINKED) {
			assertEquals(DurableFiles.LinkOutcome.EXISTS, DurableFiles.tryHardLink(link, source));
		}
	}
}
