package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.RescuePolicy.HOST_DOMAIN;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import pl.skidam.automodpack_core.utils.DownloadSource;

/** One object from enqueue to publication: what it is, where it can come from, the route this attempt took, and what the attempts so far cost it. */
public class QueuedDownload {

	/** Where an attempt takes its bytes: a platform source occupies a worker, the host wire occupies none. */
	public enum Route {
		PLATFORM, HOST
	}

	public final String sha1;
	public final String name;
	public final List<DownloadSource> sources;
	/** Every source's host, replaced rather than mutated on refresh so the probe reads a stable list. */
	public volatile List<String> domains;
	public final String murmur;
	public final String fileType;
	public final long fileSize;
	public final int seq;
	public final Map<String, Integer> domainFailures = new HashMap<>();
	public int attempts;
	public final Runnable successCallback;
	public final Consumer<DownloadManager.FailureCategory> failureCallback;
	/** UNKNOWN until something judges this attempt; a null category would make "undecided" and "just succeeded" one value. */
	public DownloadManager.FailureCategory lastFailureCategory = DownloadManager.FailureCategory.UNKNOWN;
	public boolean needsMetadataRefetch;
	public Path partialFile;
	public volatile Route route;
	public volatile String activeDomain;
	public final AtomicLong remainingBytes = new AtomicLong();
	/** Set by the worker right before the platform attempt and cleared after it; the rescue cancels through it. */
	public volatile HttpFileDownloader.AttemptControl attemptControl;

	public QueuedDownload(String sha1, String name, List<DownloadSource> sources, String murmur, String fileType, long fileSize, int seq, Runnable successCallback,
			Consumer<DownloadManager.FailureCategory> failureCallback) {
		this.sha1 = sha1;
		this.name = name;
		this.sources = new ArrayList<>(sources);
		this.murmur = murmur;
		this.fileType = fileType;
		this.fileSize = fileSize;
		this.seq = seq;
		this.successCallback = successCallback;
		this.failureCallback = failureCallback;
		this.domains = List.copyOf(hostsOf(sources));
		this.remainingBytes.set(fileSize);
	}

	/** The host a source URL names, or the whole URL when it names none - two such sources stay two domains instead of one silent bucket. */
	public static String hostOf(String url) {
		try {
			String host = URI.create(url).getHost();
			return host != null ? host : url;
		} catch (IllegalArgumentException unparseable) {
			return url;
		}
	}

	private static List<String> hostsOf(List<DownloadSource> sources) {
		List<String> hosts = new ArrayList<>(sources.size());
		for (DownloadSource source : sources) hosts.add(hostOf(source.url()));
		return hosts;
	}

	/** The domain this attempt's bytes and backlog belong to: dispatch fixes it, and the burned-budget fallback moves it to the host. */
	public String bookedDomain() {
		return route == Route.HOST ? HOST_DOMAIN : activeDomain;
	}

	/** Whether the host wire can still serve this task; the caller still owns the transport check. */
	boolean hostRouteAvailable() {
		if (domainFailures.getOrDefault(HOST_DOMAIN, 0) >= DownloadManager.MAX_DOWNLOAD_ATTEMPTS) return false;
		// A task with no explicit host source falls back to the host wire once every platform domain has burned its budget.
		return sources.isEmpty() || domains.contains(HOST_DOMAIN) || !platformRouteAvailable();
	}

	/** Whether any platform source still has attempt budget. */
	boolean platformRouteAvailable() {
		for (String domain : domains) if (!HOST_DOMAIN.equals(domain) && domainFailures.getOrDefault(domain, 0) < DownloadManager.MAX_DOWNLOAD_ATTEMPTS) return true;
		return false;
	}
}
