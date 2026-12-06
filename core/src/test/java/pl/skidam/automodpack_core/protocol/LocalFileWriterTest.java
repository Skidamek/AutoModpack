package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Every write overload must report a local disk failure as a storage failure, never as a plain I/O error. */
class LocalFileWriterTest {
	private static final Path FULL_DEVICE = Path.of("/dev/full");

	@Test
	void wrapsSingleByteWriteFailure() throws Exception {
		try (OutputStream output = openFullDevice()) {
			assertThrows(LocalStorageException.class, () -> output.write(1));
		}
	}

	@Test
	void wrapsByteArrayWriteFailure() throws Exception {
		try (OutputStream output = openFullDevice()) {
			assertThrows(LocalStorageException.class, () -> output.write(new byte[]{1}, 0, 1));
		}
	}

	private static OutputStream openFullDevice() throws IOException {
		Assumptions.assumeTrue(Files.exists(FULL_DEVICE), "/dev/full is unavailable");
		return LocalFileWriter.openAt(FULL_DEVICE, 0);
	}
}
