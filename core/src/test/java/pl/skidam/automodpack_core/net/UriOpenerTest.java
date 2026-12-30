package pl.skidam.automodpack_core.net;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class UriOpenerTest {
	@Test
	@DisabledOnOs(OS.WINDOWS)
	void anOpenerThatWarnsBeforeOpeningStillOpens(@TempDir Path directory) throws Exception {
		// GameMode's preload writes to stderr first. The pause lets a parent that closes the pipes do so before the write.
		Path opened = directory.resolve("opened");
		String script = "sleep 0.2; echo gamemodeauto: >&2; echo note; : > \"$0\"";
		assertTrue(UriOpener.launch(List.of("sh", "-c", script, opened.toString())).get(10, TimeUnit.SECONDS));
		assertTrue(Files.exists(opened));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void anOpenerThatFailsIsReported() throws Exception {
		assertFalse(UriOpener.launch(List.of("sh", "-c", "exit 3")).get(10, TimeUnit.SECONDS));
	}

	@Test
	void aMissingOpenerIsReported() throws Exception {
		assertFalse(UriOpener.launch(List.of("automodpack-no-such-opener")).get(10, TimeUnit.SECONDS));
	}
}
