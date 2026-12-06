package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.QueuedDownload.Route;
import static pl.skidam.automodpack_core.client.RoutePolicy.HOST_DOMAIN;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.utils.DownloadSource;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/**
 * The pack acquisition queue: which file goes out next and on which route, the retry ladder that closes a file out, and
 * the run the screen polls. {@link DownloadQueue} holds the queue and worker budget, {@link RoutePolicy} decides when
 * the host wire takes traffic, and {@link ObjectBatch} promotes what an attempt wrote.
 */
public class DownloadManager implements DownloadView {
	private static final Logger LOGGER = LogManager.getLogger(DownloadManager.class);

	public enum FailureCategory {
		/** Nothing judged this yet: an unexpected error, not a verdict, so it never refuses a retry on its own. */
		UNKNOWN,
		REMOTE_SOURCE,
		LOCAL_STORAGE,
		/** The player rejected the host's certificate: final, and never another attempt against this endpoint. */
		TRUST_REJECTED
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
	private final RoutePolicy route = new RoutePolicy();
	private final DownloadQueue queue = new DownloadQueue();
	/** Verified objects pre-forced by one daemon; {@link #joinAll} publishes them before anyone reads the store. */
	private final ObjectBatch batch;
	private final FetchManager metadataFetcher;
	private final FileCache fileCache;
	private final DataRootResolver.Layout dataLayout;
	private final Path stagingDirectory;

	private volatile PackTransport transport = null;
	private volatile HostTiles hostTiles = null;
	private volatile boolean cancelled = false;

	// The acquisition summary outlives cancelAllAndShutdown, unlike downloadedCount which resets for the stage line.
	private final AtomicLong acquiredFiles = new AtomicLong(0);
	private final AtomicLong failedFiles = new AtomicLong(0);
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

	/** An in-flight platform attempt the rescue wants moved off its domain. */
	private record Rerouted(String task, String domain, HttpFileDownloader.AttemptControl control) {}

	/** Every platform body that holds a worker, so cancelling the run closes all of them instead of waiting out each request timeout. */
	private final Set<HttpFileDownloader.AttemptControl> liveAttempts = ConcurrentHashMap.newKeySet();

	public DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory, FetchManager metadataFetcher, FileCache fileCache) {
		speedometer.setExpectedBytes(bytesToDownload);
		this.dataLayout = Objects.requireNonNull(dataLayout, "dataLayout");
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory, "stagingDirectory");
		this.metadataFetcher = Objects.requireNonNull(metadataFetcher, "metadataFetcher");
		this.fileCache = Objects.requireNonNull(fileCache, "fileCache");
		this.downloadExecutor = Executors.newCachedThreadPool(Threads.factory("AutoModpackDownload-%d", false));
		this.hostExecutor = Executors.newFixedThreadPool(HOST_WORKERS, Threads.daemon("AutoModpackHostWorker-%d"));
		this.batch = ObjectBatch.asynchronous(this.dataLayout, this.stagingDirectory);
	}

	public void attachTransport(PackTransport transport) {
		this.transport = transport;
		this.hostTiles = transport instanceof HostTiles tiles ? tiles : null;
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
		for (Rerouted rerouted : reroutes) {
			rerouted.control().cancel();
		}
		// Drain, don't dribble: every settle and speed sample re-enters here, so it runs until nothing dispatchable is left.
		// Host transfers occupy no worker, so they all dispatch at once and queue on the transport's lanes.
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

	/**
	 * The host's first fact when it has none: one tile from the far end of an object the platform is already sending,
	 * never cancelled and never charged.
	 */
	private void probeHost() {
		if (hostTiles == null) return;
		QueuedDownload task;
		long tileStart;
		synchronized (this) {
			if (hostUnprobeable || probing) return;
			QueuedDownload chosen = null;
			long chosenTile = -1;
			for (QueuedDownload inFlight : queue.platformInFlightTasks()) {
				if (inFlight.route != Route.PLATFORM || !route.worthProbing(inFlight.domains)) continue;
				long tile;
				try {
					tile = RoutePolicy.takeableTile(PartialResume.directory(stagingDirectory, inFlight.sha1), inFlight.fileSize);
				} catch (IOException e) {
					continue;
				}
				if (tile < 0) continue;
				chosen = inFlight;
				chosenTile = tile;
				break;
			}
			if (chosen == null) return;
			probing = true;
			task = chosen;
			tileStart = chosenTile;
		}
		LOGGER.debug("[download] measuring the host wire from tile {} of {}", tileStart, task.name);
		route.probe(hostTiles, PartialResume.directory(stagingDirectory, task.sha1), task, tileStart, outcome -> {
			synchronized (DownloadManager.this) {
				probing = false;
				if (outcome == RoutePolicy.Outcome.UNREACHABLE) hostUnprobeable = true;
			}
			if (outcome == RoutePolicy.Outcome.MEASURED) LOGGER.info("[download] The host wire measured tile {} at {}", tileStart, route.measuredSpeed(HOST_DOMAIN));
			downloadNext();
		});
	}

	/** Every in-flight platform attempt whose domain the host now outruns by the engage ratio, collected under the monitor and cancelled outside it. */
	private List<Rerouted> rescueReroutes() {
		List<Rerouted> reroutes = null;
		for (QueuedDownload task : queue.platformInFlightTasks()) {
			if (task.route != Route.PLATFORM || task.attemptControl == null || !route.engaged(task.activeDomain)) continue;
			if (reroutes == null) reroutes = new ArrayList<>();
			reroutes.add(new Rerouted(task.name, task.activeDomain, task.attemptControl));
		}
		return reroutes == null ? List.of() : reroutes;
	}

	/** One dispatch: the largest queued task that can run now, on the source its measured speed picked. */
	private boolean dispatchOne() {
		int platformTasks = queue.platformTasks();
		boolean platformFull = platformTasks >= PLATFORM_WORKERS;
		QueuedDownload task = platformFull ? queue.pollHostDispatchable(transport != null) : queue.pollDispatchable(candidate -> dispatchable(candidate, platformTasks));
		if (task == null) return false;
		List<String> candidates = platformFull ? List.of(HOST_DOMAIN) : candidateDomains(task);
		// The backlog is built only when more than one domain is on offer, so a host-only wave never pays for it.
		String domain = route.chooseDomain(new RoutePolicy.QueuedFile(task.fileSize, candidates), candidates.size() > 1 ? queue.inFlightBacklog() : Map.of());
		LOGGER.debug("Queueing download for: {} {} {}", task.name, task.fileSize, domain);
		task.route = domain.equals(HOST_DOMAIN) ? Route.HOST : Route.PLATFORM;
		task.activeDomain = domain;
		int sourceIndex = task.domains.indexOf(domain);
		task.activeSource = sourceIndex < 0 ? null : task.sources.get(sourceIndex);
		task.remainingBytes.set(task.fileSize);
		task.attemptControl = null;
		queue.start(task);
		if (cancelled || downloadExecutor.isShutdown()) {
			failStart(task);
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
			failStart(task);
			// A non-rejected execution is a programming error and still fails loudly after the cleanup.
			if (!(error instanceof RejectedExecutionException)) throw error;
		}
		return true;
	}

	private void failStart(QueuedDownload task) {
		queue.finish(task.sha1);
		failedFiles.incrementAndGet();
		semaphore.release();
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
		return route.offer(domains);
	}

	private void processDownloadTask(QueuedDownload task) {
		String sha1 = task.sha1;
		Path storeFile = dataLayout.objectFile(sha1);
		try {
			if (ClientObjectStore.acquireVerified(storeFile, sha1, task.fileSize, List.of(), fileCache, ClientObjectStore.CorruptObjectPolicy.KEEP).present()) {
				// The run's total is remaining wire bytes, so a CAS hit only fills the amount this task still owed.
				speedometer.addSilentBytes(PartialResume.remainingBytes(stagingDirectory, sha1, task.fileSize));
				finishTask(task, storeFile, AttemptOutcome.COMPLETED);
				return;
			}
			if (batch.adoptHeld(task)) {
				speedometer.addSilentBytes(task.fileSize);
				finishTask(task, storeFile, AttemptOutcome.COMPLETED);
				return;
			}
			// A corrupt object is never a cache hit. An empty file is its own source, so materialize it locally and let
			// the normal promotion judge it.
			Path partial = batch.preparePartial(task);
			if (partial == null) {
				finishTask(task, storeFile, AttemptOutcome.FAILED);
				return;
			}
			if (task.fileSize == 0) {
				finishHostFile(task, partial, null);
				return;
			}
			long already = PartialResume.presentBytes(partial, task.fileSize);
			if (already > 0) task.remainingBytes.addAndGet(-already);
			TransferSampler sampler = new TransferSampler(route, task, speedometer::addBytes, transport != null ? NetUtils.TAKE_RATE_FLOOR_BYTES_PER_SECOND : 0, this::downloadNext);
			transfer(task, storeFile, partial, sampler);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			finishTask(task, storeFile, AttemptOutcome.CANCELLED);
		} catch (Exception e) {
			if (cancelled || Thread.currentThread().isInterrupted()) {
				finishTask(task, storeFile, AttemptOutcome.CANCELLED);
			} else {
				task.lastFailureCategory = FailureCategory.UNKNOWN;
				LOGGER.warn("Unexpected error processing {}", task.name, e);
				finishTask(task, storeFile, AttemptOutcome.FAILED);
			}
		}
	}

	private void transfer(QueuedDownload task, Path storeFile, Path partial, TransferSampler sampler) throws IOException, InterruptedException {
		DownloadSource source = task.route == Route.HOST ? null : task.activeSource;
		// A task parked in the metadata refetch held no cancel handle while the estimates moved on, so its route is
		// decided again here from the state the rescue reads, not from the verdict dispatch saw.
		if (source != null && route.hostFarFaster(task.activeDomain)) source = null;
		if (source != null) {
			AttemptOutcome outcome = runPlatform(task, source, partial, sampler);
			if (outcome == AttemptOutcome.COMPLETED) outcome = batch.promote(task, partial) ? AttemptOutcome.COMPLETED : AttemptOutcome.FAILED;
			finishTask(task, storeFile, outcome);
			return;
		}
		if (transport == null) {
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			finishTask(task, storeFile, AttemptOutcome.FAILED);
			return;
		}
		// The flip is the accounting: the task stops occupying a platform worker the moment its bytes move to the host wire.
		task.route = Route.HOST;
		queue.moveToHost(task.sha1);
		downloadFromHost(task, partial, sampler);
	}

	/** One blocking platform pull behind the stored partial; the host transport is not involved. */
	private AttemptOutcome runPlatform(QueuedDownload task, DownloadSource source, Path partial, TransferSampler sampler) throws IOException, InterruptedException {
		HttpFileDownloader.AttemptControl control = new HttpFileDownloader.AttemptControl();
		task.attemptControl = control;
		liveAttempts.add(control);
		// A cancel that lands between the executor's check and this registration is latched here, so the body cannot open unclosed.
		if (cancelled) control.cancel();
		try {
			// A request stops at a tile the other side already filled, so one attempt can be several requests.
			while (true) {
				long offset = PartialResume.nextByte(partial, task.fileSize);
				if (offset >= task.fileSize || PartialResume.complete(partial, task.fileSize)) return AttemptOutcome.COMPLETED;
				httpDownloader.download(source, partial, task.fileSize, offset, sampler.progressHook(), sampler.rateFuseFloor, control);
			}
		} catch (HttpFileDownloader.ReroutedAttemptException rerouted) {
			// A slow domain is not a broken one: this cancel was the rescue's own verdict, charged to nobody.
			return AttemptOutcome.REROUTED;
		} catch (IOException e) {
			task.lastFailureCategory = e instanceof LocalStorageException ? FailureCategory.LOCAL_STORAGE : FailureCategory.REMOTE_SOURCE;
			if (e instanceof LocalStorageException) {
				LOGGER.warn("Failed to write temporary CAS object {}", task.sha1, e);
				ObjectBatch.deletePartial(task);
			} else if (e instanceof StaleRangeException) {
				// The partial cannot serve as the resume prefix: worthless, so the next attempt starts clean.
				LOGGER.warn("Stored partial for CAS object {} is stale for resume; restarting from zero", task.sha1);
				ObjectBatch.deletePartial(task);
			} else if (e instanceof HttpFileDownloader.HttpStatusException status) {
				if (isDeadLink(status.statusCode())) markDeadLink(task);
				else if (source.provider() == DownloadSource.Provider.CURSEFORGE && status.statusCode() == HTTP_UNAUTHORIZED) {
					LOGGER.warn("CurseForge rejected the download API key with HTTP 401; trying the next source");
					task.domainFailures.merge(task.activeDomain, MAX_DOWNLOAD_ATTEMPTS, Integer::sum);
				}
			} else {
				LOGGER.debug("Remote source failed for CAS object {}", task.sha1, e);
			}
			return AttemptOutcome.FAILED;
		} finally {
			liveAttempts.remove(control);
			task.attemptControl = null;
			// Every byte that arrived is real bandwidth data for the path it actually travelled, whatever happened.
			sampler.flush();
		}
	}

	private static boolean isDeadLink(int statusCode) {
		return statusCode == HTTP_NOT_FOUND || statusCode == HTTP_GONE;
	}

	private void markDeadLink(QueuedDownload task) {
		if (!metadataFetcher.markDeadPlatformLink(task.sha1, task.murmur, task.fileType)) return;
		task.needsMetadataRefetch = true;
		LOGGER.warn("Dead platform link for CAS object {}; its metadata will be refetched before the next attempt", task.sha1);
	}

	/**
	 * Swaps in the refetched metadata of a dead link; such a task holds no cancel handle yet, so the rescue re-routes it
	 * by re-reading its state.
	 */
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
				finishTask(task, storeFile, AttemptOutcome.CANCELLED);
				return;
			}
			task.lastFailureCategory = categoryFor(failure);
			if (failure instanceof StaleRangeException || failure instanceof LocalStorageException) {
				ObjectBatch.deletePartial(task);
			} else if (task.lastFailureCategory == FailureCategory.REMOTE_SOURCE) {
				LOGGER.debug("Remote source failed for CAS object {}", sha1, failure);
			}
			finishTask(task, storeFile, AttemptOutcome.FAILED);
			return;
		}
		finishTask(task, storeFile, batch.promote(task, partial) ? AttemptOutcome.COMPLETED : AttemptOutcome.FAILED);
	}

	/** A refused certificate is final for the endpoint; every other transfer failure is a remote or local verdict. */
	private static FailureCategory categoryFor(Throwable failure) {
		if (failure instanceof CertificateRejectedException) return FailureCategory.TRUST_REJECTED;
		if (failure instanceof LocalStorageException) return FailureCategory.LOCAL_STORAGE;
		return FailureCategory.REMOTE_SOURCE;
	}

	private void finishTask(QueuedDownload task, Path storeFile, AttemptOutcome outcome) {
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
				retry(task, outcome);
			}
		} finally {
			if (queue.isIdle() && transport != null) LOGGER.info("[download] {} transfer summary: {}", task.name, transport.windowSummary());
			if (outcome != AttemptOutcome.CANCELLED && !cancelled && !downloadExecutor.isShutdown()) downloadNext();
		}
	}

	private void retry(QueuedDownload task, AttemptOutcome outcome) {
		if (outcome == AttemptOutcome.CANCELLED || cancelled) {
			failedFiles.incrementAndGet();
			semaphore.release();
			return;
		}
		boolean finalVerdict = task.lastFailureCategory == FailureCategory.LOCAL_STORAGE || task.lastFailureCategory == FailureCategory.TRUST_REJECTED;
		if (!finalVerdict && !retryable(task)) {
			// A dead link can burn the last routable domain, so refetch before condemning the task: the fresh sources are
			// what a retry would use. The refetch is one per object, so this cannot loop.
			refreshDeadLinkSources(metadataFetcher, task.sha1, task);
		}
		if (!finalVerdict && retryable(task)) {
			LOGGER.debug("Retrying download: {}", task.name);
			task.attempts++;
			refreshDeadLinkSources(metadataFetcher, task.sha1, task);
			requeue(task);
			return;
		}
		giveUp(task);
	}

	private boolean retryable(QueuedDownload task) {
		return task.attempts < (task.sources.size() + 1) * MAX_DOWNLOAD_ATTEMPTS && routable(task);
	}

	private synchronized void requeue(QueuedDownload task) {
		queue.enqueue(task);
	}

	private void giveUp(QueuedDownload task) {
		try {
			recordGiveUp(task);
		} finally {
			semaphore.release();
		}
	}

	/** Charges the task as failed without touching the join permit: a flush failure already holds the permit it would release. */
	private void recordGiveUp(QueuedDownload task) {
		failedFiles.incrementAndGet();
		LOGGER.error("Permanently failed to download {} ({})", task.name, task.lastFailureCategory);
		ObjectBatch.deletePartial(task);
		task.failureCallback.accept(task.lastFailureCategory);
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
			recordGiveUp(task);
		}
	}

	public long getDownloadSpeed() {
		return speedometer.getSpeed();
	}

	public long getETA() {
		return speedometer.getETA();
	}

	public double getPrecisePercentage() {
		return speedometer.getPrecisePercentage();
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
	}

	public void cancelAllAndShutdown() {
		cancelled = true;
		for (HttpFileDownloader.AttemptControl control : liveAttempts) control.cancel();
		batch.close();
		if (transport != null) transport.abortTransfers();
		synchronized (this) {
			LOGGER.info("Cancelling the download run: {} queued, {} in-flight", queue.queuedCount(), queue.inFlightCount());
			queue.clearQueued();
		}
		// Slice directories outlive the run on purpose, so the next click resumes; live platform bodies were closed above.
		semaphore.release(totalFilesAdded);
		downloadedCount.set(0);
		downloadExecutor.shutdown();
		hostExecutor.shutdown();
	}

	int availablePermits() {
		return semaphore.availablePermits();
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
