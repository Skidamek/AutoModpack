package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DownloadsFolderTest {
	@TempDir
	Path home;

	@Test
	void xdgPrefersTheVariableThenTheConfiguredThenTheDefaultConfigDirectory() throws Exception {
		assertNull(DownloadsFolder.xdg(name -> null, home));

		userDirs(
				home.resolve(".config"),
				"# comment\nXDG_DESKTOP_DIR=\"$HOME/Desktop\"\nXDG_DOWNLOAD_DIR=\"$HOME/Pobrane\"\n");
		assertEquals(home.resolve("Pobrane"), DownloadsFolder.xdg(name -> null, home));

		Path configured = home.resolve("sandbox");
		Map<String, String> environment = Map.of("XDG_CONFIG_HOME", configured.toString());
		assertEquals(home.resolve("Pobrane"), DownloadsFolder.xdg(environment::get, home), "no file there yet");
		Path moved = home.resolve("moved").toAbsolutePath();
		userDirs(configured, "XDG_DOWNLOAD_DIR=\"" + moved + "\"\n");
		assertEquals(moved, DownloadsFolder.xdg(environment::get, home));

		assertEquals(home.resolve("direct"), DownloadsFolder.xdg(name -> home.resolve("direct").toString(), home));
	}

	@Test
	void aRelativeXdgEntryIsIgnoredAsTheSpecAsks() throws Exception {
		userDirs(home.resolve(".config"), "XDG_DOWNLOAD_DIR=\"Downloads\"\n");
		assertNull(DownloadsFolder.xdg(name -> null, home));
	}

	@Test
	void windowsReadsBothRegistryValueKinds() {
		String header = "Windows Registry Editor Version 5.00\r\n\r\n[HKEY_CURRENT_USER\\Software]\r\n\"Desktop\"=\"C:\\\\Desktop\"\r\n";
		String value = "\"{374DE290-123F-4565-9164-39C4925E467B}\"=";
		assertNull(DownloadsFolder.windows(null, name -> null));
		assertNull(DownloadsFolder.windows(header, name -> null));
		assertEquals(
				"D:\\Téléchargements",
				DownloadsFolder.windows(header + value + "\"D:\\\\Téléchargements\"\r\n", name -> null));

		// REG_EXPAND_SZ, the kind Windows writes itself: UTF-16 bytes, wrapped over lines.
		String expandable = header + value + expandHex("%USERPROFILE%\\Downloads") + "\r\n\"Other\"=\"x\"\r\n";
		assertEquals(
				"C:\\Users\\Łukasz\\Downloads",
				DownloadsFolder.windows(expandable, Map.of("USERPROFILE", "C:\\Users\\Łukasz")::get));
	}

	private static String expandHex(String value) {
		StringBuilder hex = new StringBuilder("hex(2):");
		byte[] bytes = (value + '\0').getBytes(StandardCharsets.UTF_16LE);
		for (int i = 0; i < bytes.length; i++) {
			if (i > 0) hex.append(i % 20 == 0 ? ",\\\r\n  " : ",");
			hex.append(String.format("%02x", bytes[i]));
		}
		return hex.toString();
	}

	private static void userDirs(Path configDirectory, String content) throws Exception {
		Files.createDirectories(configDirectory);
		Files.writeString(configDirectory.resolve("user-dirs.dirs"), content, StandardCharsets.UTF_8);
	}
}
