package pl.skidam.automodpack_core.client;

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
	/** Set when the host probe wrote a tile into this task's staging file, so streaming SHA-1 is not trusted over disk hashing. */
	public volatile boolean hostProbed;
	/** Non-null when this attempt already hashed every byte [0, fileSize) in order (sequential stream or verified ZIP delta). */
	public volatile String verifiedSha1;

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
