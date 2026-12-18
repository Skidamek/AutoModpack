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
import java.time.Duration;
import java.util.ArrayList;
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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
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
import pl.skidam.automodpack_core.protocol.ObjectSizeMismatchException;
import pl.skidam.automodpack_core.protocol.PartialResume;
import pl.skidam.automodpack_core.protocol.RangeIgnoredException;
import pl.skidam.automodpack_core.protocol.WireCodec;
import pl.skidam.automodpack_core.utils.Threads;
import pl.skidam.automodpack_core.utils.Throwables;

public class HttpFileDownloader {

	private static final Logger LOGGER = LogManager.getLogger();

	private static final ThreadLocal<byte[]> READ_BUFFERS = ThreadLocal
			.withInitial(() -> new byte[NetUtils.READ_BUFFER_BYTES]);

	// The body-stall tripwire, the same receipt as the wire's TRANSFER_WRITE_STALL_TIMEOUT: a CDN body that delivers
	// zero bytes for 90 s is gone. A live link resets the window with every read - at the receipted drain floor
	// (~31 KB/s) a 512 KiB read completes every ~17 s, 5x inside the window. Tripping closes the body under its reader
	// and the retry ladder recovers it.
	private static final Duration BODY_STALL_TIMEOUT = NetUtils.TRANSFER_WRITE_STALL_TIMEOUT;
	// The watchdog tick is also the trickle fuse's window length, so one tick measures exactly one rate window.
	private static final long STALL_FUSE_TICK_SECONDS = 15;
	// The trickle floor is NetUtils' one canonical floor, and it judges the link, not one body: every platform body in
	// flight shares the player's link, so a body trips only when its rate times the bodies in flight stays under the
	// floor. Twelve workers and their rebuild ranges then trickle no earlier than one body would, and a body that
	// stops delivering still meets the stall fuse. Two windows corroborate a trickle: at 4 KiB/s one 15 s window still carries
	// ~60 KB, 8x the read granularity.
	private static final int CORROBORATING_WINDOWS = 2;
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

	/** The one daemon checker for every in-flight platform body; it lives as long as the JVM, like NET_EXECUTOR. */
	private static final ScheduledExecutorService BODY_STALL_WATCHDOG = Executors
			.newSingleThreadScheduledExecutor(Threads.daemon("AutoModpackBodyStallFuse"));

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
	public void download(
			DownloadSource source,
			Path target,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control) throws IOException, InterruptedException {
		pull(source, target, false, fileSize, offset, stopAt, progressAction, rateFuseFloorBytesPerSecond, control);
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
		DownloadSource resolved = rangeSource(source, file, fileSize);
		Queue<long[]> work = new ConcurrentLinkedQueue<>(ranges);
		List<CompletableFuture<Void>> runs = new ArrayList<>();
		for (int i = 0; i < Math.min(RANGE_PARALLELISM, ranges.size()); i++) {
			runs.add(CompletableFuture.runAsync(() -> {
				for (long[] range; (range = work.poll()) != null;) {
					try {
						pull(resolved, file, true, fileSize, range[0], range[1], progressAction, 0, control);
					} catch (IOException | InterruptedException e) {
						work.clear();
						throw new CompletionException(e);
					}
				}
			}, executor));
		}
		try {
			CompletableFuture.allOf(runs.toArray(CompletableFuture[]::new)).get();
		} catch (ExecutionException e) {
			Throwable cause = Throwables.unwrap(e);
			if (cause instanceof IOException io) throw io;
			if (cause instanceof InterruptedException interrupted) throw interrupted;
			throw new IOException("Range fetch failed for " + file.getFileName(), cause);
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
	 * The source every range of one rebuild asks: a CurseForge edge URL resolves its redirect once here, so each range
	 * costs one request instead of the edge's two.
	 */
	private DownloadSource rangeSource(DownloadSource source, Path file, long fileSize)
			throws IOException, InterruptedException {
		URI uri;
		try {
			uri = URI.create(source.url());
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid download URI", e);
		}
		if (!isAuthenticatedCurseForgeTarget(source, uri)) return source;
		STREAMS.acquire();
		try {
			HttpResponse<InputStream> response = send(source, uri, true, 0, fileSize, fileSize, file);
			try (InputStream ignored = response.body()) {
				int status = response.statusCode();
				if (status < 300 || status >= 400) {
					throw new IOException("The CurseForge edge answered HTTP " + status + " instead of its redirect");
				}
				return new DownloadSource(redirectTarget(uri, response).toString(), source.provider());
			}
		} finally {
			STREAMS.release();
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
	private void pull(
			DownloadSource source,
			Path target,
			boolean exactRange,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control) throws IOException, InterruptedException {
		STREAMS.acquire();
		try {
			transfer(
					source, target, exactRange, fileSize, offset, stopAt, progressAction, rateFuseFloorBytesPerSecond,
					control);
		} finally {
			STREAMS.release();
		}
	}

	/** One request: into the staging directory {@code target} with the resume rules, or exactly one range into the file {@code target}. */
	private void transfer(
			DownloadSource source,
			Path target,
			boolean exactRange,
			long fileSize,
			long offset,
			long stopAt,
			IntConsumer progressAction,
			long rateFuseFloorBytesPerSecond,
			AttemptControl control) throws IOException, InterruptedException {
		URI uri;
		try {
			uri = URI.create(source.url());
		} catch (IllegalArgumentException e) {
			throw new IOException("Invalid download URI", e);
		}

		boolean authenticate = isAuthenticatedCurseForgeTarget(source, uri);
		// The key-carrying request never follows a redirect, so the explicit dance below re-sends it without the key;
		// every other source follows redirects in the pool like it always has. Receipt (2026-12-18): edge.forgecdn.net
		// answers every Range request with 404, bytes=0-63 and the resume form bytes=N- alike, while its unranged answer
		// is a 302 to mediafilez.forgecdn.net, which serves exact 206 ranges. So the edge request never carries the
		// range; the redirect target does.
		boolean rangeSent = !authenticate && (offset > 0 || stopAt < fileSize);
		HttpResponse<InputStream> response = authenticate ? send(source, uri, true, 0, fileSize, fileSize, target)
				: send(source, uri, false, offset, stopAt, fileSize, target);

		if (authenticate && response.statusCode() >= 300 && response.statusCode() < 400) {
			try (InputStream ignored = response.body()) {
				uri = redirectTarget(uri, response);
			}
			response = send(source, uri, false, offset, stopAt, fileSize, target);
			rangeSent = offset > 0 || stopAt < fileSize;
		}
		int statusCode = response.statusCode();
		// The body opens before any header rule can refuse it, so a stale range or an unknown coding closes the JDK stream instead of leaking it.
		try (InputStream rawIn = response.body()) {
			long writeOffset = offset;
			if (statusCode == 206) {
				if (!rangeSent) throw new IOException("HTTP 206 to an unranged request for " + target.getFileName());
				writeOffset = PartialResume.requireResumeStart(
						statusCode, response.headers().firstValue("Content-Range").orElse(null), offset);
				requireExactPartial(response.headers(), offset, Math.min(stopAt, fileSize), fileSize, target);
			} else if (statusCode != 200) {
				throw HttpStatusException.of(statusCode, rangeSent, -1);
			} else if (exactRange) {
				throw new RangeIgnoredException(source.url());
			} else if (offset > 0) {
				LOGGER.debug(
						"Server ignored the Range header for {}; pulling the whole object from zero",
						target.getFileName());
				PartialResume.delete(target);
				writeOffset = 0;
			}
			WireCodec codec = WireCodec.responseCoding(response.headers().firstValue("Content-Encoding").orElse(null));

			AtomicLong lastProgressNanos = new AtomicLong(System.nanoTime());
			RateFuse trickleFuse = new RateFuse(
					() -> rateFuseFloorBytesPerSecond / bodiesInFlight(),
					TimeUnit.SECONDS.toNanos(STALL_FUSE_TICK_SECONDS), CORROBORATING_WINDOWS, System::nanoTime, () -> {
						LOGGER.warn(
								"The platform download body of {} stayed under the {} B/s trickle floor across two windows; closing it for the retry ladder",
								target.getFileName(), rateFuseFloorBytesPerSecond);
						NetUtils.closeQuietly(rawIn);
					});
			ScheduledFuture<?> stallFuse = armBodyStallFuse(
					rawIn, lastProgressNanos, trickleFuse, target.getFileName());
			if (control != null) control.attach(rawIn);
			long written = writeOffset;
			WireByteCounter counted = new WireByteCounter(rawIn, trickleFuse::onBytes);
			try (InputStream in = codec == null ? counted : codec.unwrap(counted);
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
					out.write(buffer, 0, bytesRead);
					written += bytesRead;
					lastProgressNanos.set(System.nanoTime());
					if (progressAction != null) progressAction.accept(bytesRead);
				}
			} catch (IOException e) {
				// A cancelled body reads as a closed stream: the rescue's verdict, never the remote source's.
				if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
				throw e;
			} finally {
				stallFuse.cancel(false);
			}
			if (control != null && control.cancelled()) throw new ReroutedAttemptException(source.url());
			long expectedEnd = Math.min(stopAt, fileSize);
			if (written < expectedEnd) {
				throw new IOException(
						"Platform body ended at " + written + " of " + expectedEnd + " bytes for "
								+ target.getFileName());
			}
		}
	}

	/**
	 * RFC 9110 §14.4: a 206 carries exactly the requested bytes of the expected object, in identity coding because that
	 * is all a ranged request accepts. The start was already judged as the resume rule. A wrong total is a different
	 * object behind the URL, and a coded or shortened range cannot be written at its offset.
	 */
	private static void requireExactPartial(
			HttpHeaders headers,
			long offset,
			long endExclusive,
			long fileSize,
			Path target) throws IOException {
		String coding = headers.firstValue("Content-Encoding").orElse("identity").trim();
		if (!coding.isEmpty() && !"identity".equalsIgnoreCase(coding)) {
			throw new IOException(
					"HTTP 206 for " + target.getFileName() + " is coded " + coding
							+ " although only identity was accepted");
		}
		ContentRange range = ContentRange.parse(headers.firstValue("Content-Range").orElseThrow());
		if (range.complete() >= 0 && range.complete() != fileSize) {
			throw new ObjectSizeMismatchException(range.complete(), fileSize, target.getFileName().toString());
		}
		if (range.last() != endExclusive - 1) {
			throw new IOException(
					"HTTP 206 for " + target.getFileName() + " ends at byte " + range.last() + ", not the requested "
							+ (endExclusive - 1));
		}
		long declared = headers.firstValueAsLong("Content-Length").orElse(-1);
		if (declared >= 0 && declared != endExclusive - offset) {
			throw new IOException(
					"HTTP 206 for " + target.getFileName() + " declares " + declared + " bytes for a "
							+ (endExclusive - offset) + "-byte range");
		}
	}

	/** The per-download body fuse: zero bytes for BODY_STALL_TIMEOUT closes the body under its blocked reader; the trickle fuse closes it the same way. */
	private static ScheduledFuture<?> armBodyStallFuse(
			InputStream body,
			AtomicLong lastProgressNanos,
			RateFuse trickleFuse,
			Object fileName) {
		return BODY_STALL_WATCHDOG.scheduleWithFixedDelay(() -> {
			if (System.nanoTime() - lastProgressNanos.get() < BODY_STALL_TIMEOUT.toNanos()) {
				trickleFuse.tick();
				return;
			}
			LOGGER.warn(
					"The platform download body of {} delivered no bytes for {} s; closing it for the retry ladder",
					fileName, BODY_STALL_TIMEOUT.toSeconds());
			NetUtils.closeQuietly(body);
		}, STALL_FUSE_TICK_SECONDS, STALL_FUSE_TICK_SECONDS, TimeUnit.SECONDS);
	}

	private HttpResponse<InputStream> send(
			DownloadSource source,
			URI uri,
			boolean authenticate,
			long offset,
			long stopAt,
			long fileSize,
			Path target) throws IOException, InterruptedException {
		boolean ranged = offset > 0 || stopAt < fileSize;
		HttpRequest.Builder request = HttpRequest.newBuilder()
				.uri(uri)
				.header("User-Agent", NetUtils.userAgent())
				.timeout(NetUtils.NETWORK_TIMEOUT)
				.GET();
		// RFC 9110 §12.5.3: no Accept-Encoding means any coding is acceptable, and a range of a coded body cannot be
		// written at its offset, so a ranged request names identity explicitly.
		request.header("Accept-Encoding", ranged ? "identity" : WireCodec.offeredEncodings());
		if (authenticate) request.header("x-api-key", summonKey());
		if (ranged) request.header("Range", "bytes=" + offset + "-" + (stopAt < fileSize ? stopAt - 1 : ""));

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
