package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.RoutePolicy.HOST_DOMAIN;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;

/** One object from enqueue to publication: what it is, where it can come from, the route this attempt took, and what the attempts so far cost it. */
public class QueuedDownload {

	/** Where an attempt takes its bytes: a platform source occupies a worker, the host wire occupies none. */
	public enum Route {
		PLATFORM, HOST
	}

	// attempts, sources, domainFailures and partialFile are owned by the one worker processing the task, then published to the queue under the manager monitor.
	// route, activeDomain, activeSource and attemptControl are volatile because the monitor reads them while that worker runs.
	public final String sha1;
	public final String name;
	public final List<DownloadSource> sources;
	public volatile List<String> domains;
	public final String murmur;
	public final String fileType;
	public final long fileSize;
	public final int seq;
	public final Map<String, Integer> domainFailures = new HashMap<>();
	public int attempts;
	public final Runnable successCallback;
	public final Consumer<DownloadManager.FailureCategory> failureCallback;
	public DownloadManager.FailureCategory lastFailureCategory = DownloadManager.FailureCategory.UNKNOWN;
	public boolean needsMetadataRefetch;
	public Path partialFile;
	public PartialResume.SliceGuard sliceGuard;
	public volatile Route route;
	public volatile String activeDomain;
	public volatile DownloadSource activeSource;
	public final AtomicLong remainingBytes = new AtomicLong();
	public volatile HttpFileDownloader.AttemptControl attemptControl;
	/** The installed object this one most likely updates, rebuilt from once and then cleared; null when there is none. */
	public Path deltaBase;
	/** One author-counted request per platform update, kept across retries so a fallback does not count again. */
	public final AtomicBoolean platformCounted = new AtomicBoolean();
	/** Non-null when this attempt already hashed every byte [0, fileSize) in order (sequential stream or verified ZIP delta). */
	public volatile String verifiedSha1;
	/** Non-null when this attempt already computed the SHA-512 over every byte [0, fileSize). */
	public volatile String verifiedSha512;
	/** Expected SHA-512 from the head map or Modrinth; null when neither provides one. */
	public volatile String expectedSha512;
	/** Set when the last attempt observed a SHA-1 collision. */
	public volatile Sha1CollisionException collision;

	public QueuedDownload(String sha1, String name, List<DownloadSource> sources, String murmur, String fileType,
			long fileSize, int seq, Runnable successCallback,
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
		this.domains = List.copyOf(sources.stream().map(source -> hostOf(source.url())).toList());
		this.remainingBytes.set(fileSize);
	}

	/** The domain this attempt's bytes and backlog belong to: dispatch fixes it, the burned-budget fallback moves it to the host. */
	String bookedDomain() {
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
		for (String domain : domains) {
			if (!HOST_DOMAIN.equals(domain)
					&& domainFailures.getOrDefault(domain, 0) < DownloadManager.MAX_DOWNLOAD_ATTEMPTS) {
				return true;
			}
		}
		return false;
	}

	/** The host a source URL names, or the whole URL when it names none - two such sources stay two domains instead of one silent bucket. */
	static String hostOf(String url) {
		try {
			String host = URI.create(url).getHost();
			return host != null ? host : url;
		} catch (IllegalArgumentException unparseable) {
			return url;
		}
	}
}
