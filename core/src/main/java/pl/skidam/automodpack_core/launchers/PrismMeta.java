package pl.skidam.automodpack_core.launchers;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.protocol.HttpClientPool;

// Prism and MultiMC forks resolve components from this meta server; a switched version missing here stalls or breaks the next launch.
public class PrismMeta {
	private static final Logger LOGGER = LogManager.getLogger(PrismMeta.class);

	static final String META_URL = "https://meta.prismlauncher.org/v1/";
	/**
	 * Receipt: meta.prismlauncher.org answered a component JSON in 0.25 s here; 5 s is a generous ~20x tripwire that
	 * bounds an outage or blackholed connection to one short fail-closed refusal per session until it recovers.
	 */
	static final Duration DEADLINE = Duration.ofSeconds(5);

	/** One meta-server request seam so the directory adapter can be exercised against scripted answers or a local server. */
	@FunctionalInterface
	public interface Client {
		LauncherVersionDirectory.Availability check(
				String url,
				Duration deadline,
				HttpClientPool.CancelHandle cancellation);
	}

	static final Client HTTP = PrismMeta::checkHttp;

	private PrismMeta() {}

	/** Whether the meta server serves the component version. False also on network failure: fail closed rather than write an unresolvable version. */
	public static boolean isVersionResolvable(String componentUid, String version) {
		if (componentUid == null || version == null || version.isBlank()) return false;
		return checkHttp(
				versionUrl(META_URL, componentUid, version), DEADLINE,
				new HttpClientPool.CancelHandle()) instanceof LauncherVersionDirectory.Known;
	}

	static String versionUrl(String baseUrl, String componentUid, String version) {
		String root = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
		return root + componentUid + "/" + version + ".json";
	}

	static LauncherVersionDirectory.Availability checkHttp(
			String url,
			Duration deadline,
			HttpClientPool.CancelHandle cancellation) {
		if (cancellation != null && cancellation.cancelled()) return LauncherVersionDirectory.UNAVAILABLE;
		try {
			int status = HttpClientPool.request(url, Map.of(), null, true, deadline, cancellation).statusCode();
			if (status == 200) return LauncherVersionDirectory.KNOWN;
			if (status == 404) return LauncherVersionDirectory.UNKNOWN;
			LOGGER.warn("The launcher meta server at {} answered HTTP {}", url, status);
			return LauncherVersionDirectory.UNAVAILABLE;
		} catch (IOException | RuntimeException e) {
			if (cancellation != null && cancellation.cancelled()) return LauncherVersionDirectory.UNAVAILABLE;
			LOGGER.warn("Could not reach the launcher meta server at: {}", url, e);
			return LauncherVersionDirectory.UNAVAILABLE;
		}
	}

	/** The full request url is injectable so tests can serve the meta server locally. */
	static boolean isResolvable(String url) {
		return checkHttp(url, DEADLINE, new HttpClientPool.CancelHandle()) instanceof LauncherVersionDirectory.Known;
	}
}
