package pl.skidam.automodpack_core.client.compat.crashassistant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

// Original source: https://github.com/KostromDan/Crash-Assistant/blob/1.19-1.20.1/common_config/src/main/java/dev/kostromdan/mods/crash_assistant/common_config/communication/ProcessSignalIO.java

/** Utility class for file-based inter-process communication with Crash Assistant; each message is {@code local/crash_assistant/<name>_pid<PID>.tmp}. */
public final class ProcessSignalIO {
	private static final Logger LOGGER = LogManager.getLogger(ProcessSignalIO.class);

	private static final Path BASE_DIR = Paths.get("local", "crash_assistant");

	public static long getCurrentProcessId() {
		return ProcessHandle.current().pid();
	}

	/**
	 * Writes {@code data} into a file named {@code <name>_pid<CURRENT_PID>.tmp}.
	 * If the target file already exists, it will be overwritten.
	 */
	public static void post(String name, String data) {
		if (!Files.exists(BASE_DIR)) return;

		String fileName = name + "_pid" + getCurrentProcessId() + ".tmp";
		Path filePath = BASE_DIR.resolve(fileName);
		try {
			Files.writeString(filePath, data, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
		} catch (IOException e) {
			LOGGER.error("Error while saving data to {}", fileName, e);
		}
	}

	/** Convenience overload: writes the current system time (ms). */
	public static void post(String name) {
		post(name, Long.toString(System.currentTimeMillis()));
	}
}
