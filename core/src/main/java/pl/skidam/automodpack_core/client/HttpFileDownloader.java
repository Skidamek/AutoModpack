package pl.skidam.automodpack_core.client;

import static pl.skidam.automodpack_core.platforms.CurseForgeAPI.CDN_HOST;
import static pl.skidam.automodpack_core.platforms.CurseForgeAPI.summonKey;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.net.DownloadSource;
import pl.skidam.automodpack_core.net.RateFuse;
import pl.skidam.automodpack_core.protocol.ContentRange;
import pl.skidam.automodpack_core.protocol.HttpClientPool;
import pl.skidam.automodpack_core.protocol.HttpStatusException;
import pl.skidam.automodpack_core.protocol.LocalFileWriter;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.NetworkTimings;
import pl.skidam.automodpack_core.protocol.ObjectSizeMismatchException;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.protocol.RangeIgnoredException;
import pl.skidam.automodpack_core.protocol.WireCodec;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

public class HttpFileDownloader {

	private static final Logger LOGGER = LogManager.getLogger();

	private static final ThreadLocal<byte[]> READ_BUFFERS = ThreadLocal
			.withInitial(() -> new byte[NetUtils.READ_BUFFER_BYTES]);

	// The body-stall tripwire, the same receipt as the wire's TRANSFER_WRITE_STALL_TIMEOUT: a CDN body that delivers
	// zero bytes for 90 s is gone. A live link resets the window with every read - at the receipted drain floor
	// (~31 KB/s) a 512 KiB read completes every ~17 s, 5x inside the window. Tripping closes the body under its reader
	// and the retry ladder recovers it. The watchdog tick is the shared trickle-rate window from NetworkTimings.
	// The trickle floor is NetworkTimings' one canonical floor, and it judges the link, not one body: every platform body in
	// flight shares the player's link, so a body trips only when its rate times the bodies in flight stays under the
	// floor. Twelve workers and their rebuild ranges then trickle no earlier than one body would, and a body that
	// stops delivering still meets the stall fuse. Two windows corroborate a trickle: at 4 KiB/s one 15 s window still carries
	// ~60 KB, 8x the read granularity.
	private static final int CORROBORATING_WINDOWS = 2;
	// Current Modrinth counts only a plain GET with no Range header; ranged 206 responses do not count. The counted
	// request reads one byte, stages it at offset 0, and closes; it runs beside the first range wave, and a whole-download
	// fallback resumes behind that byte instead of fetching byte 0 again.
	private static final int COUNTED_PREFIX_BYTES = 1;
	// Receipt (live Modrinth, gigabit link, 2026-12-18): rebuilding iris (18 ranges) took 150 ms at 4 ranges in flight,
	// 102 at 8, 79 at 16 and 65 at 32 against a 51-109 ms whole download, while create (32 MB) rebuilt in about 210 ms
	// at every width against 600 for the whole jar. 16 keeps most of the gain.
	static final int RANGE_PARALLELISM = 16;
	// Receipt (live Modrinth, 2026-12-18): the JDK client fails every HTTP/2 stream past the server's 100 on one
	// connection with "too many concurrent streams" instead of queueing it (50 at once: all fine; 120: 20 failed; 250:
	// 150 failed). PLATFORM_WORKERS rebuilds at RANGE_PARALLELISM want up to 192, so every platform body takes a permit
	// first. 64 keeps four full-width rebuilds in flight and stays far under 100.
	static final int MAX_PLATFORM_STREAMS = 64;
	private static final Semaphore STREAMS = new Semaphore(MAX_PLATFORM_STREAMS, true);

	// The fastest request-to-headers time each host has answered: a warm connection's round trip, since the first one also
	// carried the TCP and TLS handshakes. Kept for this downloader's life, like the speeds RoutePolicy measures.
	private final Map<String, Long> roundTrips = new ConcurrentHashMap<>();

	/** One active platform body watched by the single 15 s watchdog tick (zero per-request ScheduledFuture churn). */
	private static final class BodyWatch {
		final Object fileName;
		final RateFuse trickleFuse;
		volatile long lastProgressNanos = System.nanoTime();

		BodyWatch(Object fileName, RateFuse trickleFuse) {
			this.fileName = fileName;
			this.trickleFuse = trickleFuse;
		}
	}

	private static final Map<InputStream, BodyWatch> ACTIVE_BODIES = new ConcurrentHashMap<>();
	/** The one daemon checker for every in-flight platform body; it lives as long as the JVM, like NET_EXECUTOR. */
	private static final ScheduledExecutorService BODY_STALL_WATCHDOG = startBodyStallWatchdog();

	private static ScheduledExecutorService startBodyStallWatchdog() {
		ScheduledExecutorService watchdog = Executors
				.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpackBodyStallFuse"));
		watchdog.scheduleWithFixedDelay(
				HttpFileDownloader::checkActiveBodies, NetworkTimings.STALL_FUSE_TICK_SECONDS,
				NetworkTimings.STALL_FUSE_TICK_SECONDS, TimeUnit.SECONDS);
		return watchdog;
	}

	private static void checkActiveBodies() {
		long now = System.nanoTime();
		long timeoutNanos = NetworkTimings.TRANSFER_WRITE_STALL_TIMEOUT.toNanos();
		ACTIVE_BODIES.forEach((body, watch) -> {
			if (now - watch.lastProgressNanos < timeoutNanos) {
				if (watch.trickleFuse != null) watch.trickleFuse.tick();
				return;
			}
			LOGGER.warn(
					"The platform download body of {} delivered no bytes for {} s; closing it for the retry ladder",
					watch.fileName, NetworkTimings.TRANSFER_WRITE_STALL_TIMEOUT.toSeconds());
			NetUtils.closeQuietly(body);
		});
	}

	/**
	 * Downloads a file from a URL to a target path using HTTP/2 if available, with the client-side fuses armed.
	 * Blocks the calling thread (designed for use in Worker Threads).
	 *
	 * @param rateFuseFloorBytesPerSecond
	 *            The trickle fuse floor over pre-decode body bytes; 0 keeps it off. Arm it only when a reroute exists
	 *            behind the burned attempt.
	 * @throws HttpStatusException
	 *             If the stored partial cannot serve as the resume prefix (the server cannot answer from the offset), with verdict
	 *             {@code STALE_RANGE}.
	 * @throws ReroutedAttemptException
	 *             If somebody cancelled the attempt: the rescue's own verdict, not a failure of the source.
	 */
	public String download(
			DownloadSource source,
			Path target,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control) throws IOException, InterruptedException {
		return pull(
				source, target, false, fileSize, offset, stopAt, progressAction, rateFuseFloorBytesPerSecond, control,
				null);
	}

	/**
	 * Fetches every {@code [start, endExclusive)} range of the object into {@code file} at the same offsets, at most
	 * {@link #RANGE_PARALLELISM} at once on {@code executor}. Only an exact 206 counts: a server ignoring Range fails the
	 * fetch with {@link RangeIgnoredException} instead of sending the whole object.
	 */
	public void fetchRanges(
			DownloadSource source,
			Path file,
			long fileSize,
			List<long[]> ranges,
			IntConsumer progressAction,
			AttemptControl control,
			Executor executor) throws IOException, InterruptedException {
		fetchRanges(
				source, file, fileSize, ranges, progressAction, control, executor,
				new RangeState(new AtomicBoolean(true)));
	}

	/**
	 * The same ranged fetch with the task's author-count state: the counted plain GET runs beside the first range
	 * wave, and its first byte is staged and seeded so no later request starts at byte 0 again.
	 */
	public void fetchRanges(
			DownloadSource source,
			Path file,
			long fileSize,
			List<long[]> ranges,
			IntConsumer progressAction,
			AttemptControl control,
			Executor executor,
			RangeState state) throws IOException, InterruptedException {
		fetchRanges(source, file, fileSize, ranges, progressAction, control, executor, state, RANGE_PARALLELISM);
	}

	/** Callback invoked as soon as one {@code [start, endExclusive)} range finishes writing to disk. */
	@FunctionalInterface
	public interface RangeCompleteCallback {
		void onComplete(long start, long endExclusive) throws IOException;
	}

	/** The same ranged fetch with a caller-chosen concurrency cap (bounded by {@link #RANGE_PARALLELISM} and {@link #MAX_PLATFORM_STREAMS}). */
	public void fetchRanges(
			DownloadSource source,
			Path file,
			long fileSize,
			List<long[]> ranges,
			IntConsumer progressAction,
			AttemptControl control,
			Executor executor,
			RangeState state,
			int maxParallelism) throws IOException, InterruptedException {
		fetchRanges(source, file, fileSize, ranges, progressAction, control, executor, state, maxParallelism, null);
	}

	/**
	 * The same ranged fetch with an optional per-range completion callback so tile striping can commit finished tiles
	 * immediately for crash/cancel resumability. The range behind the counted byte 0 starts only once that byte is staged,
	 * so an interrupted attempt never leaves a hole the resume scan would read as data.
	 */
	public void fetchRanges(
			DownloadSource source,
			Path file,
			long fileSize,
			List<long[]> ranges,
			IntConsumer progressAction,
			AttemptControl control,
			Executor executor,
			RangeState state,
			int maxParallelism,
			RangeCompleteCallback onRangeComplete) throws IOException, InterruptedException {
		DownloadSource resolved = rangeSource(source, file, fileSize, control, state);
		boolean count = state.needsCount();
		int prefix = count ? COUNTED_PREFIX_BYTES : state.prefixLength();
		Queue<long[]> work = new ConcurrentLinkedQueue<>(state.withoutPrefix(ranges, prefix));
		List<CompletableFuture<Void>> runs = new ArrayList<>();
		long[] first = work.peek();
		long[] behindCount = count && first != null && first[0] == prefix ? work.poll() : null;
		int cap = Math.max(1, Math.min(maxParallelism, RANGE_PARALLELISM));
		int workers = count ? Math.min(cap, work.size() + 1) : Math.min(cap, work.size());
		for (int i = 0; i < workers; i++) {
			boolean counts = count && i == 0;
			runs.add(CompletableFuture.runAsync(() -> {
				try {
					if (counts) countOnce(resolved, fileSize, control, state);
					for (long[] range = counts && behindCount != null ? behindCount
							: work.poll(); range != null; range = work.poll()) {
						pull(resolved, file, true, fileSize, range[0], range[1], progressAction, 0, control, state);
						if (onRangeComplete != null) onRangeComplete.onComplete(range[0], range[1]);
					}
				} catch (IOException | InterruptedException e) {
					work.clear();
					throw new CompletionException(e);
				}
			}, executor));
		}
		CompletableFuture<Void> all = CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new));
		try {
			all.get();
		} catch (InterruptedException interrupted) {
			// Close every in-flight body and wait for workers to close their file handles before returning so
			// Windows NTFS can delete the staging file cleanly in the caller's finally block.
			work.clear();
			if (control != null) control.cancel();
			awaitUninterruptibly(all);
			Thread.currentThread().interrupt();
			throw interrupted;
		} catch (ExecutionException e) {
			Throwable cause = Throwables.unwrap(e);
			if (cause instanceof IOException io) throw io;
			if (cause instanceof InterruptedException interrupted) throw interrupted;
			throw new IOException("Range fetch failed for " + file.getFileName(), cause);
		}
		state.seedPrefix(file);
	}

	/**
	 * The counted request: one plain GET with no Range for every platform source. It reads one byte, stages it at
	 * offset 0, and closes; a failed rebuild's whole-download fallback resumes behind byte 0 with bytes=1-.
	 */
	private void countOnce(DownloadSource source, long fileSize, AttemptControl control, RangeState state)
			throws IOException, InterruptedException {
		if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
		URI uri = parseUri(source);
		STREAMS.acquire();
		try {
			HttpRequest request = HttpRequest.newBuilder(uri)
					.header("User-Agent", NetUtils.userAgent())
					.header("Accept-Encoding", "identity")
					.timeout(NetworkTimings.NETWORK_TIMEOUT)
					.GET()
					.build();
			long sent = System.nanoTime();
			HttpResponse<InputStream> response = HttpClientPool.stream(request, true);
			roundTrips.merge(uri.getHost(), System.nanoTime() - sent, Math::min);
			OutputStream staged = null;
			try (InputStream rawIn = response.body()) {
				int status = response.statusCode();
				if (status != 200) {
					throw HttpStatusException.of(
							status, false, NetworkTimings
									.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)));
				}
				requireIdentityCoding(response.headers(), uri.getPath());
				if (response.headers().firstValue("Content-Range").isPresent()) {
					throw new IOException(
							"HTTP 200 for a counted download of " + uri.getPath() + " carried Content-Range");
				}
				long declared = response.headers().firstValueAsLong("Content-Length").orElse(fileSize);
				if (declared != fileSize) {
					throw new ObjectSizeMismatchException(declared, fileSize, uri.getPath());
				}
				state.observeEtag(response.headers().firstValue("ETag").orElse(null), uri.getPath());
				ACTIVE_BODIES.put(rawIn, new BodyWatch(uri.getPath(), null));
				if (control != null) control.attach(rawIn);
				try {
					Path staging = state.stagingDirectory();
					if (staging != null) staged = PartialResume.writer(staging, fileSize, 0);
					int first = rawIn.read();
					if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
					if (first < 0) {
						throw new IOException("The counted download of " + uri.getPath() + " returned no body");
					}
					byte[] prefix = {(byte) first};
					if (staged != null) staged.write(prefix);
					state.rememberPrefix(prefix);
					state.markCounted();
				} catch (IOException e) {
					if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
					throw e;
				} finally {
					ACTIVE_BODIES.remove(rawIn);
					if (control != null) control.detach(rawIn);
				}
			} finally {
				if (staged != null) staged.close();
			}
		} finally {
			STREAMS.release();
		}
	}

	/** One rebuild's author-count and validator state: whether the platform counted the update, the staged byte at offset 0, and the observed ETag. */
	public static final class RangeState {
		private final AtomicBoolean counted;
		private final Path stagingDirectory;
		private byte[] prefix = new byte[0];
		private Path seededFile;
		private String etag;
		private DownloadSource resolvedSource;

		public RangeState(AtomicBoolean counted) {
			this(counted, null);
		}

		RangeState(AtomicBoolean counted, Path stagingDirectory) {
			this.counted = counted;
			this.stagingDirectory = stagingDirectory;
		}

		boolean needsCount() {
			return !this.counted.get();
		}

		void markCounted() {
			this.counted.set(true);
		}

		Path stagingDirectory() {
			return this.stagingDirectory;
		}

		synchronized void rememberPrefix(byte[] bytes) {
			this.prefix = bytes.clone();
		}

		synchronized int prefixLength() {
			return this.prefix.length;
		}

		/** Copies the counted first byte into a rebuild file at offset 0, once per file. */
		synchronized void seedPrefix(Path file) throws IOException {
			if (this.prefix.length == 0 || file.equals(this.seededFile)) return;
			try (OutputStream out = LocalFileWriter.openAt(file, 0)) {
				out.write(this.prefix);
			}
			this.seededFile = file;
		}

		/** Drops the part of a range at [0, prefix) already supplied by the counted download. */
		synchronized List<long[]> withoutPrefix(List<long[]> ranges, int prefixBytes) {
			if (prefixBytes <= 0) return ranges;
			List<long[]> adjusted = new ArrayList<>();
			for (long[] range : ranges) {
				long start = range[0] == 0 ? prefixBytes : range[0];
				if (start < range[1]) adjusted.add(new long[]{start, range[1]});
			}
			return adjusted;
		}

		/** Records the first non-empty ETag seen for this rebuild and refuses any later response whose ETag drifted. */
		synchronized void observeEtag(String rawEtag, Object label) throws IOException {
			if (rawEtag == null) return;
			String trimmed = rawEtag.trim();
			if (trimmed.isEmpty()) return;
			if (this.etag == null) {
				this.etag = trimmed;
			} else if (!this.etag.equals(trimmed)) {
				throw new IOException("ETag drifted for " + label + " from " + this.etag + " to " + trimmed);
			}
		}

		/** Strong ETag suitable for RFC 9110 §13.1.5 If-Range, or null when none or only a weak tag was observed. */
		synchronized String ifRangeValue() {
			if (this.etag == null || this.etag.length() < 2) return null;
			return this.etag.charAt(0) == '"' && this.etag.charAt(this.etag.length() - 1) == '"' ? this.etag : null;
		}

		synchronized DownloadSource resolvedSource() {
			return this.resolvedSource;
		}

		synchronized void rememberResolvedSource(DownloadSource source) {
			this.resolvedSource = source;
		}
	}

	/** Where a key-carrying CurseForge redirect points; the key never follows it, and neither does a downgrade to http. */
	private static URI redirectTarget(URI uri, HttpResponse<?> response) throws IOException {
		String location = response.headers()
				.firstValue("Location")
				.orElseThrow(() -> new IOException("HTTP redirect missing Location header"));
		URI target;
		try {
			target = uri.resolve(location);
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid HTTP redirect URI", e);
		}
		if (!"https".equalsIgnoreCase(target.getScheme())) {
			throw new IOException("Refusing CurseForge HTTPS downgrade redirect");
		}
		return target;
	}

	/**
	 * The source every range of one rebuild asks: a CurseForge edge URL resolves its redirect once per rebuild and caches
	 * it on {@code state}, so later waves never pay the edge's extra round trip.
	 */
	private DownloadSource rangeSource(
			DownloadSource source,
			Path file,
			long fileSize,
			AttemptControl control,
			RangeState state) throws IOException, InterruptedException {
		if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
		DownloadSource cached = state == null ? null : state.resolvedSource();
		if (cached != null) return cached;
		URI uri = parseUri(source);
		if (!isAuthenticatedCurseForgeTarget(source, uri)) return source;
		STREAMS.acquire();
		try {
			HttpResponse<InputStream> response = send(source, uri, true, 0, fileSize, fileSize, file, null);
			try (InputStream ignored = response.body()) {
				if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
				int status = response.statusCode();
				if (status >= 400) {
					throw HttpStatusException.of(
							status, false, NetworkTimings
									.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)));
				}
				if (status < 300) {
					throw new IOException("The CurseForge edge answered HTTP " + status + " instead of its redirect");
				}
				DownloadSource resolved = new DownloadSource(
						redirectTarget(uri, response).toString(), source.provider());
				// CurseForge documents that the key on this request attributes the download, but not which of the two hosts
				// counts it. The counted plain GET therefore still runs on the redirect target, so one update sends what
				// one ordinary download sends: the edge request, then one whole-object GET behind it.
				if (state != null) state.rememberResolvedSource(resolved);
				return resolved;
			}
		} finally {
			STREAMS.release();
		}
	}

	private static void awaitUninterruptibly(CompletableFuture<?> future) {
		while (true) {
			try {
				future.get();
				return;
			} catch (InterruptedException ignored) {
				// Keep waiting until every worker closes its file handle; caller restores the interrupt flag.
			} catch (ExecutionException ignored) {
				return;
			}
		}
	}

	/** The minimum round trip measured to {@code host}, or -1 before any answer. */
	public long roundTripNanos(String host) {
		return roundTrips.getOrDefault(host, -1L);
	}

	/** Every platform body holding a permit right now, this one included. */
	static int bodiesInFlight() {
		return Math.max(1, MAX_PLATFORM_STREAMS - STREAMS.availablePermits());
	}

	/** One request under a {@link #MAX_PLATFORM_STREAMS} permit, held until its body is closed. */
	private String pull(
			DownloadSource source,
			Path target,
			boolean exactRange,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control,
			RangeState rangeState) throws IOException, InterruptedException {
		STREAMS.acquire();
		try {
			return transfer(
					source, target, exactRange, fileSize, offset, stopAt, progressAction, rateFuseFloorBytesPerSecond,
					control, rangeState);
		} finally {
			STREAMS.release();
		}
	}

	/** One request: into the staging directory {@code target} with the resume rules, or exactly one range into the file {@code target}. */
	private String transfer(
			DownloadSource source,
			Path target,
			boolean exactRange,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control,
			RangeState rangeState) throws IOException, InterruptedException {
		URI uri = parseUri(source);

		boolean authenticate = isAuthenticatedCurseForgeTarget(source, uri);
		// The key-carrying request never follows a redirect, so the explicit dance below re-sends it without the key;
		// every other source follows redirects in the pool like it always has. Receipt (2026-12-18): edge.forgecdn.net
		// answers every Range request with 404, bytes=0-63 and the resume form bytes=N- alike, while its unranged answer
		// is a 302 to mediafilez.forgecdn.net, which serves exact 206 ranges. So the edge request never carries the
		// range; the redirect target does.
		String ifRange = rangeState == null ? null : rangeState.ifRangeValue();
		boolean rangeSent = !authenticate && (offset > 0 || stopAt < fileSize);
		HttpResponse<InputStream> response = authenticate ? send(source, uri, true, 0, fileSize, fileSize, target, null)
				: send(source, uri, false, offset, stopAt, fileSize, target, ifRange);

		if (authenticate && response.statusCode() >= 300 && response.statusCode() < 400) {
			try (InputStream ignored = response.body()) {
				uri = redirectTarget(uri, response);
			}
			response = send(source, uri, false, offset, stopAt, fileSize, target, ifRange);
			rangeSent = offset > 0 || stopAt < fileSize;
		}
		int statusCode = response.statusCode();
		// The body opens before any header rule can refuse it, so a stale range or an unknown coding closes the JDK stream instead of leaking it.
		try (InputStream rawIn = response.body()) {
			long writeOffset = offset;
			if (statusCode == 206) {
				if (!rangeSent) throw new IOException("HTTP 206 to an unranged request for " + target.getFileName());
				ContentRange range = PartialResume.requireResumeRange(
						statusCode, response.headers().firstValue("Content-Range").orElse(null), offset);
				writeOffset = range.first();
				requireExactPartial(response.headers(), range, offset, Math.min(stopAt, fileSize), fileSize, target);
				if (rangeState != null) {
					rangeState.observeEtag(response.headers().firstValue("ETag").orElse(null), target.getFileName());
				}
			} else if (statusCode != 200) {
				throw HttpStatusException.of(
						statusCode, rangeSent, NetworkTimings
								.parseRetryAfterMillis(response.headers().firstValue("Retry-After").orElse(null)));
			} else if (exactRange) {
				throw new RangeIgnoredException(source.url());
			} else if (offset > 0) {
				LOGGER.debug(
						"Server ignored the Range header for {}; pulling the whole object from zero",
						target.getFileName());
				PartialResume.delete(target);
				writeOffset = 0;
			}
			WireCodec codec = exactRange ? null
					: WireCodec.responseCoding(response.headers().firstValue("Content-Encoding").orElse(null));
			RateFuse trickleFuse = rateFuseFloorBytesPerSecond <= 0 ? null
					: new RateFuse(
							() -> Math.max(1L, rateFuseFloorBytesPerSecond / bodiesInFlight()),
							TimeUnit.SECONDS.toNanos(NetworkTimings.STALL_FUSE_TICK_SECONDS), CORROBORATING_WINDOWS,
							System::nanoTime, () -> {
								LOGGER.warn(
										"The platform download body of {} stayed under the {} B/s trickle floor across two windows; closing it for the retry ladder",
										target.getFileName(), rateFuseFloorBytesPerSecond);
								NetUtils.closeQuietly(rawIn);
							});
			BodyWatch watch = new BodyWatch(target.getFileName(), trickleFuse);
			ACTIVE_BODIES.put(rawIn, watch);
			if (control != null) control.attach(rawIn);
			long written = writeOffset;
			MessageDigest streamingDigest = !exactRange && writeOffset == 0 && stopAt >= fileSize
					? HashUtils.newSha1Digest()
					: null;
			InputStream wire = trickleFuse == null ? rawIn : new WireByteCounter(rawIn, trickleFuse::onBytes);
			try (InputStream in = codec == null ? wire : codec.unwrap(wire);
					OutputStream out = exactRange ? LocalFileWriter.openAt(target, writeOffset)
							: PartialResume.writer(target, fileSize, writeOffset)) {
				byte[] buffer = READ_BUFFERS.get();
				int bytesRead;
				while ((bytesRead = in.read(buffer)) != -1) {
					if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
					// The bound is the object, not this request's range end: a server ignoring the Range header sends it whole.
					if (written + bytesRead > (exactRange ? stopAt : fileSize)) {
						throw new IOException(
								"Platform body ran past the " + fileSize + "-byte object " + target.getFileName());
					}
					if (streamingDigest != null) streamingDigest.update(buffer, 0, bytesRead);
					out.write(buffer, 0, bytesRead);
					written += bytesRead;
					watch.lastProgressNanos = System.nanoTime();
					if (progressAction != null) progressAction.accept(bytesRead);
				}
			} catch (IOException e) {
				// A cancelled body reads as a closed stream: the rescue's verdict, never the remote source's.
				if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
				throw e;
			} finally {
				ACTIVE_BODIES.remove(rawIn);
				if (control != null) control.detach(rawIn);
			}
			if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
			long expectedEnd = Math.min(stopAt, fileSize);
			if (written < expectedEnd) {
				throw new IOException(
						"Platform body ended at " + written + " of " + expectedEnd + " bytes for "
								+ target.getFileName());
			}
			return streamingDigest != null && written == fileSize ? HexFormat.of().formatHex(streamingDigest.digest())
					: null;
		}
	}

	private static void requireIdentityCoding(HttpHeaders headers, Object label) throws IOException {
		String coding = headers.firstValue("Content-Encoding").orElse("identity").trim();
		if (!coding.isEmpty() && !"identity".equalsIgnoreCase(coding)) {
			throw new IOException("Response for " + label + " is coded " + coding + " although identity was accepted");
		}
	}

	/**
	 * RFC 9110 §14.4: a 206 carries exactly the requested bytes of the expected object, in identity coding because that
	 * is all a ranged request accepts. The start was already judged as the resume rule. A wrong total is a different
	 * object behind the URL, and a coded or shortened range cannot be written at its offset.
	 */
	private static void requireExactPartial(
			HttpHeaders headers,
			ContentRange range,
			long offset,
			long endExclusive,
			long fileSize,
			Path target) throws IOException {
		requireIdentityCoding(headers, target.getFileName());
		range.requireExactBounds(endExclusive - 1, fileSize, target.getFileName().toString());
		long declared = headers.firstValueAsLong("Content-Length").orElse(-1);
		if (declared >= 0 && declared != endExclusive - offset) {
			throw new IOException(
					"HTTP 206 for " + target.getFileName() + " declares " + declared + " bytes for a "
							+ (endExclusive - offset) + "-byte range");
		}
	}

	private static URI parseUri(DownloadSource source) throws IOException {
		try {
			return URI.create(source.url());
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid download URI", e);
		}
	}

	private HttpResponse<InputStream> send(
			DownloadSource source,
			URI uri,
			boolean authenticate,
			long offset,
			long stopAt,
			long fileSize,
			Path target,
			String ifRange) throws IOException, InterruptedException {
		boolean ranged = offset > 0 || stopAt < fileSize;
		HttpRequest.Builder request = HttpRequest.newBuilder()
				.uri(uri)
				.header("User-Agent", NetUtils.userAgent())
				.timeout(NetworkTimings.NETWORK_TIMEOUT)
				.GET();
		// RFC 9110 §12.5.3: no Accept-Encoding means any coding is acceptable, and a range of a coded body cannot be
		// written at its offset, so a ranged request names identity explicitly.
		request.header("Accept-Encoding", ranged ? "identity" : WireCodec.offeredEncodings());
		if (authenticate) request.header("x-api-key", summonKey());
		if (ranged) {
			request.header("Range", "bytes=" + offset + "-" + (stopAt < fileSize ? stopAt - 1 : ""));
			if (ifRange != null) request.header("If-Range", ifRange);
		}

		long sent = System.nanoTime();
		HttpResponse<InputStream> response = HttpClientPool.stream(request.build(), !authenticate);
		roundTrips.merge(uri.getHost(), System.nanoTime() - sent, Math::min);
		LOGGER.debug(
				"HTTPS Download {}: Provider={} Host={} Protocol={} Status={}", target.getFileName(), source.provider(),
				uri.getHost(), response.version(), response.statusCode());
		return response;
	}

	private static boolean isAuthenticatedCurseForgeTarget(DownloadSource source, URI uri) {
		return source.provider() == DownloadSource.Provider.CURSEFORGE && "https".equalsIgnoreCase(uri.getScheme())
				&& CDN_HOST.equalsIgnoreCase(uri.getHost()) && uri.getUserInfo() == null
				&& (uri.getPort() == -1 || uri.getPort() == 443);
	}

	/** Hands the fuse the body's pre-decode byte count, so it judges the wire and not the decompressor's output. */
	private static final class WireByteCounter extends FilterInputStream {
		private final IntConsumer onBytes;

		WireByteCounter(InputStream in, IntConsumer onBytes) {
			super(in);
			this.onBytes = onBytes;
		}

		@Override
		public int read() throws IOException {
			int read = super.read();
			if (read != -1) onBytes.accept(1);
			return read;
		}

		@Override
		public int read(byte[] buffer, int byteOffset, int byteLength) throws IOException {
			int read = super.read(buffer, byteOffset, byteLength);
			if (read != -1) onBytes.accept(read);
			return read;
		}
	}

	/** A handle on the in-flight attempt's body: attached by the downloader, cancelled from outside to close the body under its blocked reader. */
	public static final class AttemptControl {
		// A ranged rebuild reads several bodies under one attempt, so a cancel closes every one of them.
		private final Set<InputStream> bodies = ConcurrentHashMap.newKeySet();
		// Latched so a cancel racing the body open is not lost: whoever comes second closes. Without it a gate cancel
		// landing before attach() is a no-op and that attempt crawls on, unrescued and unflagged.
		private volatile boolean cancelled;

		private void attach(InputStream body) {
			bodies.add(body);
			if (cancelled) NetUtils.closeQuietly(body);
		}

		private void detach(InputStream body) {
			bodies.remove(body);
		}

		public boolean cancelled() {
			return cancelled;
		}

		/** Closes the attached bodies; the blocked read throws and the attempt ends as a reroute, never as a remote failure. */
		public void cancel() {
			cancelled = true;
			for (InputStream body : bodies) NetUtils.closeQuietly(body);
		}
	}

	/** The rescue moved this attempt off its platform domain on purpose: no failure, so nothing is charged against it. */
	public static class ReroutedAttemptException extends IOException {
		public ReroutedAttemptException(String url) {
			super("Platform download of " + url + " was cancelled for a faster route");
		}
	}
}
