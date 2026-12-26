package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.client.QueuedDownload.Route;
import static pl.skidam.automodpack_core.client.RoutePolicy.HOST_DOMAIN;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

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
import pl.skidam.automodpack_core.protocol.RangeIgnoredException;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.storage.DataRootResolver;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

/**
 * The pack acquisition queue: which file goes out next and on which route, the retry ladder that closes a file out, and
 * the run the screen polls. {@link RoutePolicy} decides when the host wire takes traffic, and {@link ObjectBatch}
 * promotes what an attempt wrote.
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
	/** The rebuild's own file in the object's staging directory; no tile scan reads that name. */
	private static final String REBUILD_FILE = "rebuild";
	// Receipt (live Modrinth 30.7 MiB create-fabric +22%: 64.8 -> 79.1 MiB/s; live CurseForge 18.2 MiB create +39%:
	// 65.9 -> 91.9 MiB/s; local 32 MiB @ 50 ms RTT, 25 Mbps/stream: 3.90x faster): striping large non-delta platform
	// objects across 4 MiB tiles hides single-flow throttling and loss stalls while staying inside the shared stream cap.
	static final long PLATFORM_STRIPE_MIN_BYTES = 16L * 1024 * 1024;
	static final int PLATFORM_STRIPE_WORKERS = 4;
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
	private final HttpFileDownloader httpDownloader = new HttpFileDownloader();
	private final RoutePolicy route = new RoutePolicy();
	private final Queue queue = new Queue();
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

	// The acquisition summary outlives cancelAllAndShutdown, unlike downloadedCount which resets for the stage line.
	private final AtomicLong acquiredFiles = new AtomicLong(0);
	private final AtomicLong failedFiles = new AtomicLong(0);
	private final AtomicInteger downloadedCount = new AtomicInteger();
	private int totalFilesAdded = 0;

	// Guards the pump against re-entrancy: a request that settles inline inside a dispatch must not recurse the loop.
	private boolean pumping;
	/** One probe at a time: the flag is what keeps a burst of settle-driven passes from borrowing a file each. */
	private boolean probing;
	/** Set when the host refused to answer a probe, so the run stops asking; the failure ladder still routes to it. */
	private boolean hostUnprobeable;

	private final Semaphore semaphore = new Semaphore(0);
	private final Speedometer speedometer = new Speedometer();

	/** Every platform body that holds a worker, so cancelling the run closes all of them instead of waiting out each request timeout. */
	private final Set<HttpFileDownloader.AttemptControl> liveAttempts = ConcurrentHashMap.newKeySet();

	private final long speedSampleWindowNanos;

	/** Test seam: without an instance location the batch pins nothing, which production construction never allows. */
	DownloadManager(long bytesToDownload, DataRootResolver.Layout dataLayout, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache) {
		this(bytesToDownload, dataLayout, stagingDirectory, metadataFetcher, fileCache,
				Sampler.SPEED_SAMPLE_WINDOW_NANOS, null);
	}

	/** Download runs that publish into the shared CAS pass their instance location so held objects get an additive lease. */
	public DownloadManager(long bytesToDownload, DataRootResolver.Location dataLocation, Path stagingDirectory,
			FetchManager metadataFetcher, FileCache fileCache) {
		this(bytesToDownload, dataLocation.layout(), stagingDirectory, metadataFetcher, fileCache,
				Sampler.SPEED_SAMPLE_WINDOW_NANOS, dataLocation);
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
		if (queue.queued.contains(sha1)) return false;
		QueuedDownload task = new QueuedDownload(
				sha1, name, sources, murmur, fileType, fileSize, totalFilesAdded++, successCallback, failureCallback);
		task.deltaBase = deltaBase != null && ZipDelta.eligible(name, fileSize) ? deltaBase : null;
		queue.enqueue(task);
		return true;
	}

	/** One pass: the rescue re-reads its verdict, then the queue drains until nothing dispatchable is left. Cancelling a body runs outside the monitor. */
	public void startQueued() {
		List<HttpFileDownloader.AttemptControl> reroutes;
		synchronized (this) {
			reroutes = rescueReroutes();
		}
		for (HttpFileDownloader.AttemptControl control : reroutes) control.cancel();
		synchronized (this) {
			if (pumping) return;
			pumping = true;
			try {
				while (!queue.queued.isEmpty() && dispatchOne()) {
				}
			} finally {
				pumping = false;
			}
		}
		probeHost();
	}

	/** The host's first fact when it has none: one bounded tile of a file the platform is already sending, thrown away and never charged. */
	private void probeHost() {
		HostTiles tiles = hostTiles;
		if (tiles == null) return;
		QueuedDownload probed;
		synchronized (this) {
			if (hostUnprobeable || probing) return;
			probed = probeCandidate(route, queue.platformInFlightTasks());
			if (probed == null) return;
			probing = true;
		}
		LOGGER.debug("[download] measuring the host wire with the first tile of {}", probed.name);
		probeHostTile(route, tiles, probed, outcome -> {
			synchronized (DownloadManager.this) {
				probing = false;
				if (outcome == ProbeOutcome.UNREACHABLE) hostUnprobeable = true;
			}
			if (outcome == ProbeOutcome.MEASURED) {
				LOGGER.info("[download] The host wire measured {}", route.measuredSpeed(HOST_DOMAIN));
			}
			pumpFromWorker();
		});
	}

	/** What one probe established. */
	enum ProbeOutcome {
		MEASURED, TOO_LITTLE, UNREACHABLE
	}

	/**
	 * Takes one tile of an object the platform is already sending and reports its rate as the host's speed. Nothing here
	 * writes a file, or cancels, requeues or charges a platform attempt.
	 */
	static void probeHostTile(RoutePolicy route, HostTiles tiles, QueuedDownload task, Consumer<ProbeOutcome> settled) {
		AtomicLong bytes = new AtomicLong();
		AtomicLong firstByteNanos = new AtomicLong();
		tiles.measureTile(task.sha1.getBytes(StandardCharsets.UTF_8), task.fileSize, chunk -> {
			// Anchored at the first byte like every other sample: reaching the bytes is the transport's cost, not their rate.
			firstByteNanos.compareAndSet(0, System.nanoTime());
			bytes.addAndGet(chunk);
		}).whenComplete((nothing, error) -> {
			long received = bytes.get();
			long elapsed = System.nanoTime() - firstByteNanos.get();
			if (error != null || received <= 0 || elapsed <= 0) {
				settled.accept(ProbeOutcome.UNREACHABLE);
				return;
			}
			settled.accept(
					route.report(HOST_DOMAIN, received, elapsed, 1) ? ProbeOutcome.MEASURED : ProbeOutcome.TOO_LITTLE);
		});
	}

	/** The first platform transfer worth comparing with the host and large enough for one tile to be a real sample. */
	static QueuedDownload probeCandidate(RoutePolicy route, List<QueuedDownload> platformInFlight) {
		for (QueuedDownload task : platformInFlight) {
			if (task.route == Route.PLATFORM && task.fileSize >= RoutePolicy.MIN_SAMPLE_BYTES
					&& route.worthProbing(task.domains)) {
				return task;
			}
		}
		return null;
	}

	/** Every in-flight platform attempt whose domain the host now outruns, collected under the monitor and cancelled outside it. */
	private List<HttpFileDownloader.AttemptControl> rescueReroutes() {
		List<HttpFileDownloader.AttemptControl> reroutes = null;
		for (QueuedDownload task : queue.platformInFlightTasks()) {
			if (task.route != Route.PLATFORM || task.attemptControl == null || !route.engaged(task.activeDomain)) {
				continue;
			}
			if (reroutes == null) reroutes = new ArrayList<>();
			reroutes.add(task.attemptControl);
		}
		return reroutes == null ? List.of() : reroutes;
	}

	/** One dispatch: the largest queued task that can run now, on the source its measured speed picked. */
	private boolean dispatchOne() {
		int platformTasks = queue.platformInFlight.size();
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
		if (transport != null && hostRouteAvailable(task)) return true;
		return platformTasks < PLATFORM_WORKERS && platformRouteAvailable(task);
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
		if (ClientObjectStore
				.acquireVerified(
						dataLayout.objectFile(sha1), sha1, task.fileSize, List.of(), fileCache,
						ClientObjectStore.CorruptObjectPolicy.KEEP)
				.present()) {
			// The run's total is remaining wire bytes, so a CAS hit only fills the amount this task still owed.
			speedometer.addSilentBytes(PartialResume.remainingBytes(stagingDirectory, sha1, task.fileSize));
			return AttemptOutcome.COMPLETED;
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
		Sampler sampler = new Sampler(
				route, task, speedometer::addBytes,
				transport != null ? NetworkTimings.TAKE_RATE_FLOOR_BYTES_PER_SECOND : 0, queue::attemptsOn,
				this::pumpFromWorker, speedSampleWindowNanos);
		return transfer(task, partial, sampler);
	}

	private AttemptOutcome promoted(QueuedDownload task, Path partial) {
		return batch.promote(task, partial, task.verifiedSha1) ? AttemptOutcome.COMPLETED : AttemptOutcome.FAILED;
	}

	private AttemptOutcome transfer(QueuedDownload task, Path partial, Sampler sampler)
			throws IOException, InterruptedException {
		DownloadSource source = task.route == Route.HOST ? null : task.activeSource;
		// A task parked in the metadata refetch held no cancel handle while the estimates moved on, so its route is
		// decided again here from the state the rescue reads, not from the verdict dispatch saw.
		if (source != null && route.hostFarFaster(task.activeDomain)) source = null;
		if (source != null) {
			AttemptOutcome outcome = runPlatform(task, source, partial, sampler);
			return outcome == AttemptOutcome.COMPLETED ? promoted(task, partial) : outcome;
		}
		if (transport == null) {
			task.lastFailureCategory = FailureCategory.REMOTE_SOURCE;
			return AttemptOutcome.FAILED;
		}
		// The flip is the accounting: the task stops occupying a platform worker the moment its bytes move to the host wire.
		// It runs under the monitor so the rescue reads either the platform attempt or the host handoff, never a split state.
		synchronized (this) {
			task.route = Route.HOST;
			queue.platformInFlight.remove(task.sha1);
		}
		HostTiles tiles = hostTiles;
		if (tiles != null) {
			byte[] key = task.sha1.getBytes(StandardCharsets.UTF_8);
			rebuildFromBase(task, partial, sampler, (file, ranges, progress) -> {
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

	/** One blocking platform pull behind the stored partial; the host transport is not involved. */
	private AttemptOutcome runPlatform(QueuedDownload task, DownloadSource source, Path partial, Sampler sampler)
			throws IOException, InterruptedException {
		HttpFileDownloader.AttemptControl control = new HttpFileDownloader.AttemptControl();
		liveAttempts.add(control);
		// The rescue reads the handle under the monitor, so publishing and clearing it take the same monitor.
		synchronized (this) {
			task.attemptControl = control;
		}
		// A cancel that lands between the executor's check and this registration is latched here, so the body cannot open unclosed.
		if (cancelled) control.cancel();
		try {
			HttpFileDownloader.RangeState rangeState = new HttpFileDownloader.RangeState(task.platformCounted, partial);
			rebuildFromBase(
					task, partial, sampler, (file, ranges, progress) -> httpDownloader.fetchRanges(
							source, file, task.fileSize, ranges, progress, control, downloadExecutor, rangeState));
			if (task.fileSize >= PLATFORM_STRIPE_MIN_BYTES) {
				stripeLargePlatform(task, source, partial, sampler, control, rangeState);
			}
			// A request stops at a tile the other side already filled, so one attempt can be several requests.
			while (true) {
				PartialResume.Tiles tiles = PartialResume.scan(partial, task.fileSize);
				long offset = tiles.nextByte();
				if (offset >= task.fileSize) return AttemptOutcome.COMPLETED;
				String streamedSha1 = httpDownloader.download(
						source, partial, task.fileSize, offset, tiles.stopBefore(offset), sampler.progressHook(),
						sampler.rateFuseFloor, control);
				if (streamedSha1 != null) task.verifiedSha1 = streamedSha1;
			}
		} catch (HttpFileDownloader.ReroutedAttemptException rerouted) {
			// A slow domain is not a broken one: this cancel was the rescue's own verdict, charged to nobody.
			return AttemptOutcome.REROUTED;
		} catch (IOException e) {
			task.lastFailureCategory = categoryFor(e);
			recordPlatformFailure(task, source, e);
			return AttemptOutcome.FAILED;
		} finally {
			liveAttempts.remove(control);
			synchronized (this) {
				task.attemptControl = null;
			}
			// Every byte that arrived is real bandwidth data for the path it actually travelled, whatever happened.
			sampler.flush();
		}
	}

	/** What a failed platform attempt leaves behind: its partial, its link and its domain are each judged by the verdict. */
	private void recordPlatformFailure(QueuedDownload task, DownloadSource source, IOException failure)
			throws InterruptedException {
		if (failure instanceof LocalStorageException) {
			LOGGER.warn("Failed to write temporary CAS object {}", task.sha1, failure);
			ObjectBatch.deletePartial(task);
			return;
		}
		if (failure instanceof HttpStatusException status) {
			switch (status.verdict()) {
				case STALE_RANGE -> {
					LOGGER.warn(
							"Stored partial for CAS object {} is stale for resume; restarting from zero", task.sha1);
					ObjectBatch.deletePartial(task);
					return;
				}
				case MISSING -> {
					markDeadLink(task);
					return;
				}
				case THROTTLED -> {
					if (status.retryAfterMillis() > 0) {
						LOGGER.debug(
								"Remote source throttled CAS object {}; backing off {} ms", task.sha1,
								status.retryAfterMillis());
						Thread.sleep(status.retryAfterMillis());
						return;
					}
				}
				case UNAUTHORIZED -> {
					if (source.provider() == DownloadSource.Provider.CURSEFORGE) {
						LOGGER.warn("CurseForge rejected the download API key with HTTP 401; trying the next source");
						task.domainFailures.merge(task.activeDomain, MAX_DOWNLOAD_ATTEMPTS, Integer::sum);
						return;
					}
				}
				default -> {
				}
			}
		}
		LOGGER.debug("Remote source failed for CAS object {}", task.sha1, failure);
	}

	/**
	 * Pulls remaining 4 MiB tiles of a large non-delta platform object concurrently under {@code rangeState}, preserving
	 * the single counted plain GET and falling back cleanly to the sequential loop if the source ignores Range.
	 */
	private void stripeLargePlatform(
			QueuedDownload task,
			DownloadSource source,
			Path partial,
			Sampler sampler,
			HttpFileDownloader.AttemptControl control,
			HttpFileDownloader.RangeState rangeState) throws IOException, InterruptedException {
		List<long[]> remaining = PartialResume.remaining(partial, task.fileSize);
		if (remaining.size() < 2) return;
		List<long[]> halfOpen = new ArrayList<>(remaining.size());
		for (long[] tile : remaining) halfOpen.add(new long[]{tile[0], tile[1] + 1});
		try {
			httpDownloader.fetchRanges(
					source, PartialResume.dataFile(partial), task.fileSize, halfOpen, sampler.progressHook(), control,
					downloadExecutor, rangeState, PLATFORM_STRIPE_WORKERS, (start, endExclusive) -> PartialResume
							.commit(partial, PartialResume.sliceStart(start), task.fileSize));
			// Multi-tile writes are out of order, so ObjectBatch hashes the assembled file from disk.
			task.verifiedSha1 = null;
		} catch (RangeIgnoredException ignored) {
			LOGGER.debug("Platform source ignored Range for striped {}; downloading sequentially", task.name);
		}
	}

	/** Writes requested object ranges into a rebuild file at their offsets, over whichever route the attempt runs on. */
	@FunctionalInterface
	private interface RangeRoute {
		void fetch(Path file, List<long[]> ranges, IntConsumer progress) throws IOException, InterruptedException;
	}

	/**
	 * One ZIP rebuild from the installed object this file most likely updates, tried once per task and only on an empty
	 * staging directory. Afterwards that directory holds either the verified object as whole tiles, so the route's own
	 * transfer finds nothing left to fetch, or nothing of the attempt, so the transfer runs as it always does.
	 */
	private void rebuildFromBase(QueuedDownload task, Path partial, Sampler sampler, RangeRoute fetcher)
			throws IOException, InterruptedException {
		Path base = task.deltaBase;
		task.deltaBase = null;
		if (base == null || PartialResume.presentBytes(partial, task.fileSize) > 0) return;
		Double speed = route.measuredSpeed(task.activeDomain);
		long roundTrip = task.route == Route.HOST && hostTiles != null ? hostTiles.roundTripNanos()
				: httpDownloader.roundTripNanos(task.activeDomain);
		if (!ZipDelta.pays(task.fileSize, speed == null ? 0 : speed, roundTrip)) {
			LOGGER.debug(
					"{} arrives whole within the round trips a rebuild adds ({}/s, {} ms); downloading it whole",
					task.name, ByteFormat.formatSize(speed.longValue()), roundTrip / 1_000_000);
			return;
		}
		Path rebuilt = partial.resolve(REBUILD_FILE);
		AtomicLong wire = new AtomicLong();
		IntConsumer progress = sampler.progressHook();
		IntConsumer counted = bytes -> {
			wire.addAndGet(bytes);
			progress.accept(bytes);
		};
		long reused = -1;
		try {
			reused = ZipDelta
					.build(base, rebuilt, task.fileSize, task.sha1, ranges -> fetcher.fetch(rebuilt, ranges, counted));
			if (reused >= 0) {
				Files.move(rebuilt, PartialResume.dataFile(partial), StandardCopyOption.REPLACE_EXISTING);
				for (long tile = 0; tile < task.fileSize; tile += NetUtils.WIRE_CHUNK_BYTES) {
					PartialResume.commit(partial, tile, task.fileSize);
				}
				// ZipDelta.build already verified the rebuilt file against task.sha1; skip a second full-file hash in ObjectBatch.
				task.verifiedSha1 = task.sha1;
			}
		} catch (HttpFileDownloader.ReroutedAttemptException rerouted) {
			throw rerouted;
		} catch (IOException refused) {
			reused = -1;
			LOGGER.debug("ZIP delta of {} failed; downloading it whole", task.name, refused);
		} finally {
			if (reused < 0) {
				Files.deleteIfExists(rebuilt);
				task.remainingBytes.set(task.fileSize);
			}
		}
		if (reused < 0) return;
		// The bytes the old version supplied are progress without a rate, so they move the bar and never the scheduler.
		long local = task.fileSize - wire.get();
		speedometer.addSilentBytes(local);
		task.remainingBytes.addAndGet(-local);
		LOGGER.info(
				"[download] Rebuilt {} from its installed version: {} of {} over the wire", task.name,
				ByteFormat.formatSize(wire.get()), ByteFormat.formatSize(task.fileSize));
	}

	private void markDeadLink(QueuedDownload task) {
		if (!metadataFetcher.markDeadPlatformLink(task.sha1, task.murmur, task.fileType)) return;
		task.needsMetadataRefetch = true;
		LOGGER.warn(
				"Dead platform link for CAS object {}; its metadata will be refetched before the next attempt",
				task.sha1);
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
	private void downloadFromHost(QueuedDownload task, Path partial, Sampler sampler) {
		transport
				.downloadObject(
						task.sha1.getBytes(StandardCharsets.UTF_8), partial, task.fileSize, sampler.progressHook())
				.whenComplete((path, error) -> {
					sampler.flush();
					Attempt ending = () -> hostOutcome(task, partial, error);
					try {
						hostExecutor.execute(() -> runAttempt(task, ending));
					} catch (RejectedExecutionException rejected) {
						runAttempt(task, ending); // shutdown: end the task inline rather than zombie it
					}
				});
	}

	private AttemptOutcome hostOutcome(QueuedDownload task, Path partial, Throwable error) {
		if (error == null) return promoted(task, partial);
		Throwable failure = Throwables.unwrap(error);
		if (cancelled || failure instanceof InterruptedException) return AttemptOutcome.CANCELLED;
		task.lastFailureCategory = categoryFor(failure);
		if (HttpStatusException.verdictOf(failure) == HttpStatusException.Verdict.STALE_RANGE
				|| failure instanceof LocalStorageException) {
			ObjectBatch.deletePartial(task);
		} else if (task.lastFailureCategory == FailureCategory.REMOTE_SOURCE) {
			LOGGER.debug("Remote source failed for CAS object {}", task.sha1, failure);
		}
		return AttemptOutcome.FAILED;
	}

	/** A refused certificate is final for the endpoint; every other transfer failure is a remote or local verdict. */
	private static FailureCategory categoryFor(Throwable failure) {
		if (failure instanceof CertificateRejectedException) return FailureCategory.TRUST_REJECTED;
		if (failure instanceof LocalStorageException) return FailureCategory.LOCAL_STORAGE;
		return FailureCategory.REMOTE_SOURCE;
	}

	/** Hands the task's join permit back unless it goes out again, whatever a callback or a refetch throws. */
	private void finishTask(QueuedDownload task, AttemptOutcome outcome) {
		queue.finish(task.sha1);
		// A failed attempt counts against the domain that served it; a reroute and a cancellation charge nobody.
		if (outcome == AttemptOutcome.FAILED) task.domainFailures.merge(bookedDomain(task), 1, Integer::sum);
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
			queueDrained = queue.inFlight.isEmpty() && queue.queued.isEmpty();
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
		boolean finalVerdict = task.lastFailureCategory == FailureCategory.LOCAL_STORAGE
				|| task.lastFailureCategory == FailureCategory.TRUST_REJECTED;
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
		for (HttpFileDownloader.AttemptControl control : liveAttempts) control.cancel();
		batch.close();
		if (transport != null) transport.abortTransfers();
		int total;
		synchronized (this) {
			LOGGER.info(
					"Cancelling the download run: {} queued, {} in-flight", queue.queued.size(), queue.inFlight.size());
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
		return queue.inFlight.values().stream().map(task -> task.name).toList();
	}

	public boolean isCancelled() {
		return cancelled;
	}

	/** The domain this attempt's bytes and backlog belong to: dispatch fixes it, the burned-budget fallback moves it to the host. */
	static String bookedDomain(QueuedDownload task) {
		return task.route == Route.HOST ? HOST_DOMAIN : task.activeDomain;
	}

	/** Whether the host wire can still serve this task; the caller still owns the transport check. */
	static boolean hostRouteAvailable(QueuedDownload task) {
		if (task.domainFailures.getOrDefault(HOST_DOMAIN, 0) >= MAX_DOWNLOAD_ATTEMPTS) return false;
		// A task with no explicit host source falls back to the host wire once every platform domain has burned its budget.
		return task.sources.isEmpty() || task.domains.contains(HOST_DOMAIN) || !platformRouteAvailable(task);
	}

	/** Whether any platform source still has attempt budget. */
	static boolean platformRouteAvailable(QueuedDownload task) {
		for (String domain : task.domains) {
			if (!HOST_DOMAIN.equals(domain) && task.domainFailures.getOrDefault(domain, 0) < MAX_DOWNLOAD_ATTEMPTS) {
				return true;
			}
		}
		return false;
	}

	/**
	 * The run's dispatch queue and in-flight ledger. The pending order is guarded by the manager's monitor; the in-flight
	 * maps are concurrent because a worker finishes its task without taking that monitor. hostQueued keeps a saturated
	 * platform pool from rescanning a wave of platform-only work every time a host-capable task might be available.
	 */
	static final class Queue {
		private final Set<String> queued = new HashSet<>();
		private final Map<String, QueuedDownload> inFlight = new ConcurrentHashMap<>();
		private final Map<String, QueuedDownload> platformInFlight = new ConcurrentHashMap<>();
		private static final Comparator<QueuedDownload> LARGEST_FIRST = Comparator
				.comparingLong((QueuedDownload task) -> task.fileSize)
				.reversed()
				.thenComparingInt(task -> task.seq);
		private final PriorityQueue<QueuedDownload> order = new PriorityQueue<>(LARGEST_FIRST);
		private int hostQueued;

		void enqueue(QueuedDownload task) {
			queued.add(task.sha1);
			order.add(task);
			if (hostRouteAvailable(task)) hostQueued++;
		}

		QueuedDownload pollHostDispatchable(boolean hostAvailable) {
			return hostAvailable && hostQueued > 0 ? poll(DownloadManager::hostRouteAvailable) : null;
		}

		/** Hands out the largest queued task that passes the predicate; skipped entries return to the order untouched. */
		QueuedDownload poll(Predicate<QueuedDownload> dispatchable) {
			List<QueuedDownload> skipped = new ArrayList<>();
			QueuedDownload chosen = null;
			for (QueuedDownload candidate; (candidate = order.poll()) != null;) {
				if (dispatchable.test(candidate)) {
					chosen = candidate;
					break;
				}
				skipped.add(candidate);
			}
			order.addAll(skipped);
			if (chosen == null) return null;
			queued.remove(chosen.sha1);
			if (hostRouteAvailable(chosen)) hostQueued--;
			return chosen;
		}

		void start(QueuedDownload task) {
			inFlight.put(task.sha1, task);
			if (task.route == Route.PLATFORM) platformInFlight.put(task.sha1, task);
			else platformInFlight.remove(task.sha1);
		}

		void finish(String sha1) {
			platformInFlight.remove(sha1);
			inFlight.remove(sha1);
		}

		List<QueuedDownload> platformInFlightTasks() {
			return platformInFlight.isEmpty() ? List.of() : List.copyOf(platformInFlight.values());
		}

		/** How many running attempts share {@code domain}, at least the one that asks. */
		int attemptsOn(String domain) {
			int attempts = 0;
			for (QueuedDownload task : inFlight.values()) {
				if (domain.equals(bookedDomain(task))) attempts++;
			}
			return Math.max(1, attempts);
		}

		/** Bytes still owed by every in-flight task, per domain; the scheduler's backlog input. */
		Map<String, Long> inFlightBacklog() {
			Map<String, Long> backlog = new HashMap<>();
			for (QueuedDownload task : inFlight.values()) {
				backlog.merge(bookedDomain(task), Math.max(0, task.remainingBytes.get()), Long::sum);
			}
			return backlog;
		}

		void clearQueued() {
			queued.clear();
			order.clear();
			hostQueued = 0;
		}
	}

	/**
	 * Everything one attempt's written bytes mean: global progress, the bytes still owed for the backlog, and the interval
	 * sample the scheduler estimates the domain's speed from plus the trickle floor this attempt's body fuse runs with.
	 * The state is atomics because the host hook runs concurrently on up to five lane reader threads.
	 */
	private static final class Sampler {
		// One sample window per attempt, anchored at the first byte so TLS and head latency never pollute it.
		static final long SPEED_SAMPLE_WINDOW_NANOS = Duration.ofSeconds(10).toNanos();

		private final RoutePolicy route;
		private final QueuedDownload task;
		private final IntConsumer progress;
		final long rateFuseFloor;
		private final ToIntFunction<String> attemptsOn;
		private final Runnable sampleReported;
		private final long sampleWindowNanos;
		private final AtomicLong windowStartNanos = new AtomicLong();
		private final AtomicLong windowBytes = new AtomicLong();

		Sampler(RoutePolicy route, QueuedDownload task, IntConsumer progress, long rateFuseFloor,
				ToIntFunction<String> attemptsOn, Runnable sampleReported, long sampleWindowNanos) {
			this.route = route;
			this.task = task;
			this.progress = progress;
			this.rateFuseFloor = rateFuseFloor;
			this.attemptsOn = attemptsOn;
			this.sampleReported = sampleReported;
			this.sampleWindowNanos = sampleWindowNanos;
		}

		IntConsumer progressHook() {
			return bytes -> {
				progress.accept(bytes);
				task.remainingBytes.addAndGet(-bytes);
				onBytes(bytes);
			};
		}

		private void onBytes(int bytes) {
			long now = System.nanoTime();
			windowStartNanos.compareAndSet(0, now);
			windowBytes.addAndGet(bytes);
			// A ripe window is reported and restarted; the winner of the start swap reports, concurrent lanes move on.
			long start = windowStartNanos.get();
			if (start == 0 || now - start < sampleWindowNanos) return;
			if (!windowStartNanos.compareAndSet(start, now)) return;
			report(windowBytes.getAndSet(0), now - start);
		}

		void flush() {
			long start = windowStartNanos.get();
			if (start == 0) return;
			long now = System.nanoTime();
			// The difference is the only comparison that stays right at every nanoTime origin, including one past Long.MAX.
			if (now - start <= 0) return;
			report(windowBytes.getAndSet(0), now - start);
		}

		private void report(long bytes, long durationNanos) {
			if (bytes <= 0 || durationNanos <= 0) return;
			// A fresh estimate is the only thing the rescue policy reads, so the run is pumped whenever one lands.
			String domain = bookedDomain(task);
			if (route.report(domain, bytes, durationNanos, attemptsOn.applyAsInt(domain))) sampleReported.run();
		}
	}
}
