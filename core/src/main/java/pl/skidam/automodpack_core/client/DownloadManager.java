package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.QueuedDownload.Route;
import static pl.skidam.automodpack_core.client.RescuePolicy.HOST_DOMAIN;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.protocol.CertificateRejectedException;
import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.protocol.StaleRangeException;
import pl.skidam.automodpack_core.protocol.WireTrace;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.utils.DownloadScheduler;
import pl.skidam.automodpack_core.utils.DownloadSource;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The pack acquisition queue: which file goes out next and on which route, the retry ladder that closes a file out, and
 * the run the screen polls. {@link DownloadQueue} holds the queue and worker budget, {@link RescuePolicy} decides when
 * the host wire takes traffic, and {@link ObjectPromotion} promotes what an attempt wrote.
 */
public class DownloadManager implements DownloadView {
	private static final Logger LOGGER = LogManager.getLogger(DownloadManager.class);

	public enum FailureCategory {
		/** Nothing judged this yet: an unexpected error, not a verdict, so it never refuses a retry on its own. */
		UNKNOWN,
		REMOTE_SOURCE,
		LOCAL_STORAGE,
		/** The player rejected the host's certificate: final, and never another attempt against this endpoint. */
		TRUST_REJECTED,
		CANCELLED
	}
	/** How one attempt ended, and the only thing that decides what it is charged: a reroute is the rescue's own verdict, not a failure. */
	public enum AttemptOutcome {
		COMPLETED, FAILED, REROUTED, CANCELLED
	}

	static final int MAX_DOWNLOAD_ATTEMPTS = 2;
	// Platform attempts are blocking whole-file HTTP pulls: five concurrent CDN downloads saturate any home link while
	// bounding the parallelism any one CDN sees.
	static final int PLATFORM_WORKERS = 5;
	// Host-routed setup and promotion are local disk/hash work; a small fixed pool saturates it without spawning hundreds
	// of OS threads on large config/asset waves.
	private static final int HOST_WORKERS = Math.max(4, Math.min(Runtime.getRuntime().availableProcessors() * 2, 16));

	private static final int HTTP_UNAUTHORIZED = 401;
	private static final int HTTP_NOT_FOUND = 404;
	private static final int HTTP_GONE = 410;

	private final ExecutorService downloadExecutor;
	private final ExecutorService hostExecutor;
	private final HttpFileDownloader httpDownloader = new HttpFileDownloader();
	private final DownloadScheduler scheduler = new DownloadScheduler();
	private final RescuePolicy rescue = new RescuePolicy(scheduler);
	private final DownloadQueue queue = new DownloadQueue();
	private final ObjectPromotion promotion;
	/** Verified objects pre-forced by one daemon; {@link #joinAll} publishes them before anyone reads the store. */
	private final ObjectBatch batch;
	private final FetchManager metadataFetcher;
	private final DataRootResolver.Layout dataLayout;
	private final Path stagingDirectory;

	private volatile PackTransport transport = null;
	private volatile HostTiles hostTiles = null;
	private volatile boolean cancelled = false;

	// The acquisition summary outlives cancelAllAndShutdown, unlike downloadedCount which resets for the stage line.
	private final AtomicLong acquiredFiles = new AtomicLong(0);
	private final AtomicLong failedFiles = new AtomicLong(0);
	private final AtomicLong totalBytesToDownload = new AtomicLong(0);
	private final AtomicLong totalBytesDownloaded = new AtomicLong(0);
	private final AtomicInteger downloadedCount = new AtomicInteger();
	private int totalFilesAdded = 0;
	private int enqueueSequence = 0;

	// Guards the pump against re-entrancy: a request that settles inline inside a dispatch must not recurse the loop.
	private boolean pumping;
	/** One probe at a time: the flag is what keeps a burst of settle-driven passes from borrowing a file each. */
	private boolean probing;
	/** Set when the host refused to answer a probe, so the run stops asking; the failure ladder still routes to it. */
	private boolean hostUnprobeable;

	private final Semaphore semaphore = new Semaphore(0);
	private final Speedometer speedometer = new Speedometer();
	private FileCache fileCache;
	// Cache initialization must not park new workers behind the monitor that is still dispatching them.
	private final Object fileCacheLock = new Object();

	/** An in-flight platform attempt the rescue wants moved off its domain. */
	private record Rerouted(String task, String domain, HttpFileDownloader.AttemptControl control) {}

	public DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory, FetchManager metadataFetcher) {
		totalBytesToDownload.set(bytesToDownload);
		speedometer.setExpectedBytes(bytesToDownload);
		this.dataLayout = Objects.requireNonNull(dataLayout, "dataLayout");
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory, "stagingDirectory");
		this.metadataFetcher = Objects.requireNonNull(metadataFetcher, "metadataFetcher");
		this.downloadExecutor = Executors.newCachedThreadPool(Threads.factory("AutoModpackDownload-%d", false));
		this.hostExecutor = Executors.newFixedThreadPool(HOST_WORKERS, Threads.daemon("AutoModpackHostWorker-%d"));
		this.batch = ObjectBatch.asynchronous(this.dataLayout);
		this.promotion = new ObjectPromotion(this.dataLayout, this.stagingDirectory, batch);
	}

	public void attachTransport(PackTransport transport) {
		this.transport = transport;
		this.hostTiles = transport instanceof HostTiles tiles ? tiles : null;
	}

	public synchronized void download(String name, String sha1, String murmur, String fileType, List<DownloadSource> sources, long fileSize, Runnable successCallback, Runnable failureCallback) {
		download(name, sha1, murmur, fileType, sources, fileSize, successCallback, ignored -> failureCallback.run());
	}

	public synchronized void download(String name, String sha1, String murmur, String fileType, List<DownloadSource> sources, long fileSize, Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		if (!enqueueOnly(name, sha1, murmur, fileType, sources, fileSize, successCallback, failureCallback)) return;
		downloadNext();
	}

	/** Queues one CAS object without pumping yet; call {@link #startQueued()} once the batch is enqueued so largest-first order sees every file. */
	public synchronized boolean enqueueOnly(String name, String sha1, String murmur, String fileType, List<DownloadSource> sources, long fileSize, Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		if (queue.queued(sha1)) return false;
		queue.enqueue(new QueuedDownload(sha1, name, sources, murmur, fileType, fileSize, enqueueSequence++, successCallback, failureCallback));
		totalFilesAdded++;
		return true;
	}

	public void startQueued() {
		downloadNext();
	}

	/**
	 * One pass of the run: the rescue re-reads its verdict first, then the queue drains until nothing queued can run.
	 * Cancelling closes an HTTP response stream inside the JDK's connection pool, so it never runs under the monitor.
	 */
	private void downloadNext() {
		List<Rerouted> reroutes;
		synchronized (this) {
			reroutes = rescueReroutes();
		}
		// Cancelling closes an HTTP response stream inside the JDK's connection pool, so it never runs under the monitor.
		for (Rerouted rerouted : reroutes) {
			WireTrace.log("RESCUE_CANCEL", "task", rerouted.task(), "domain", rerouted.domain());
			rerouted.control().cancel();
		}
		drain();
	}

	/**
	 * The host's first fact when it has none: one tile from the far end of an object the platform is already sending,
	 * never cancelled and never charged.
	 */
	private void probeHost() {
		if (hostTiles == null) return;
		QueuedDownload task;
		Path directory;
		long tileStart;
		synchronized (this) {
			if (hostUnprobeable || probing) return;
			QueuedDownload chosen = null;
			Path chosenDirectory = null;
			long chosenTile = -1;
			for (QueuedDownload inFlight : queue.platformInFlightTasks()) {
				if (inFlight.route != Route.PLATFORM || !rescue.worthProbing(inFlight.domains)) continue;
				Path slices = PartialResume.directory(stagingDirectory, inFlight.sha1);
				long tile;
				try {
					tile = RescuePolicy.takeableTile(slices, inFlight.fileSize);
				} catch (IOException e) {
					continue;
				}
				if (tile < 0) continue;
				chosen = inFlight;
				chosenDirectory = slices;
				chosenTile = tile;
				break;
			}
			if (chosen == null) return;
			probing = true;
			task = chosen;
			directory = chosenDirectory;
			tileStart = chosenTile;
		}
		LOGGER.debug("[download] measuring the host wire from tile {} of {}", tileStart, task.name);
		rescue.probe(hostTiles, directory, task, tileStart, outcome -> {
			synchronized (DownloadManager.this) {
				probing = false;
				if (outcome == RescuePolicy.Outcome.UNREACHABLE) hostUnprobeable = true;
			}
			if (outcome == RescuePolicy.Outcome.MEASURED) LOGGER.info("[download] The host wire measured tile {} at {}", tileStart, scheduler.measuredSpeed(HOST_DOMAIN));
			drain();
		});
	}

	/** Every in-flight platform attempt whose domain the host now outruns by the engage ratio, collected under the monitor and cancelled outside it. */
	private List<Rerouted> rescueReroutes() {
		List<Rerouted> reroutes = null;
		for (QueuedDownload task : queue.platformInFlightTasks()) {
			if (task.route != Route.PLATFORM || task.attemptControl == null || !rescue.engaged(task.activeDomain)) continue;
			if (reroutes == null) reroutes = new ArrayList<>();
			reroutes.add(new Rerouted(task.name, task.activeDomain, task.attemptControl));
		}
		return reroutes == null ? List.of() : reroutes;
	}

	/**
	 * Drain, don't dribble: every settle and speed sample re-enters here, so it runs until nothing dispatchable is left.
	 * Host transfers occupy no worker, so they all dispatch at once and queue on the transport's lanes.
	 */
	private void drain() {
		synchronized (this) {
			if (pumping) return;
			pumping = true;
			try {
				while (queue.queuedCount() > 0 && dispatchOne()) {
				}
			} finally {
				pumping = false;
			}
		}
		probeHost();
	}

	/** One dispatch: the largest queued task that can run now, on the source its measured speed picked. */
	private boolean dispatchOne() {
		int platformTasks = queue.platformTasks();
		boolean platformFull = platformTasks >= PLATFORM_WORKERS;
		QueuedDownload task = platformFull ? queue.pollHostDispatchable(transport != null) : queue.pollDispatchable(candidate -> dispatchable(candidate, platformTasks));
		if (task == null) return false;
		List<String> candidates = platformFull ? List.of(HOST_DOMAIN) : candidateDomains(task);
		// The backlog is built only when more than one domain is on offer, so a host-only wave never pays for it.
		String domain = scheduler.chooseDomain(new DownloadScheduler.QueuedFile(task.fileSize, candidates), candidates.size() > 1 ? queue.inFlightBacklog() : Map.of());
		LOGGER.debug("Queueing download for: {} {} {}", task.name, task.fileSize, domain);
		task.route = domain.equals(HOST_DOMAIN) ? Route.HOST : Route.PLATFORM;
		task.activeDomain = domain;
		task.remainingBytes.set(task.fileSize);
		task.attemptControl = null;
		queue.start(task);
		if (cancelled || downloadExecutor.isShutdown()) {
			queue.finish(task.sha1);
			failedFiles.incrementAndGet();
			semaphore.release();
			return true;
		}
		try {
			ExecutorService targetPool = task.route == Route.HOST ? hostExecutor : downloadExecutor;
			targetPool.execute(() -> {
				try {
					processDownloadTask(task);
				} catch (Throwable error) {
					LOGGER.error("Fatal error executing download task for {}", task.name, error);
				}
			});
		} catch (RuntimeException error) {
			queue.finish(task.sha1);
			failedFiles.incrementAndGet();
			semaphore.release();
			// A non-rejected execution is a programming error and still fails loudly after the cleanup.
			if (!(error instanceof RejectedExecutionException)) throw error;
		}
		return true;
	}

	/** Which routes a task can run on right now: the host wire when it is one of its domains, a platform source only on a free worker. */
	private boolean dispatchable(QueuedDownload task, int platformTasks) {
		if (transport != null && task.hostRouteAvailable()) return true;
		return platformTasks < PLATFORM_WORKERS && task.platformRouteAvailable();
	}

	/** Whether any route can still serve this task, regardless of a temporarily full worker pool. */
	private boolean routable(QueuedDownload task) {
		return (transport != null && task.hostRouteAvailable()) || task.platformRouteAvailable();
	}

	/**
	 * The domains this task may use, in preference order: platform sources with attempt budget left, plus the host wire
	 * ahead of them while the rescue engages. A task whose whole platform budget is burned falls back to the host.
	 */
	private List<String> candidateDomains(QueuedDownload task) {
		if (task.sources.isEmpty()) return List.of(HOST_DOMAIN);
		List<String> domains = task.domains.stream().filter(domain -> task.domainFailures.getOrDefault(domain, 0) < MAX_DOWNLOAD_ATTEMPTS).toList();
		if (domains.isEmpty()) return transport != null ? List.of(HOST_DOMAIN) : task.domains;
		if (transport == null || task.domainFailures.getOrDefault(HOST_DOMAIN, 0) >= MAX_DOWNLOAD_ATTEMPTS) return domains;
		return rescue.offer(domains);
	}

	private void processDownloadTask(QueuedDownload task) {
		String sha1 = task.sha1;
		Path storeFile = dataLayout.objectFile(sha1);
		try {
			FileCache cache = fileCache();
			if (ClientObjectStore.acquireVerified(storeFile, sha1, task.fileSize, List.of(), cache, ClientObjectStore.CorruptObjectPolicy.KEEP).present()) {
				// The run's total is remaining wire bytes, so a CAS hit only fills the amount this task still owed.
				totalBytesDownloaded.addAndGet(PartialResume.remainingBytes(stagingDirectory, sha1, task.fileSize));
				cleanupAndFinalize(task, storeFile, AttemptOutcome.COMPLETED);
				return;
			}
			if (promotion.adoptHeld(sha1, task)) {
				totalBytesDownloaded.addAndGet(task.fileSize);
				cleanupAndFinalize(task, storeFile, AttemptOutcome.COMPLETED);
				return;
			}
			// A corrupt object is never a cache hit. An empty file is its own source, so materialize it locally and let
			// the normal promotion judge it.
			Path partial = promotion.preparePartial(sha1, task);
			if (partial == null) {
				cleanupAndFinalize(task, storeFile, AttemptOutcome.FAILED);
				return;
			}
			if (task.fileSize == 0) {
				finishHostFile(task, partial, null);
				return;
			}
			long already = PartialResume.presentBytes(partial, task.fileSize);
			if (already > 0) task.remainingBytes.addAndGet(-already);
			refreshDeadLinkSources(sha1, task);
			TransferSampler sampler = new TransferSampler(scheduler, task, this::updateNetworkProgress, transport != null ? NetUtils.TAKE_RATE_FLOOR_BYTES_PER_SECOND : 0, this::downloadNext);
			DownloadSource source = task.route == Route.HOST ? null : sourceFor(task, task.activeDomain);
			// A task parked in the metadata refetch held no cancel handle while the estimates moved on, so its route is
			// decided again here from the state the rescue reads, not from the verdict dispatch saw.
			if (source != null && rescue.hostFarFaster(task.activeDomain)) source = null;
			if (source != null) {
				AttemptOutcome outcome = runPlatform(task, source, partial, sampler);
				if (outcome == AttemptOutcome.COMPLETED) outcome = promotion.promote(sha1, task, partial) ? AttemptOutcome.COMPLETED : AttemptOutcome.FAILED;
				cleanupAndFinalize(task, storeFile, outcome);
				return;
			}
			if (transport == null) {
				task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
				cleanupAndFinalize(task, storeFile, AttemptOutcome.FAILED);
				return;
			}
			// The flip is the accounting: the task stops occupying a platform worker the moment its bytes move to the host wire.
			task.route = Route.HOST;
			queue.moveToHost(sha1);
			downloadFromHost(task, partial, sampler);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			cleanupAndFinalize(task, storeFile, AttemptOutcome.CANCELLED);
		} catch (Exception e) {
			if (cancelled || Thread.currentThread().isInterrupted()) {
				cleanupAndFinalize(task, storeFile, AttemptOutcome.CANCELLED);
			} else {
				task.lastFailureCategory = FailureCategory.UNKNOWN;
				LOGGER.warn("Unexpected error processing {}", task.name, e);
				cleanupAndFinalize(task, storeFile, AttemptOutcome.FAILED);
			}
		}
	}

	private static DownloadSource sourceFor(QueuedDownload task, String domain) {
		for (int i = 0; i < task.domains.size(); i++) if (task.domains.get(i).equals(domain)) return i < task.sources.size() ? task.sources.get(i) : null;
		return null;
	}

	/** One blocking platform pull behind the stored partial; the host transport is not involved. */
	private AttemptOutcome runPlatform(QueuedDownload task, DownloadSource source, Path partial, TransferSampler sampler) throws IOException, InterruptedException {
		task.attemptControl = new HttpFileDownloader.AttemptControl();
		try {
			// A request stops at a tile the other side already filled, so one attempt can be several requests.
			while (true) {
				long offset = PartialResume.nextByte(partial, task.fileSize);
				if (offset >= task.fileSize || PartialResume.complete(partial, task.fileSize)) return AttemptOutcome.COMPLETED;
				httpDownloader.download(source, partial, task.fileSize, offset, sampler.progressHook(), sampler.rateFuseFloor(), task.attemptControl);
			}
		} catch (HttpFileDownloader.ReroutedAttemptException rerouted) {
			// A slow domain is not a broken one: this cancel was the rescue's own verdict, charged to nobody.
			WireTrace.log("RESCUE_CANCEL", "task", task.sha1, "domain", task.activeDomain);
			return AttemptOutcome.REROUTED;
		} catch (LocalStorageException e) {
			task.lastFailureCategory = FailureCategory.LOCAL_STORAGE;
			LOGGER.warn("Failed to write temporary CAS object {}", task.sha1, e);
			ObjectPromotion.deletePartial(task);
			return AttemptOutcome.FAILED;
		} catch (HttpFileDownloader.HttpStatusException e) {
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			if (isDeadLink(e.statusCode())) markDeadLink(task.sha1, task);
			else if (source.provider() == DownloadSource.Provider.CURSEFORGE && e.statusCode() == HTTP_UNAUTHORIZED) {
				LOGGER.warn("CurseForge rejected the download API key with HTTP 401; trying the next source");
				task.domainFailures.merge(task.activeDomain, MAX_DOWNLOAD_ATTEMPTS, Integer::sum);
			}
			return AttemptOutcome.FAILED;
		} catch (StaleRangeException e) {
			// The partial cannot serve as the resume prefix: worthless, so the next attempt starts clean.
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			LOGGER.warn("Stored partial for CAS object {} is stale for resume; restarting from zero", task.sha1);
			ObjectPromotion.deletePartial(task);
			return AttemptOutcome.FAILED;
		} catch (IOException e) {
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			LOGGER.debug("Remote source failed for CAS object {}", task.sha1, e);
			return AttemptOutcome.FAILED;
		} finally {
			task.attemptControl = null;
			// Every byte that arrived is real bandwidth data for the path it actually travelled, whatever happened.
			sampler.flush();
		}
	}

	private static boolean isDeadLink(int statusCode) {
		return statusCode == HTTP_NOT_FOUND || statusCode == HTTP_GONE;
	}

	private void markDeadLink(String sha1, QueuedDownload task) {
		if (!metadataFetcher.markDeadPlatformLink(sha1, task.murmur, task.fileType)) return;
		task.needsMetadataRefetch = true;
		LOGGER.warn("Dead platform link for CAS object {}; its metadata will be refetched before the next attempt", sha1);
	}

	/**
	 * Swaps in the refetched metadata of a dead link; such a task holds no cancel handle yet, so the rescue re-routes it
	 * by re-reading its state.
	 */
	private void refreshDeadLinkSources(String sha1, QueuedDownload task) {
		refreshDeadLinkSources(metadataFetcher, sha1, task);
	}

	static void refreshDeadLinkSources(FetchManager metadataFetcher, String sha1, QueuedDownload task) {
		if (!task.needsMetadataRefetch) return;
		task.needsMetadataRefetch = false;
		List<DownloadSource> fresh = metadataFetcher.awaitMetadataRefetch(sha1);
		if (fresh.isEmpty()) return;
		task.sources.clear();
		task.sources.addAll(fresh);
		task.domains = List.copyOf(fresh.stream().map(source -> QueuedDownload.hostOf(source.url())).toList());
		task.attempts = 0;
		task.domainFailures.clear();
	}

	/** The host path: the transport owns the whole transfer - resume, tiling, flow control - and its future finalizes the task, so the worker is free at once. */
	private void downloadFromHost(QueuedDownload task, Path partial, TransferSampler sampler) {
		transport.downloadObject(task.sha1.getBytes(StandardCharsets.UTF_8), partial, task.fileSize, sampler.progressHook()).whenComplete((path, error) -> {
			sampler.flush();
			try {
				hostExecutor.execute(() -> finishHostFile(task, partial, error));
			} catch (RejectedExecutionException rejected) {
				finishHostFile(task, partial, error); // shutdown: end the task inline rather than zombie it
			}
		});
	}

	private void finishHostFile(QueuedDownload task, Path partial, Throwable error) {
		String sha1 = task.sha1;
		Path storeFile = dataLayout.objectFile(sha1);
		if (error != null) {
			Throwable failure = Throwables.unwrap(error);
			if (cancelled || failure instanceof InterruptedException) {
				cleanupAndFinalize(task, storeFile, AttemptOutcome.CANCELLED);
				return;
			}
			task.lastFailureCategory = categoryFor(failure);
			if (failure instanceof StaleRangeException || failure instanceof LocalStorageException) {
				ObjectPromotion.deletePartial(task);
			} else if (task.lastFailureCategory == FailureCategory.REMOTE_SOURCE) {
				LOGGER.debug("Remote source failed for CAS object {}", sha1, failure);
			}
			cleanupAndFinalize(task, storeFile, AttemptOutcome.FAILED);
			return;
		}
		cleanupAndFinalize(task, storeFile, promotion.promote(sha1, task, partial) ? AttemptOutcome.COMPLETED : AttemptOutcome.FAILED);
	}

	/** A refused certificate is final for the endpoint; every other transfer failure is a remote or local verdict. */
	private static FailureCategory categoryFor(Throwable failure) {
		if (failure instanceof CertificateRejectedException) return FailureCategory.TRUST_REJECTED;
		if (failure instanceof LocalStorageException) return FailureCategory.LOCAL_STORAGE;
		return FailureCategory.REMOTE_SOURCE;
	}

	private void cleanupAndFinalize(QueuedDownload task, Path storeFile, AttemptOutcome outcome) {
		queue.finish(task.sha1);
		// A failed attempt counts against the domain that served it, so the retry dispatches elsewhere before the
		// attempts budget forces the task to give up. A reroute and a cancellation charge nobody.
		if (outcome == AttemptOutcome.FAILED) task.domainFailures.merge(task.bookedDomain(), 1, Integer::sum);
		try {
			if (outcome == AttemptOutcome.COMPLETED) {
				downloadedCount.incrementAndGet();
				acquiredFiles.incrementAndGet();
				LOGGER.debug("Acquired CAS object {} for {}", storeFile.getFileName(), task.name);
				try {
					task.successCallback.run();
				} finally {
					semaphore.release();
				}
			} else {
				handleRetry(task, outcome);
			}
		} finally {
			if (queue.isIdle() && transport != null) LOGGER.info("[download] {} transfer summary: {}", task.name, transport.windowSummary());
			if (outcome != AttemptOutcome.CANCELLED && !cancelled && !downloadExecutor.isShutdown()) downloadNext();
		}
	}

	private void handleRetry(QueuedDownload task, AttemptOutcome outcome) {
		if (outcome == AttemptOutcome.CANCELLED || cancelled) {
			failedFiles.incrementAndGet();
			semaphore.release();
			return;
		}
		if (task.lastFailureCategory != FailureCategory.LOCAL_STORAGE && task.lastFailureCategory != FailureCategory.TRUST_REJECTED
				&& task.attempts < (task.sources.size() + 1) * MAX_DOWNLOAD_ATTEMPTS && routable(task)) {
			WireTrace.log("REQUEUE", "task", task.name, "attempts", task.attempts, "category", task.lastFailureCategory);
			LOGGER.debug("Retrying download: {}", task.name);
			task.attempts++;
			requeue(task);
			return;
		}
		WireTrace.log("FAIL", "task", task.name, "attempts", task.attempts, "category", task.lastFailureCategory);
		failedFiles.incrementAndGet();
		LOGGER.error("Permanently failed to download {} ({})", task.name, task.lastFailureCategory);
		ObjectPromotion.deletePartial(task);
		try {
			task.failureCallback.accept(task.lastFailureCategory);
		} finally {
			semaphore.release();
		}
	}

	private synchronized void requeue(QueuedDownload task) {
		queue.enqueue(task);
		downloadNext();
	}

	private void updateNetworkProgress(long bytes) {
		totalBytesDownloaded.addAndGet(bytes);
		speedometer.addBytes(bytes);
	}

	/**
	 * Waits for every queued file and its forces, then publishes the durable verified objects. A cancelled run publishes
	 * what it verified too; flushing restores an interrupt flag instead of abandoning the batch.
	 */
	public void joinAll() throws InterruptedException {
		try {
			semaphore.acquire(totalFilesAdded);
			try {
				flushVerifiedObjects();
			} finally {
				semaphore.release(totalFilesAdded);
			}
			if (downloadExecutor.isShutdown()) throw new InterruptedException();
		} finally {
			batch.close();
		}
	}

	private void flushVerifiedObjects() {
		for (QueuedDownload task : batch.flush()) {
			acquiredFiles.updateAndGet(count -> Math.max(0, count - 1));
			downloadedCount.updateAndGet(count -> Math.max(0, count - 1));
			failedFiles.incrementAndGet();
			LOGGER.error("Permanently failed to download {} ({})", task.name, task.lastFailureCategory);
			task.failureCallback.accept(task.lastFailureCategory);
		}
	}

	public long getDownloadSpeed() {
		return speedometer.getSpeed();
	}

	public long getETA() {
		return speedometer.getETA();
	}

	public double getPrecisePercentage() {
		long total = totalBytesToDownload.get();
		if (total == 0) return 0.0;
		double pc = (double) totalBytesDownloaded.get() * 100.0 / total;
		return Math.max(0.0, Math.min(100.0, pc));
	}

	public String getStage() {
		return downloadedCount.get() + "/" + totalFilesAdded;
	}

	public boolean isRunning() {
		return !downloadExecutor.isShutdown();
	}

	public void finish() {
		batch.close();
		downloadExecutor.shutdown();
		hostExecutor.shutdown();
		closeFileCache();
	}

	private FileCache fileCache() throws IOException {
		synchronized (fileCacheLock) {
			if (fileCache == null) fileCache = FileCache.open(dataLayout.fileCacheFile());
			return fileCache;
		}
	}

	private void closeFileCache() {
		synchronized (fileCacheLock) {
			if (fileCache == null) return;
			fileCache.close();
			fileCache = null;
		}
	}

	public void cancelAllAndShutdown() {
		cancelled = true;
		batch.close();
		if (transport != null) transport.abortTransfers();
		synchronized (this) {
			LOGGER.info("Cancelling the download run: {} queued, {} in-flight", queue.queuedCount(), queue.inFlightCount());
			queue.clearQueued();
		}
		// Slice directories outlive the run on purpose, so the next click resumes; a task winds down at its own request timeout.
		semaphore.release(totalFilesAdded);
		downloadedCount.set(0);
		downloadExecutor.shutdown();
		hostExecutor.shutdown();
		closeFileCache();
	}

	@Override
	public long acquired() {
		return acquiredFiles.get();
	}

	@Override
	public long failed() {
		return failedFiles.get();
	}

	@Override
	public List<String> downloadingNames() {
		return queue.downloadingNames();
	}

	public boolean isCancelled() {
		return cancelled;
	}
}
