package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.delta.ZipDelta;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.utils.ByteFormat;

/** Builds an archive from the installed version it updates and fetches only the parts that changed, on either route. */
final class BaseRebuild {
	private static final Logger LOGGER = LogManager.getLogger(BaseRebuild.class);
	/** The rebuild's own file in the object's staging directory; no tile scan reads that name. */
	private static final String REBUILD_FILE = "rebuild";

	private final RoutePolicy route;
	private final Speedometer speedometer;

	BaseRebuild(RoutePolicy route, Speedometer speedometer) {
		this.route = route;
		this.speedometer = speedometer;
	}

	/** Writes requested object ranges into a rebuild file at their offsets, over whichever route the attempt runs on. */
	@FunctionalInterface
	interface RangeRoute {
		void fetch(Path file, List<long[]> ranges, IntConsumer progress) throws IOException, InterruptedException;
	}

	/**
	 * One ZIP rebuild from the installed object this file most likely updates, tried once per task and only on an empty
	 * staging directory. Afterwards that directory holds either the verified object as whole tiles, so the route's own
	 * transfer finds nothing left to fetch, or nothing of the attempt, so the transfer runs as it always does.
	 */
	void run(QueuedDownload task, Path partial, SpeedSampler sampler, long roundTripNanos, RangeRoute fetcher)
			throws IOException, InterruptedException {
		Path base = task.deltaBase;
		task.deltaBase = null;
		if (base == null || PartialResume.presentBytes(partial, task.fileSize) > 0) return;
		Double speed = route.measuredSpeed(task.bookedDomain());
		if (!ZipDelta.pays(task.fileSize, speed == null ? 0 : speed, roundTripNanos)) {
			LOGGER.debug(
					"{} arrives whole within the round trips a rebuild adds ({}/s, {} ms); downloading it whole",
					task.name, ByteFormat.formatSize(speed.longValue()), roundTripNanos / 1_000_000);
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
			reused = ZipDelta.build(
					base, rebuilt, task.fileSize, task.sha1, task.expectedSha512,
					ranges -> fetcher.fetch(rebuilt, ranges, counted));
			if (reused >= 0) {
				Files.move(rebuilt, PartialResume.dataFile(partial), StandardCopyOption.REPLACE_EXISTING);
				for (long tile = 0; tile < task.fileSize; tile += NetUtils.WIRE_CHUNK_BYTES) {
					PartialResume.commit(partial, tile, task.fileSize);
				}
				// ZipDelta.build already verified the rebuilt file against task.sha1 (and expectedSha512 when present).
				task.verifiedSha1 = task.sha1;
				task.verifiedSha512 = task.expectedSha512;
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
}
