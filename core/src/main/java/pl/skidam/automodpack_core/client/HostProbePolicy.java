package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.PartialResume;

/**
 * Chooses whether and where the host wire may run one bounded probe. It takes the last large tile the platform has not
 * reached, just as the first probe always has; when every platform file is at most one 4 MiB tile or its far tail is
 * smaller than the minimum sample, it falls back to one bounded tile anywhere in the file, safe because the probe writes
 * the same object bytes and the existing {@code .done} marker race settles the commit. A tile below
 * {@link RoutePolicy#MIN_SAMPLE_BYTES} is never chosen, so the probe can report a real sample instead of looping through
 * {@code TOO_LITTLE}.
 */
final class HostProbePolicy {
	record Candidate(QueuedDownload task, long tileStart) {}

	private final RoutePolicy route;
	private final Path stagingDirectory;

	HostProbePolicy(RoutePolicy route, Path stagingDirectory) {
		this.route = route;
		this.stagingDirectory = stagingDirectory;
	}

	Optional<Candidate> choose(List<QueuedDownload> platformInFlight) {
		if (platformInFlight == null || platformInFlight.isEmpty()) return Optional.empty();
		for (QueuedDownload task : platformInFlight) {
			if (task.route != QueuedDownload.Route.PLATFORM || !route.worthProbing(task.domains)) continue;
			try {
				long tile = tileToProbe(PartialResume.directory(stagingDirectory, task.sha1), task.fileSize);
				if (tile >= 0) return Optional.of(new Candidate(task, tile));
			} catch (IOException ignored) {
				// A task whose staging directory cannot be listed is not a probe candidate; another may be.
			}
		}
		return Optional.empty();
	}

	/** The tile start to probe, or -1 when the file carries no whole tile large enough to measure. */
	static long tileToProbe(Path sliceDirectory, long fileSize) throws IOException {
		if (fileSize < RoutePolicy.MIN_SAMPLE_BYTES) return -1;
		PartialResume.Tiles tiles = PartialResume.scan(sliceDirectory, fileSize);
		long frontier = tiles.nextByte();
		long last = (fileSize - 1) / NetUtils.WIRE_CHUNK_BYTES * (long) NetUtils.WIRE_CHUNK_BYTES;
		for (long start = last; start >= frontier && start >= 0; start -= NetUtils.WIRE_CHUNK_BYTES) {
			if (PartialResume.sliceLength(start, fileSize) < RoutePolicy.MIN_SAMPLE_BYTES) continue;
			if (tiles.whole(start)) continue;
			return start;
		}
		for (long start = last; start >= 0; start -= NetUtils.WIRE_CHUNK_BYTES) {
			if (PartialResume.sliceLength(start, fileSize) < RoutePolicy.MIN_SAMPLE_BYTES) continue;
			if (tiles.whole(start)) continue;
			return start;
		}
		return -1;
	}
}
