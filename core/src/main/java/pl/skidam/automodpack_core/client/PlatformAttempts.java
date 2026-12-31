package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.client.DownloadManager.AttemptOutcome;
import pl.skidam.automodpack_core.client.DownloadManager.FailureCategory;
import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.platforms.FetchManager;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.LocalStorageException;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.protocol.RangeUnusableException;
import pl.skidam.automodpack_core.utils.HashUtils;

/** A run's pulls from Modrinth and CurseForge: one blocking attempt at a time per worker, and what each failure costs its source. */
final class PlatformAttempts {
	private static final Logger LOGGER = LogManager.getLogger(PlatformAttempts.class);

	// Receipt (live Modrinth 30.7 MiB create-fabric +22%: 64.8 -> 79.1 MiB/s; live CurseForge 18.2 MiB create +39%:
	// 65.9 -> 91.9 MiB/s; local 32 MiB @ 50 ms RTT, 25 Mbps/stream: 3.90x faster): striping large non-delta platform
	// objects across 4 MiB tiles hides single-flow throttling and loss stalls while staying inside the shared stream cap.
	static final long PLATFORM_STRIPE_MIN_BYTES = 16L * 1024 * 1024;
	static final int PLATFORM_STRIPE_WORKERS = 4;

	private final HttpFileDownloader http = new HttpFileDownloader();
	private final BaseRebuild rebuild;
	private final FetchManager metadataFetcher;
	private final ExecutorService rangePool;
	/** Every platform body that holds a worker, so cancelling the run closes all of them instead of waiting out each request timeout. */
	private final Set<HttpFileDownloader.AttemptControl> liveAttempts = ConcurrentHashMap.newKeySet();
	private volatile boolean cancelled;

	PlatformAttempts(BaseRebuild rebuild, FetchManager metadataFetcher, ExecutorService rangePool) {
		this.rebuild = rebuild;
		this.metadataFetcher = metadataFetcher;
		this.rangePool = rangePool;
	}

	void cancelAll() {
		cancelled = true;
		for (HttpFileDownloader.AttemptControl control : liveAttempts) control.cancel();
	}

	/** One blocking platform pull behind the stored partial; the host transport is not involved. */
	AttemptOutcome run(QueuedDownload task, DownloadSource source, Path partial, SpeedSampler sampler)
			throws IOException, InterruptedException {
		HttpFileDownloader.AttemptControl control = new HttpFileDownloader.AttemptControl();
		liveAttempts.add(control);
		task.attemptControl = control;
		// A cancel that lands between the executor's check and this registration is latched here, so the body cannot open unclosed.
		if (cancelled) control.cancel();
		try {
			HttpFileDownloader.RangeState rangeState = new HttpFileDownloader.RangeState(task.platformCounted, partial);
			rebuild.run(
					task, partial, sampler, http.roundTripNanos(task.activeDomain),
					(file, ranges, progress) -> http.fetchRanges(
							source, file, task.fileSize, ranges, progress, control, rangePool, rangeState));
			if (task.fileSize >= PLATFORM_STRIPE_MIN_BYTES) {
				stripeLargePlatform(task, source, partial, sampler, control, rangeState);
			}
			// A request stops at a tile the other side already filled, so one attempt can be several requests.
			while (true) {
				PartialResume.Tiles tiles = PartialResume.scan(partial, task.fileSize);
				long offset = tiles.nextByte();
				if (offset >= task.fileSize) return AttemptOutcome.COMPLETED;
				HashUtils.ContentDigests streamed = http.downloadDigests(
						source, partial, task.fileSize, offset, tiles.stopBefore(offset), sampler.progressHook(),
						sampler.rateFuseFloor, control);
				if (streamed != null) {
					task.verifiedSha1 = streamed.sha1();
					task.verifiedSha512 = streamed.sha512();
				}
			}
		} catch (HttpFileDownloader.ReroutedAttemptException rerouted) {
			// A slow domain is not a broken one: this cancel was the rescue's own verdict, charged to nobody.
			return AttemptOutcome.REROUTED;
		} catch (IOException e) {
			task.lastFailureCategory = FailureCategory.of(e);
			recordPlatformFailure(task, source, e);
			return AttemptOutcome.FAILED;
		} finally {
			liveAttempts.remove(control);
			task.attemptControl = null;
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
						task.domainFailures
								.merge(task.activeDomain, DownloadManager.MAX_DOWNLOAD_ATTEMPTS, Integer::sum);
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
	 * the single counted plain GET and falling back cleanly to the sequential loop if the source serves no usable ranges.
	 */
	private void stripeLargePlatform(
			QueuedDownload task,
			DownloadSource source,
			Path partial,
			SpeedSampler sampler,
			HttpFileDownloader.AttemptControl control,
			HttpFileDownloader.RangeState rangeState) throws IOException, InterruptedException {
		List<long[]> remaining = PartialResume.remaining(partial, task.fileSize);
		if (remaining.size() < 2) return;
		List<long[]> halfOpen = new ArrayList<>(remaining.size());
		for (long[] tile : remaining) halfOpen.add(new long[]{tile[0], tile[1] + 1});
		try {
			http.fetchRanges(
					source, PartialResume.dataFile(partial), task.fileSize, halfOpen, sampler.progressHook(), control,
					rangePool, rangeState, PLATFORM_STRIPE_WORKERS, (start, endExclusive) -> PartialResume
							.commit(partial, PartialResume.sliceStart(start), task.fileSize));
			// Multi-tile writes are out of order, so ObjectBatch hashes the assembled file from disk.
			task.verifiedSha1 = null;
			task.verifiedSha512 = null;
		} catch (RangeUnusableException ignored) {
			LOGGER.debug("Platform source serves no usable ranges for striped {}; downloading sequentially", task.name);
		}
	}

	private void markDeadLink(QueuedDownload task) {
		if (!metadataFetcher.markDeadPlatformLink(task.sha1, task.murmur, task.fileType)) return;
		task.needsMetadataRefetch = true;
		LOGGER.warn(
				"Dead platform link for CAS object {}; its metadata will be refetched before the next attempt",
				task.sha1);
	}
}
