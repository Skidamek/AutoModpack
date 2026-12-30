package pl.skidam.automodpack_core.net;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.net.URI;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.utils.PlatformUtils;

/** Opens URLs and local files in the user's browser or file manager; self-served since Minecraft 26.3 removed the Util.OS openers. */
public final class UriOpener {
	private static final Logger LOGGER = LogManager.getLogger(UriOpener.class);

	private UriOpener() {}

	public static CompletableFuture<Boolean> openUri(String uri) {
		try {
			return openUri(URI.create(uri));
		} catch (IllegalArgumentException e) {
			LOGGER.error("Couldn't open uri '{}'", uri, e);
			return CompletableFuture.completedFuture(false);
		}
	}

	/** Whether the system's opener accepted {@code uri}; completes when the opener exits and never exceptionally. */
	public static CompletableFuture<Boolean> openUri(URI uri) {
		return launch(switch (PlatformUtils.operatingSystem()) {
			case WINDOWS -> List.of("rundll32", "url.dll,FileProtocolHandler", uri.toString());
			case MACOS -> List.of("open", uri.toString());
			default -> List.of("xdg-open", uri.toString());
		});
	}

	static CompletableFuture<Boolean> launch(List<String> command) {
		try {
			// Discarded, never closed: a closed pipe kills an opener on its first warning (SIGPIPE), before it opens anything.
			Process process = new ProcessBuilder(command).redirectOutput(Redirect.DISCARD)
					.redirectError(Redirect.DISCARD)
					.start();
			process.getOutputStream().close();
			return process.onExit().thenApply(exited -> {
				if (exited.exitValue() == 0) return true;
				LOGGER.error("Couldn't open a location: {} exited with {}", command, exited.exitValue());
				return false;
			});
		} catch (IOException e) {
			LOGGER.error("Couldn't open a location with {}", command, e);
			return CompletableFuture.completedFuture(false);
		}
	}
}
