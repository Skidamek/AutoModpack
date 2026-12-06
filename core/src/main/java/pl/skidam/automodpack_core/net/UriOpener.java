package pl.skidam.automodpack_core.net;

import java.io.IOException;
import java.net.URI;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Opens URLs and local files in the user's browser or file manager; self-served since Minecraft 26.3 removed the Util.OS openers. */
public final class UriOpener {
	private static final Logger LOGGER = LogManager.getLogger(UriOpener.class);

	private UriOpener() {}

	public static void openUri(String uri) {
		try {
			openUri(URI.create(uri));
		} catch (IllegalArgumentException e) {
			LOGGER.error("Couldn't open uri '{}'", uri, e);
		}
	}

	public static void openUri(URI uri) {
		try {
			Process process = Runtime.getRuntime().exec(switch (PlatformUtils.operatingSystem()) {
				case WINDOWS -> new String[]{"rundll32", "url.dll,FileProtocolHandler", uri.toString()};
				case MACOS -> new String[]{"open", uri.toString()};
				default -> new String[]{"xdg-open", uri.toString()};
			});
			process.getInputStream().close();
			process.getErrorStream().close();
			process.getOutputStream().close();
		} catch (IOException e) {
			LOGGER.error("Couldn't open location '{}'", uri, e);
		}
	}
}
