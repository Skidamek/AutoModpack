package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;

class HostValidatorCacheTest {
	@TempDir
	Path temporaryDirectory;

	@Test
	void aNonStringEntryIsSetAsideAndReadsAsEmpty() throws Exception {
		Path game = Files.createDirectories(temporaryDirectory.resolve("game"));
		ClientStorage storage = TestDataRoot.open(game, temporaryDirectory.resolve("data"));
		Path file = storage.dataLocation().layout().hostValidatorsFile();
		Files.writeString(file, "{\"k\":1}", StandardCharsets.UTF_8);

		HostValidatorCache cache = HostValidatorCache.load(storage);

		assertNull(
				cache.get(new InetSocketAddress("127.0.0.1", 25565), "modpack"),
				"a non-string value must not reach a reader");
		assertFalse(Files.exists(file), "the corrupt cache is moved aside");
		assertTrue(hasAside(file), "the corrupt cache stays as evidence next to its live path");
	}

	private static boolean hasAside(Path file) throws Exception {
		Path directory = file.getParent();
		try (var files = Files.list(directory)) {
			return files.anyMatch(
					candidate -> candidate.getFileName()
							.toString()
							.startsWith(file.getFileName() + DurableFiles.CORRUPT_ASIDE_MARKER));
		}
	}
}
