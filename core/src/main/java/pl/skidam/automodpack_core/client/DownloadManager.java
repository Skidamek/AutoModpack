package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.QueuedDownload.Route;
import static pl.skidam.automodpack_core.client.RoutePolicy.HOST_DOMAIN;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.delta.ZipDelta;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.protocol.CertificateRejectedException;
import pl.skidam.automodpack_core.protocol.HostTiles;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.utils.Sha1CollisionException;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * One pack acquisition run: which file goes out next and on which route, the retry ladder that closes a file out, and
 * what the screen polls. {@link RoutePolicy} decides when the host wire takes traffic, {@link PlatformAttempts} pulls
 * from the platforms, and {@link ObjectBatch} promotes what an attempt wrote.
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
		/** A stored or server-served object matched SHA-1 while failing SHA-512. */
		COLLISION;

		/** A refused certificate is final for the endpoint; every other transfer failure is a remote or local verdict. */
		static FailureCategory of(Throwable failure) {
			if (failure instanceof Sha1CollisionException) return COLLISION;
			if (failure instanceof CertificateRejectedException) return TRUST_REJECTED;
			if (failure instanceof LocalStorageException) return LOCAL_STORAGE;
			return REMOTE_SOURCE;
		}
	}

	/** How one attempt ended, and the only thing that decides what it is charged: a reroute is the rescue's own verdict, not a failure. */
	public enum AttemptOutcome {
		COMPLETED, FAILED, REROUTED, CANCELLED
	}

	static final int MAX_DOWNLOAD_ATTEMPTS = 2;
	// Platform attempts are blocking whole-file HTTP pulls sharing one HTTP/2 connection per CDN host, so more of them
	// hide round trips and never split the link further. Receipt (live Modrinth, 2026-12-18): 60 small jars (34 MiB) on
	// gigabit took 641 ms at 5 workers, 482 at 8, 408 at 12 and 417 at 16; under netem at +20 to +250 ms and 2 to 100
	// Mbit no count was slower than a smaller one, bandwidth-bound waves tied within 1%, and at +250 ms and 100 Mbit 5
	// took 4736 ms, 12 took 3622 and 16 took 3467. 12 takes nearly all of it inside the stream budget
	// HttpFileDownloader.MAX_PLATFORM_STREAMS sets for them and their rebuild ranges together.
	static final int PLATFORM_WORKERS = 12;
	// Host-routed setup and promotion are local disk/hash work; a small fixed pool saturates it without spawning hundreds
	// of OS threads on large config/asset waves.
	private static final int HOST_WORKERS = Math.max(4, Math.min(Runtime.getRuntime().availableProcessors() * 2, 16));

	/** Twice the network timeout: a request that hears nothing gives up within one, and what it does next is local. */
	private static final Duration WORKER_EXIT_TIMEOUT = NetworkTimings.NETWORK_TIMEOUT.multipliedBy(2);

	private final ExecutorService downloadExecutor;
	private final ExecutorService hostExecutor;
	private final PlatformAttempts platforms;
	private final BaseRebuild rebuild;
	private final RoutePolicy route = new RoutePolicy();
	private final HostProbe probe = new HostProbe(route);
	private final DownloadQueue queue = new DownloadQueue();
	private final ObjectBatch batch;
	private final FetchManager metadataFetcher;
	private final FileCache fileCache;
	private final DataRootResolver.Layout dataLayout;
	private final Path stagingDirectory;

	private volatile PackTransport transport = null;
	private volatile HostTiles hostTiles = null;
	private volatile boolean cancelled = false;
	/** What broke the run's own bookkeeping, for {@link #joinAll} to throw; null in every run that merely fails files. */
	private volatile Throwable broken;
	private volatile Sha1CollisionException firstCollision;

	public Sha1CollisionException firstCollision() {
		return firstCollision;
	}

	// The acquisition summary outlives cancelAllAndShutdown, unlike downloadedCount which resets for the stage line.
	private final AtomicLong acquiredFiles = new AtomicLong(0);
	private final AtomicLong failedFiles = new AtomicLong(0);
	private final AtomicInteger downloadedCount = new AtomicInteger();
	private int totalFilesAdded = 0;

	// Guards the pump against re-entrancy: a request that settles inline inside a dispatch must not recurse the loop.
	private boolean pumping;
	private final Semaphore semaphore = new Semaphore(0);
	private final Speedometer speedometer = new Speedometer();

	private final long speedSampleWindowNanos;

	/** Test seam: without an instance location the batch pins nothing, which production construction never allows. */
	DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache) {
		this(bytesToDownload, dataLayout, stagingDirectory, metadataFetcher, fileCache,
				SpeedSampler.SPEED_SAMPLE_WINDOW_NANOS, null);
	}

	/** Download runs that publish into the shared CAS pass their instance location so held objects get an additive lease. */
	public DownloadManager(long bytesToDownload, DataRootResolver.Location dataLocation, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache) {
		this(bytesToDownload, dataLocation.layout(), stagingDirectory, metadataFetcher, fileCache,
				SpeedSampler.SPEED_SAMPLE_WINDOW_NANOS, dataLocation);
	}

	/** A shorter speed-sample window lets a test observe the real routing decision without waiting the production ten seconds. */
	DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache, long speedSampleWindowNanos) {
		this(bytesToDownload, dataLayout, stagingDirectory, metadataFetcher, fileCache, speedSampleWindowNanos, null);
	}

	private DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache, long speedSampleWindowNanos,
			DataRootResolver.Location owner) {
		speedometer.setExpectedBytes(bytesToDownload);
		this.dataLayout = Objects.requireNonNull(dataLayout, "dataLayout");
		this.stagingDirectory = Objects.requireNonNull(stagingDirectory, "stagingDirectory");
		this.metadataFetcher = Objects.requireNonNull(metadataFetcher, "metadataFetcher");
		this.fileCache = Objects.requireNonNull(fileCache, "fileCache");
		this.speedSampleWindowNanos = speedSampleWindowNanos;
		this.downloadExecutor = Executors.newCachedThreadPool(Threads.factory("AutoModpackDownload-%d", false));
		this.hostExecutor = Executors.newFixedThreadPool(HOST_WORKERS, Threads.daemon("AutoModpackHostWorker-%d"));
		this.rebuild = new BaseRebuild(route, speedometer);
		this.platforms = new PlatformAttempts(rebuild, metadataFetcher, downloadExecutor);
		this.batch = ObjectBatch.parallel(this.dataLayout, this.stagingDirectory, owner);
	}

	public void attachTransport(PackTransport transport) {
		this.transport = transport;
		this.hostTiles = transport instanceof HostTiles tiles ? tiles : null;
	}

	public synchronized void download(
			String name,
			String sha1,
			String murmur,
			String fileType,
			List<DownloadSource> sources,
			long fileSize,
			Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		if (!enqueueOnly(name, sha1, murmur, fileType, sources, fileSize, successCallback, failureCallback)) return;
		startQueued();
	}

	/** Queues one CAS object without pumping yet; call {@link #startQueued()} once the batch is enqueued so largest-first order sees every file. */
	public synchronized boolean enqueueOnly(
			String name,
			String sha1,
			String murmur,
			String fileType,
			List<DownloadSource> sources,
			long fileSize,
			Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		return enqueueOnly(name, sha1, murmur, fileType, sources, fileSize, null, successCallback, failureCallback);
	}

	/** The same enqueue with the installed object {@code deltaBase} this file most likely updates, for a ZIP rebuild. */
	public synchronized boolean enqueueOnly(
			String name,
			String sha1,
			String murmur,
			String fileType,
			List<DownloadSource> sources,
			long fileSize,
			Path deltaBase,
			Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		return enqueueOnly(
				name, sha1, null, murmur, fileType, sources, fileSize, deltaBase, successCallback, failureCallback);
	}

	/** Same enqueue carrying the expected SHA-512 from the head map or Modrinth (null when none exists). */
	public synchronized boolean enqueueOnly(
			String name,
			String sha1,
			String expectedSha512,
			String murmur,
			String fileType,
			List<DownloadSource> sources,
			long fileSize,
			Path deltaBase,
			Runnable successCallback,
			Consumer<FailureCategory> failureCallback) {
		if (queue.contains(sha1)) return false;
		QueuedDownload task = new QueuedDownload(
				sha1, name, sources, murmur, fileType, fileSize, totalFilesAdded++, successCallback, failureCallback);
		task.expectedSha512 = expectedSha512;
		task.deltaBase = deltaBase != null && ZipDelta.eligible(name, fileSize) ? deltaBase : null;
		queue.enqueue(task);
		return true;
	}

	/** One pass: the rescue re-reads its verdict, then the queue drains until nothing dispatchable is left. Cancelling a body runs outside the monitor. */
	public void startQueued() {
		for (HttpFileDownloader.AttemptControl control : rescueReroutes()) control.cancel();
		synchronized (this) {
			if (pumping) return;
			pumping = true;
			try {
				while (queue.hasQueued() && dispatchOne()) {
				}
			} finally {
				pumping = false;
			}
		}
		HostTiles tiles = hostTiles;
		if (tiles != null) probe.run(tiles, queue.platformInFlightTasks(), this::pumpFromWorker);
	}

	/** Every in-flight platform attempt whose domain the host now outruns. */
	private List<HttpFileDownloader.AttemptControl> rescueReroutes() {
		List<HttpFileDownloader.AttemptControl> reroutes = new ArrayList<>();
		for (QueuedDownload task : queue.platformInFlightTasks()) {
			// Read once: the worker clears it as its attempt ends, and cancelling an ended attempt does nothing.
			HttpFileDownloader.AttemptControl control = task.attemptControl;
			if (task.route == Route.PLATFORM && control != null && route.engaged(task.activeDomain)) {
				reroutes.add(control);
			}
		}
		return reroutes;
	}

	/** One dispatch: the largest queued task that can run now, on the source its measured speed picked. */
	private boolean dispatchOne() {
		int platformTasks = queue.platformAttempts();
		boolean platformFull = platformTasks >= PLATFORM_WORKERS;
		QueuedDownload task = platformFull ? queue.pollHostDispatchable(transport != null)
				: queue.poll(candidate -> dispatchable(candidate, platformTasks));
		if (task == null) return false;
		List<String> candidates = platformFull ? List.of(HOST_DOMAIN) : candidateDomains(task);
		// The backlog is built only when more than one domain is on offer, so a host-only wave never pays for it.
		String domain = route.chooseDomain(
				new RoutePolicy.QueuedFile(task.fileSize, candidates),
				candidates.size() > 1 ? queue.inFlightBacklog() : Map.of());
		LOGGER.debug("Queueing download for: {} {} {}", task.name, task.fileSize, domain);
		task.route = domain.equals(HOST_DOMAIN) ? Route.HOST : Route.PLATFORM;
		task.activeDomain = domain;
		int sourceIndex = task.domains.indexOf(domain);
		task.activeSource = sourceIndex < 0 ? null : task.sources.get(sourceIndex);
		task.remainingBytes.set(task.fileSize);
		task.attemptControl = null;
		task.verifiedSha1 = null;
		task.verifiedSha512 = null;
		queue.start(task);
		if (cancelled || downloadExecutor.isShutdown()) {
			failStart(task);
			return true;
		}
		try {
			// A rebuild waits on the network, so a host task carrying one runs on the download pool instead of holding a
			// disk worker.
			ExecutorService targetPool = task.route == Route.HOST && task.deltaBase == null ? hostExecutor
					: downloadExecutor;
			targetPool.execute(() -> runAttempt(task, () -> attempt(task)));
		} catch (RejectedExecutionException shutDown) {
			failStart(task);
		} catch (RuntimeException | Error error) {
			// Such as no memory left for another thread: the task is closed out, and whoever dispatched hears why.
			recordBreak(error);
			failStart(task);
			throw error;
		}
		return true;
	}

	private void failStart(QueuedDownload task) {
		queue.finish(task.sha1);
		failedFiles.incrementAndGet();
		semaphore.release();
	}

	/** Which routes a task can run on now: the host wire when it is one of its domains, a platform source only on a free worker. */
	private boolean dispatchable(QueuedDownload task, int platformTasks) {
		if (transport != null && task.hostRouteAvailable()) return true;
		return platformTasks < PLATFORM_WORKERS && task.platformRouteAvailable();
	}

	/** Whether any route can still serve this task, regardless of a temporarily full worker pool. */
	private boolean routable(QueuedDownload task) {
		return dispatchable(task, 0);
	}

	/** Platform sources with attempt budget left, plus the host wire ahead of them while the rescue engages. */
	private List<String> candidateDomains(QueuedDownload task) {
		if (task.sources.isEmpty()) return List.of(HOST_DOMAIN);
		List<String> domains = task.domains.stream()
				.filter(domain -> task.domainFailures.getOrDefault(domain, 0) < MAX_DOWNLOAD_ATTEMPTS)
				.toList();
		if (domains.isEmpty()) return transport != null ? List.of(HOST_DOMAIN) : task.domains;
		if (transport == null || task.domainFailures.getOrDefault(HOST_DOMAIN, 0) >= MAX_DOWNLOAD_ATTEMPTS) {
			return domains;
		}
		return route.offer(domains);
	}

	/** One try at a task; null says the host wire took it over and {@link #downloadFromHost} ends it. */
	@FunctionalInterface
	private interface Attempt {
		AttemptOutcome run() throws IOException, InterruptedException;
	}

	/**
	 * The one place an attempt ends. Whatever it throws, an {@link Error} included, closes the task out exactly once: a
	 * task that nobody finishes leaves {@link #joinAll} waiting for good.
	 */
	private void runAttempt(QueuedDownload task, Attempt attempt) {
		AttemptOutcome outcome;
		try {
			outcome = attempt.run();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			outcome = AttemptOutcome.CANCELLED;
		} catch (Throwable error) {
			if (cancelled || Thread.currentThread().isInterrupted()) {
				outcome = AttemptOutcome.CANCELLED;
			} else {
				task.lastFailureCategory = FailureCategory.UNKNOWN;
				LOGGER.warn("Unexpected error processing {}", task.name, error);
				outcome = AttemptOutcome.FAILED;
			}
		}
		if (outcome == null) return;
		try {
			finishTask(task, outcome);
		} catch (RuntimeException | Error error) {
			abort(error);
		}
	}

	private AttemptOutcome attempt(QueuedDownload task) throws IOException, InterruptedException {
		String sha1 = task.sha1;
		try {
			if (ClientObjectStore
					.acquireVerified(
							dataLayout.objectFile(sha1), sha1, task.expectedSha512, task.fileSize, List.of(), fileCache,
							fileCache.sha512Cache(), task.name, ClientObjectStore.CorruptObjectPolicy.KEEP)
					.present()) {
				// The run's total is remaining wire bytes, so a CAS hit only fills the amount this task still owed.
				speedometer.addSilentBytes(PartialResume.remainingBytes(stagingDirectory, sha1, task.fileSize));
				return AttemptOutcome.COMPLETED;
			}
		} catch (Sha1CollisionException collision) {
			task.collision = collision;
			task.lastFailureCategory = FailureCategory.COLLISION;
			if (firstCollision == null) firstCollision = collision;
			return AttemptOutcome.FAILED;
		}
		if (batch.adoptHeld(task)) {
			speedometer.addSilentBytes(task.fileSize);
			return AttemptOutcome.COMPLETED;
		}
		// A corrupt object is never a cache hit. An empty file is its own source, and the normal promotion judges it.
		Path partial = batch.preparePartial(task);
		if (partial == null) return AttemptOutcome.FAILED;
		if (task.fileSize == 0) return promoted(task, partial);
		long already = PartialResume.presentBytes(partial, task.fileSize);
		if (already > 0) task.remainingBytes.addAndGet(-already);
		SpeedSampler sampler = new SpeedSampler(
				route, task, speedometer::addBytes,
				transport != null ? NetworkTimings.TAKE_RATE_FLOOR_BYTES_PER_SECOND : 0, queue::attemptsOn,
				this::pumpFromWorker, speedSampleWindowNanos);
		return transfer(task, partial, sampler);
	}

	private AttemptOutcome promoted(QueuedDownload task, Path partial) {
		return batch.promote(task, partial, task.verifiedSha1, task.verifiedSha512) ? AttemptOutcome.COMPLETED
				: AttemptOutcome.FAILED;
	}

	private AttemptOutcome transfer(QueuedDownload task, Path partial, SpeedSampler sampler)
			throws IOException, InterruptedException {
		DownloadSource source = task.route == Route.HOST ? null : task.activeSource;
		// A task parked in the metadata refetch held no cancel handle while the estimates moved on, so its route is
		// decided again here from the state the rescue reads, not from the verdict dispatch saw.
		if (source != null && route.hostFarFaster(task.activeDomain)) source = null;
		if (source != null) {
			AttemptOutcome outcome = platforms.run(task, source, partial, sampler);
			return outcome == AttemptOutcome.COMPLETED ? promoted(task, partial) : outcome;
		}
		if (transport == null) {
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			return AttemptOutcome.FAILED;
		}
		// The flip is the accounting: the task stops occupying a platform worker the moment its bytes move to the host wire.
		queue.moveToHost(task);
		HostTiles tiles = hostTiles;
		if (tiles != null) {
			byte[] key = task.sha1.getBytes(StandardCharsets.UTF_8);
			rebuild.run(task, partial, sampler, tiles.roundTripNanos(), (file, ranges, progress) -> {
				List<CompletableFuture<Path>> takes = new ArrayList<>();
				for (long[] range : ranges) {
					takes.add(tiles.downloadRange(key, file, task.fileSize, range[0], range[1], progress));
				}
				try {
					NetUtils.awaitAll(takes, () -> takes.forEach(take -> take.cancel(false)));
				} catch (ExecutionException e) {
					Throwable cause = Throwables.unwrap(e);
					throw cause instanceof IOException io ? io : new IOException(cause);
				}
			});
		}
		downloadFromHost(task, partial, sampler);
		return null;
	}

	/** Swaps in the refetched metadata of a dead link; such a task holds no cancel handle yet, so the rescue re-routes it by re-reading its state. */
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

	/** The host path: the transport owns the whole transfer - resume, tiling, flow control - and its future finalizes the task. */
	private void downloadFromHost(QueuedDownload task, Path partial, SpeedSampler sampler) {
		transport
				.downloadObject(
						task.sha1.getBytes(StandardCharsets.UTF_8), partial, task.fileSize, sampler.progressHook())
				.whenComplete((path, error) -> {
					Attempt ending = () -> hostOutcome(task, partial, error);
					try {
						sampler.flush();
						hostExecutor.execute(() -> runAttempt(task, ending));
					} catch (RuntimeException | Error noWorker) {
						// A shut down pool or no memory left for a thread. Nobody hears this future, so the task ends here.
						runAttempt(task, ending);
					}
				});
	}

	private AttemptOutcome hostOutcome(QueuedDownload task, Path partial, Throwable error) {
		if (error == null) return promoted(task, partial);
		Throwable failure = Throwables.unwrap(error);
		if (cancelled || failure instanceof InterruptedException) return AttemptOutcome.CANCELLED;
		task.lastFailureCategory = FailureCategory.of(failure);
		if (HttpStatusException.verdictOf(failure) == HttpStatusException.Verdict.STALE_RANGE
				|| failure instanceof LocalStorageException) {
			ObjectBatch.deletePartial(task);
		} else if (task.lastFailureCategory == FailureCategory.REMOTE_SOURCE) {
			LOGGER.debug("Remote source failed for CAS object {}", task.sha1, failure);
		}
		return AttemptOutcome.FAILED;
	}

	/** Hands the task's join permit back unless it goes out again, whatever a callback or a refetch throws. */
	private void finishTask(QueuedDownload task, AttemptOutcome outcome) {
		queue.finish(task.sha1);
		// A failed attempt counts against the domain that served it; a reroute and a cancellation charge nobody.
		if (outcome == AttemptOutcome.FAILED) {
			String domain = task.bookedDomain();
			task.domainFailures.merge(domain, 1, Integer::sum);
			if (task.route == Route.PLATFORM && task.lastFailureCategory == FailureCategory.REMOTE_SOURCE
					&& !task.needsMetadataRefetch) {
				route.reportFailure(domain);
			}
		}
		boolean goesOutAgain = false;
		try {
			if (outcome == AttemptOutcome.COMPLETED) {
				downloadedCount.incrementAndGet();
				acquiredFiles.incrementAndGet();
				LOGGER.debug("Acquired CAS object {} for {}", task.sha1, task.name);
				task.successCallback.run();
			} else {
				goesOutAgain = retry(task, outcome);
			}
		} catch (RuntimeException | Error error) {
			recordBreak(error);
			throw error;
		} finally {
			if (!goesOutAgain) semaphore.release();
		}
		boolean queueDrained;
		synchronized (this) {
			queueDrained = queue.isDrained();
		}
		if (queueDrained && transport != null) {
			LOGGER.info("[download] {} transfer summary: {}", task.name, transport.windowSummary());
		}
		if (outcome != AttemptOutcome.CANCELLED && !cancelled && !downloadExecutor.isShutdown()) startQueued();
	}

	/** Queues the task again and says so, or gives up on it. */
	private boolean retry(QueuedDownload task, AttemptOutcome outcome) {
		if (outcome == AttemptOutcome.CANCELLED || cancelled) {
			ObjectBatch.releaseSliceGuard(task);
			failedFiles.incrementAndGet();
			return false;
		}
		if (task.lastFailureCategory == FailureCategory.COLLISION && task.collision != null) {
			if (task.route == Route.PLATFORM) {
				LOGGER.error(
						"Platform source {} served a SHA-1 collision for {}; dropping that source and falling back",
						task.activeDomain, task.name);
				task.domainFailures.merge(task.activeDomain, MAX_DOWNLOAD_ATTEMPTS, Integer::sum);
				task.collision = null;
				task.lastFailureCategory = FailureCategory.UNKNOWN;
				if (retryable(task)) {
					task.attempts++;
					synchronized (this) {
						queue.enqueue(task);
					}
					return true;
				}
				// No other source remains; fail with a remote error instead of looping.
				task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			} else {
				if (firstCollision == null) firstCollision = task.collision;
			}
		}
		boolean finalVerdict = task.lastFailureCategory == FailureCategory.LOCAL_STORAGE
				|| task.lastFailureCategory == FailureCategory.TRUST_REJECTED
				|| task.lastFailureCategory == FailureCategory.COLLISION;
		// A dead link can burn the last routable domain, so refetch before condemning the task; the refetch is one per object.
		if (!finalVerdict) refreshDeadLinkSources(metadataFetcher, task.sha1, task);
		if (finalVerdict || !retryable(task)) {
			recordGiveUp(task);
			return false;
		}
		LOGGER.debug("Retrying download: {}", task.name);
		// A reroute is the rescue's own verdict, not a failed attempt, so it is charged to nobody.
		if (outcome != AttemptOutcome.REROUTED) task.attempts++;
		synchronized (this) {
			queue.enqueue(task);
		}
		return true;
	}

	/** {@link #startQueued} for a thread whose exceptions nobody hears. */
	private void pumpFromWorker() {
		try {
			startQueued();
		} catch (RuntimeException | Error error) {
			abort(error);
		}
	}

	/** Ends a run whose own bookkeeping broke: {@link #joinAll} throws the cause instead of waiting for tasks nobody dispatches. */
	private void abort(Throwable cause) {
		LOGGER.error("The download run broke and stops here", cause);
		recordBreak(cause);
		cancelAllAndShutdown();
	}

	/** Goes before the permit of the task it concerns, or {@link #joinAll} could end the run without seeing it. */
	private synchronized void recordBreak(Throwable cause) {
		if (broken == null) broken = cause;
	}

	private boolean retryable(QueuedDownload task) {
		return task.attempts < (task.sources.size() + 1) * MAX_DOWNLOAD_ATTEMPTS && routable(task);
	}

	/** Charges the task as failed without touching the join permit: a flush failure already holds the permit it would release. */
	private void recordGiveUp(QueuedDownload task) {
		if (task.lastFailureCategory == FailureCategory.COLLISION && task.collision != null && firstCollision == null) {
			firstCollision = task.collision;
		}
		failedFiles.incrementAndGet();
		String browserPage = task.lastFailureCategory == FailureCategory.REMOTE_SOURCE
				? metadataFetcher.manualDownloadUrlFor(task.sha1)
				: null;
		if (browserPage == null) {
			LOGGER.error("Permanently failed to download {} ({})", task.name, task.lastFailureCategory);
		} else {
			LOGGER.info("{} can only be downloaded in a browser: {}", task.name, browserPage);
		}
		ObjectBatch.deletePartial(task);
		task.failureCallback.accept(task.lastFailureCategory);
	}

	/** Waits for every queued file and its forces, then publishes the durable verified objects; a cancelled run publishes what it verified too. */
	public void joinAll() throws InterruptedException {
		int total = totalFilesAdded();
		try {
			semaphore.acquire(total);
			try {
				flushVerifiedObjects();
			} finally {
				semaphore.release(total);
			}
			if (broken != null) throw new IllegalStateException("The download run broke", broken);
			// A cancel hands the permits back before it shuts the executor down, so its flag is the earlier sign.
			if (cancelled || downloadExecutor.isShutdown()) throw new InterruptedException();
		} finally {
			batch.end();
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
		return downloadedCount.get() + "/" + totalFilesAdded();
	}

	public boolean isRunning() {
		return !downloadExecutor.isShutdown();
	}

	public void finish() {
		batch.close();
		downloadExecutor.shutdown();
		hostExecutor.shutdown();
	}

	/**
	 * Waits until no thread of a finished or cancelled run is left, so none can still write to staging or hold a file open.
	 * None is ever interrupted; a worker whose request ignored the cancel ends with its own network timeout.
	 */
	void awaitWorkers() {
		long deadline = System.nanoTime() + WORKER_EXIT_TIMEOUT.toNanos();
		try {
			if (!downloadExecutor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
					|| !hostExecutor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
					|| !batch.awaitBackground(deadline - System.nanoTime())) {
				LOGGER.warn("A stopped download still has running workers");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public void cancelAllAndShutdown() {
		cancelled = true;
		platforms.cancelAll();
		batch.close();
		if (transport != null) transport.abortTransfers();
		int total;
		synchronized (this) {
			LOGGER.info(
					"Cancelling the download run: {} queued, {} in-flight", queue.queuedCount(),
					queue.inFlight().size());
			queue.clearQueued();
			total = totalFilesAdded;
		}
		// Slice directories outlive the run on purpose, so the next click resumes; live platform bodies were closed above.
		semaphore.release(total);
		downloadedCount.set(0);
		downloadExecutor.shutdown();
		hostExecutor.shutdown();
	}

	private synchronized int totalFilesAdded() {
		return totalFilesAdded;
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
		return queue.inFlight().stream().map(task -> task.name).toList();
	}

	public boolean isCancelled() {
		return cancelled;
	}

}
