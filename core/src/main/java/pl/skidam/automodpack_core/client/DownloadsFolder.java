package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Where the player's browser saves files: the folder the OS records as Downloads, which may have been moved, or {@code ~/Downloads}. */
final class DownloadsFolder {
	private static final Logger LOGGER = LogManager.getLogger(DownloadsFolder.class);

	private static final String SHELL_FOLDERS = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Explorer\\User Shell Folders";
	/** FOLDERID_Downloads; Windows never gave this folder a readable value name. */
	private static final Pattern DOWNLOADS_VALUE = Pattern
			.compile("(?mi)^\"\\{374DE290-123F-4565-9164-39C4925E467B\\}\"=(?:\"(.*)\"|hex\\(2\\):([0-9a-f,]*))\\s*$");
	private static final Pattern VARIABLE = Pattern.compile("%([^%]+)%");
	/** A local registry read answers in tens of milliseconds; two seconds is two orders of magnitude of slack. */
	private static final long REGISTRY_TIMEOUT_SECONDS = 2;

	private DownloadsFolder() {}

	static Path resolve() {
		Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
		Path recorded = switch (PlatformUtils.operatingSystem()) {
			case WINDOWS -> absolute(windows(exportedShellFolders(), System::getenv));
			case MACOS -> null;
			default -> xdg(System::getenv, home);
		};
		return recorded != null ? recorded : home.resolve("Downloads");
	}

	/** The XDG user directory, from the variable or from the user-dirs.dirs of the first config directory that has one. */
	static Path xdg(UnaryOperator<String> environment, Path home) {
		Path direct = xdgPath(environment.apply("XDG_DOWNLOAD_DIR"), home);
		if (direct != null) return direct;
		List<Path> configDirectories = new ArrayList<>();
		// A sandboxed launcher gets its own config directory, and the real one may hold the file instead.
		Path configured = xdgPath(environment.apply("XDG_CONFIG_HOME"), home);
		if (configured != null) configDirectories.add(configured);
		configDirectories.add(home.resolve(".config"));
		for (Path directory : configDirectories) {
			Path userDirs = directory.resolve("user-dirs.dirs");
			if (!Files.isRegularFile(userDirs)) continue;
			try {
				for (String line : Files.readAllLines(userDirs, StandardCharsets.UTF_8)) {
					String entry = line.trim();
					if (!entry.startsWith("XDG_DOWNLOAD_DIR=")) continue;
					String value = entry.substring("XDG_DOWNLOAD_DIR=".length()).trim();
					if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
						value = value.substring(1, value.length() - 1);
					}
					Path parsed = xdgPath(value, home);
					if (parsed != null) return parsed;
				}
			} catch (IOException e) {
				LOGGER.warn("Could not read {}", userDirs, e);
			}
		}
		return null;
	}

	/** The spec allows an absolute path or one under $HOME; anything else is ignored. */
	private static Path xdgPath(String value, Path home) {
		if (value == null || value.isBlank()) return null;
		String path = value.trim();
		if (path.equals("$HOME") || path.startsWith("$HOME/")) path = home + path.substring("$HOME".length());
		return absolute(path);
	}

	/** Reads the Downloads value out of a {@code reg export} of the shell folders, null when it holds none. */
	static String windows(String export, UnaryOperator<String> environment) {
		if (export == null) return null;
		// Long hex values continue on the next line after a backslash.
		Matcher value = DOWNLOADS_VALUE.matcher(export.replaceAll("\\\\\\r?\\n\\s*", ""));
		if (!value.find()) return null;
		String recorded = value.group(1) != null ? value.group(1).replace("\\\\", "\\") : utf16(value.group(2));
		return VARIABLE.matcher(recorded).replaceAll(variable -> {
			String replacement = environment.apply(variable.group(1));
			return Matcher.quoteReplacement(replacement == null ? variable.group() : replacement);
		});
	}

	private static String utf16(String hexBytes) {
		String[] parts = hexBytes.split(",");
		byte[] bytes = new byte[parts.length];
		for (int i = 0; i < parts.length; i++) bytes[i] = (byte) Integer.parseInt(parts[i], 16);
		String text = new String(bytes, StandardCharsets.UTF_16LE);
		int end = text.indexOf('\0');
		return end < 0 ? text : text.substring(0, end);
	}

	private static Path absolute(String value) {
		if (value == null) return null;
		try {
			Path path = Path.of(value);
			return path.isAbsolute() ? path.normalize() : null;
		} catch (InvalidPathException e) {
			LOGGER.warn("The recorded Downloads folder is not a path: {}", value);
			return null;
		}
	}

	/** An export rather than a query, because only the export keeps characters outside the console's code page. */
	private static String exportedShellFolders() {
		Path export = null;
		try {
			export = Files.createTempFile("automodpack-shell-folders", ".reg");
			Process process = new ProcessBuilder("reg", "export", SHELL_FOLDERS, export.toString(), "/y")
					.redirectErrorStream(true)
					.redirectOutput(ProcessBuilder.Redirect.DISCARD)
					.start();
			if (!process.waitFor(REGISTRY_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
				process.destroyForcibly();
				throw new IOException("reg export did not finish");
			}
			if (process.exitValue() != 0) throw new IOException("reg export exited with " + process.exitValue());
			return Files.readString(export, StandardCharsets.UTF_16);
		} catch (IOException e) {
			LOGGER.warn("Could not read the Downloads folder from the registry; using the default one", e);
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} finally {
			try {
				if (export != null) Files.deleteIfExists(export);
			} catch (IOException e) {
				LOGGER.debug("Could not delete {}", export, e);
			}
		}
	}
}
